package eu.wohlben.qits.systemrunner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.runner.toolkit.RunnerDocker;
import java.io.IOException;
import java.net.ConnectException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.jboss.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link NodeTunnelFile}: the answer's validation and rendering, the rule for what may change, one
 * round against a scripted node, server and probe, and the helper script's tunnel modes against a
 * directory standing in for the host.
 */
class NodeTunnelFileTest {

  private static final String TARGET = "28272007-0418-45c1-97f3-6505a89c6502";
  private static final String KEY = "AAAAAQAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAc=";

  /** As the access client's tunnel.Save writes it: what the join left on the node. */
  private static final String JOINED =
      """
      {
        "peerId": "00000000-0000-4000-8000-000000000001",
        "tunnelIp": "100.96.0.11",
        "edge": {
          "publicKey": "AAAAAQAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAc=",
          "publicAddress": "46.224.171.33",
          "listenPort": 47812,
          "dnsAddress": "100.96.0.1",
          "tunnelCidr": "100.96.0.0/24",
          "mtu": 1380,
          "domain": "wohlben.eu"
        }
      }
      """;

  /** The same node once the gateway routes qits-private, in the service's compact form. */
  private static final String ROUTED =
      "{\"peerId\":\"00000000-0000-4000-8000-000000000001\",\"tunnelIp\":\"100.96.0.11\","
          + "\"edge\":{\"publicKey\":\"" + KEY + "\",\"publicAddress\":\"46.224.171.33\","
          + "\"listenPort\":47812,\"dnsAddress\":\"100.96.0.1\",\"tunnelCidr\":\"100.96.0.0/24\","
          + "\"mtu\":1380,\"domain\":\"wohlben.eu\",\"routedCidrs\":[\"10.231.0.0/20\"]}}";

  @TempDir Path dir;

  private final List<String> calls = new ArrayList<>();
  private final List<String> logged = new ArrayList<>();
  private final Deque<Boolean> probes = new ArrayDeque<>();
  private String hostFile = JOINED;
  private int installExit = 0;
  private int restoreExit = 0;

  // --- the answer ---------------------------------------------------------------------------

  @Test
  void renderIsWhatTheAccessClientWrites() {
    NodeTunnelFile.Tunnel joined = NodeTunnelFile.Tunnel.parse(JOINED);
    assertEquals(JOINED, joined.render());
    String routed = NodeTunnelFile.Tunnel.parse(ROUTED).render();
    assertTrue(
        routed.endsWith(
            "    \"domain\": \"wohlben.eu\",\n"
                + "    \"routedCidrs\": [\n"
                + "      \"10.231.0.0/20\"\n"
                + "    ]\n"
                + "  }\n"
                + "}\n"),
        routed);
    assertEquals(NodeTunnelFile.Tunnel.parse(ROUTED), NodeTunnelFile.Tunnel.parse(routed));
  }

  @Test
  void anUnusableAnswerNamesEveryProblem() {
    String bad =
        ROUTED
            .replace("100.96.0.11", "100.97.0.11")
            .replace(KEY, "short")
            .replace("\"mtu\":1380", "\"mtu\":100")
            .replace("10.231.0.0/20", "10.231.0.1/20");
    IllegalArgumentException e =
        assertThrows(IllegalArgumentException.class, () -> NodeTunnelFile.Tunnel.parse(bad));
    assertTrue(e.getMessage().contains("tunnelIp 100.97.0.11 is outside 100.96.0.0/24"), e.getMessage());
    assertTrue(e.getMessage().contains("edge.publicKey"), e.getMessage());
    assertTrue(e.getMessage().contains("edge.mtu 100"), e.getMessage());
    assertTrue(e.getMessage().contains("\"10.231.0.1/20\" is not an IPv4 network"), e.getMessage());
    assertThrows(IllegalArgumentException.class, () -> NodeTunnelFile.Tunnel.parse("not json"));
    assertThrows(IllegalArgumentException.class, () -> NodeTunnelFile.Tunnel.parse("{}"));
    assertThrows(
        IllegalArgumentException.class,
        () -> NodeTunnelFile.Tunnel.parse(ROUTED.replace("10.231.0.0/20", "100.96.0.0/16")),
        "overlaps the tunnel network");
    assertThrows(
        IllegalArgumentException.class,
        () ->
            NodeTunnelFile.Tunnel.parse(
                ROUTED.replace("\"10.231.0.0/20\"", "\"10.231.0.0/20\",\"10.231.4.0/24\"")),
        "routed networks overlap");
    assertThrows(
        IllegalArgumentException.class,
        () -> NodeTunnelFile.Tunnel.parse(ROUTED.replace("47812", "\"47812\"")),
        "a port as a string");
  }

  @Test
  void onlyTheRoutesAndTheMtuMayChange() {
    NodeTunnelFile.Tunnel joined = NodeTunnelFile.Tunnel.parse(JOINED);
    assertEquals(Optional.empty(), joined.differsBeyondRoutes(NodeTunnelFile.Tunnel.parse(ROUTED)));
    assertEquals(
        Optional.empty(),
        joined.differsBeyondRoutes(NodeTunnelFile.Tunnel.parse(ROUTED.replace("1380", "1280"))));
    assertEquals(
        Optional.of("edge.publicKey"),
        joined.differsBeyondRoutes(
            NodeTunnelFile.Tunnel.parse(
                ROUTED.replace(KEY, "BAAAAQAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAc="))));
    assertEquals(
        Optional.of("edge.publicAddress"),
        joined.differsBeyondRoutes(
            NodeTunnelFile.Tunnel.parse(ROUTED.replace("46.224.171.33", "46.224.171.34"))));
    assertEquals(
        Optional.of("edge.listenPort"),
        joined.differsBeyondRoutes(NodeTunnelFile.Tunnel.parse(ROUTED.replace("47812", "47813"))));
    assertEquals(
        Optional.of("tunnelIp"),
        joined.differsBeyondRoutes(
            NodeTunnelFile.Tunnel.parse(ROUTED.replace("100.96.0.11", "100.96.0.12"))));
  }

  // --- one round ----------------------------------------------------------------------------

  private NodeTunnelFile file(NodeTunnelUpdate.Fetch fetch) {
    NodeTunnelFile.Host host =
        new NodeTunnelFile.Host() {
          @Override
          public Optional<String> read() {
            calls.add("read");
            return Optional.ofNullable(hostFile);
          }

          @Override
          public RunnerDocker.Result installFile(String sha256) {
            calls.add("install");
            try {
              byte[] staged = Files.readAllBytes(dir.resolve(NodeTunnelFile.STAGED));
              assertEquals(NodeTunnelUpdate.sha256(staged), sha256);
              if (installExit == 0) {
                hostFile = new String(staged, StandardCharsets.UTF_8);
              }
            } catch (IOException e) {
              throw new AssertionError(e);
            }
            return new RunnerDocker.Result(installExit, "", "", false, false);
          }

          @Override
          public RunnerDocker.Result restore() {
            calls.add("restore");
            if (restoreExit == 0) {
              hostFile = JOINED;
            }
            return new RunnerDocker.Result(restoreExit, "", "", false, false);
          }
        };
    NodeTunnelFile f =
        new NodeTunnelFile(
            "https://network-access.qits.example.eu/network-access",
            TARGET,
            dir,
            host,
            fetch,
            () -> () -> CompletableFuture.completedFuture("the-bearer"),
            (server, name, timeout) -> {
              assertEquals("100.96.0.1", server.getHostString());
              assertEquals("system.qits.example.eu", name);
              calls.add("probe");
              return probes.isEmpty() || probes.pop();
            },
            "system.qits.example.eu",
            duration -> {});
    f.log = (level, message) -> {
      if (level != Logger.Level.DEBUG) {
        logged.add(message);
      }
    };
    return f;
  }

  private NodeTunnelUpdate.Fetch serving(String body) {
    return (url, bearer, known) -> {
      assertEquals(
          "https://network-access.qits.example.eu/network-access/api/nodes/" + TARGET + "/tunnel",
          url);
      assertEquals("the-bearer", bearer);
      calls.add("fetch");
      return new NodeTunnelUpdate.Answer(
          200, body.getBytes(StandardCharsets.UTF_8), null, null);
    };
  }

  @Test
  void aNewRouteIsWrittenAndCheckedOnce() {
    NodeTunnelFile f = file(serving(ROUTED));
    f.round();
    assertEquals(List.of("fetch", "read", "probe", "install", "probe"), calls);
    assertEquals(NodeTunnelFile.Tunnel.parse(ROUTED).render(), hostFile);
    assertEquals("applied", f.state());
    assertFalse(Files.exists(dir.resolve(NodeTunnelFile.STAGED)), "the staged file is removed");
    calls.clear();
    f.round();
    assertEquals(List.of("fetch", "read"), calls, "a current file writes nothing");
    assertEquals("current", f.state());
  }

  @Test
  void anEqualAnswerWritesNothing() {
    NodeTunnelFile f = file(serving(JOINED.replace("\n", "")));
    f.round();
    assertEquals(List.of("fetch", "read"), calls);
    assertEquals(JOINED, hostFile);
  }

  @Test
  void aTunnelThatDoesNotComeBackIsRestoredAndNotTriedAgain() {
    probes.add(true); // before the change; never again after it
    for (int i = 0; i < 100; i++) {
      probes.addLast(false);
    }
    NodeTunnelFile f = file(serving(ROUTED));
    f.round();
    assertEquals("restored", f.state());
    assertEquals(JOINED, hostFile);
    assertTrue(calls.contains("restore"), calls.toString());
    assertEquals(
        1 + NodeTunnelFile.BACK.toMillis() / NodeTunnelFile.PROBE_EVERY.toMillis(),
        calls.stream().filter("probe"::equals).count(),
        "one probe before, then a bounded number after");
    calls.clear();
    f.round();
    assertEquals(List.of("fetch", "read"), calls, "the same answer is not tried again");
  }

  /** Docker did not run the restore (its name was taken): the node must not stay without a tunnel. */
  @Test
  void aRestoreDockerDidNotRunIsTriedAgainFirstThingInTheNextRound() {
    probes.add(true);
    for (int i = 0; i < 100; i++) {
      probes.addLast(false);
    }
    restoreExit = 125;
    NodeTunnelFile f = file(serving(ROUTED));
    f.round();
    assertEquals("restore-failed", f.state());
    calls.clear();
    f.round();
    assertEquals(List.of("probe", "restore"), calls, "before what needs the tunnel");
    restoreExit = 0;
    calls.clear();
    f.round();
    assertEquals(List.of("probe", "restore"), calls);
    assertEquals("restored", f.state());
    assertEquals(JOINED, hostFile);
    calls.clear();
    f.round();
    assertEquals(List.of("fetch", "read"), calls);
  }

  /** The helper's own answer is final, and a tunnel that answers again needs no restore. */
  @Test
  void aRestoreIsNotTriedAgainWhenItRanOrTheTunnelAnswers() {
    for (int exit : List.of(21, 125)) {
      calls.clear();
      probes.clear();
      hostFile = JOINED;
      probes.add(true);
      for (int i = 0; i < NodeTunnelFile.BACK.toSeconds() / NodeTunnelFile.PROBE_EVERY.toSeconds(); i++) {
        probes.addLast(false);
      }
      restoreExit = exit;
      NodeTunnelFile f = file(serving(ROUTED));
      f.round();
      assertEquals("restore-failed", f.state());
      calls.clear();
      f.round();
      assertFalse(calls.contains("restore"), calls::toString);
    }
  }

  @Test
  void aUnitThatDoesNotStayUpIsPutBackByTheHelper() {
    installExit = NodeTunnelFile.ROLLED_BACK;
    NodeTunnelFile f = file(serving(ROUTED));
    f.round();
    assertEquals("rolled-back", f.state());
    assertEquals(JOINED, hostFile);
    calls.clear();
    f.round();
    assertEquals(List.of("fetch", "read"), calls);
  }

  @Test
  void aTunnelSilentBeforeIsNotCheckedAfter() {
    probes.push(false);
    NodeTunnelFile f = file(serving(ROUTED));
    f.round();
    assertEquals(List.of("fetch", "read", "probe", "install"), calls);
    assertEquals("applied", f.state());
  }

  @Test
  void anotherEndpointIsRefused() {
    NodeTunnelFile f = file(serving(ROUTED.replace("46.224.171.33", "203.0.113.7")));
    f.round();
    assertEquals(List.of("fetch", "read"), calls);
    assertEquals("foreign-edge.publicAddress", f.state());
    assertEquals(JOINED, hostFile);
  }

  @Test
  void aRefusalLeavesTheNodeAndIsLoggedOncePerChange() {
    int[] status = {403};
    NodeTunnelFile f =
        file(
            (url, bearer, known) -> {
              calls.add("fetch");
              if (status[0] == 0) {
                throw new ConnectException("connection refused");
              }
              return new NodeTunnelUpdate.Answer(status[0], new byte[0], null, null);
            });
    f.round();
    f.round();
    f.round();
    assertEquals(1, logged.size(), logged.toString());
    assertTrue(logged.getFirst().contains("403"), logged.getFirst());
    status[0] = 404;
    f.round();
    f.round();
    status[0] = 0;
    f.round();
    f.round();
    status[0] = 403;
    f.round();
    assertEquals(4, logged.size(), logged.toString());
    assertEquals(List.of("fetch", "fetch", "fetch", "fetch", "fetch", "fetch", "fetch", "fetch"), calls);
    assertEquals(JOINED, hostFile);
  }

  @Test
  void anInvalidAnswerOrFileTouchesNothing() {
    NodeTunnelFile f = file(serving(ROUTED.replace(KEY, "nope")));
    f.round();
    assertEquals("invalid-answer", f.state());
    hostFile = "{ broken";
    NodeTunnelFile g = file(serving(ROUTED));
    g.round();
    assertEquals("invalid-file", g.state());
    hostFile = "absent";
    NodeTunnelFile h = file(serving(ROUTED));
    h.round();
    assertEquals("absent", h.state());
    hostFile = null;
    NodeTunnelFile i = file(serving(ROUTED));
    i.round();
    assertEquals("unreadable", i.state());
    assertFalse(calls.contains("install"), calls.toString());
  }

  // --- the helper's tunnel modes, against a directory ---------------------------------------

  /**
   * Runs the script in {@code mode}; the stub systemctl keeps the unit up unless tunnel.json says
   * "crash".
   */
  private Process script(String mode, String digest) throws Exception {
    Path bin = dir.resolve("bin");
    Files.createDirectories(bin);
    stub(bin.resolve("sleep"), "#!/bin/sh\nexit 0\n");
    stub(bin.resolve("nsenter"), "#!/bin/sh\nwhile [ \"$1\" != -- ]; do shift; done\nshift\nexec \"$@\"\n");
    stub(
        bin.resolve("systemctl"),
        "#!/bin/sh\n"
            + "T=\"$QITS_HOST_ROOT/etc/qits/node-tunnel/tunnel.json\"\n"
            + "echo \"$*\" >> \"$QITS_HOST_ROOT/systemctl.log\"\n"
            + "case \"$1\" in\n"
            + "  restart) exit 0 ;;\n"
            + "  show) if grep -q crash \"$T\"; then date +%N; else echo 42; fi ;;\n"
            + "  is-active) if grep -q crash \"$T\"; then echo activating; else echo active; fi ;;\n"
            + "esac\n");
    ProcessBuilder run =
        new ProcessBuilder(
            digest == null
                ? List.of("/bin/sh", "-c", NodeTunnelUpdate.SCRIPT, "sh", mode)
                : List.of("/bin/sh", "-c", NodeTunnelUpdate.SCRIPT, "sh", mode, digest));
    run.environment().put("QITS_HOST_ROOT", dir.resolve("host").toString());
    run.environment().put("QITS_STAGE", dir.resolve("state").toString());
    run.environment().put("PATH", bin + ":" + System.getenv("PATH"));
    Process p = run.start();
    assertTrue(p.waitFor(30, TimeUnit.SECONDS));
    return p;
  }

  private static void stub(Path file, String text) throws Exception {
    Files.writeString(file, text);
    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwxr-xr-x"));
  }

  private Path joinedHost() throws Exception {
    Path host = dir.resolve("host");
    Files.createDirectories(host.resolve("usr/local/bin"));
    Files.createDirectories(host.resolve("etc/systemd/system"));
    Files.createDirectories(host.resolve("etc/qits/node-tunnel"));
    Files.writeString(host.resolve("etc/systemd/system/qits-node-tunnel.service"), "[Unit]\n");
    Files.writeString(host.resolve("usr/local/bin/qits-node-tunnel"), "binary\n");
    Path file = host.resolve("etc/qits/node-tunnel/tunnel.json");
    Files.writeString(file, JOINED);
    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
    return file;
  }

  private String stage(String body) throws Exception {
    Path staged = dir.resolve("state").resolve(NodeTunnelFile.STAGED);
    Files.createDirectories(staged.getParent());
    Files.writeString(staged, body);
    return NodeTunnelUpdate.sha256(body.getBytes(StandardCharsets.UTF_8));
  }

  private static String out(Process p) throws Exception {
    return new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
  }

  @Test
  @EnabledOnOs(OS.LINUX)
  void theScriptReadsTheFileOrSaysAbsent() throws Exception {
    Process absent = script("tunnel-read", null);
    assertEquals(0, absent.exitValue());
    assertEquals("absent", out(absent));
    joinedHost();
    Process read = script("tunnel-read", null);
    assertEquals(0, read.exitValue());
    assertEquals(JOINED.strip(), out(read));
  }

  @Test
  @EnabledOnOs(OS.LINUX)
  void theScriptSwapsTheFileKeepsTheOldOneAndRestarts() throws Exception {
    Path file = joinedHost();
    String routed = NodeTunnelFile.Tunnel.parse(ROUTED).render();
    Process p = script("tunnel-install", stage(routed));
    assertEquals(0, p.exitValue(), out(p));
    assertEquals(routed, Files.readString(file));
    assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
    assertEquals(JOINED, Files.readString(file.resolveSibling("tunnel.json.old")));
    assertFalse(Files.exists(file.resolveSibling("tunnel.json.new")));
    assertTrue(Files.readString(dir.resolve("host/systemctl.log")).startsWith("restart"));

    Process back = script("tunnel-restore", null);
    assertEquals(0, back.exitValue(), out(back));
    assertEquals(JOINED, Files.readString(file));
  }

  @Test
  @EnabledOnOs(OS.LINUX)
  void aFileThatDoesNotStayUpIsPutBack() throws Exception {
    Path file = joinedHost();
    Process p = script("tunnel-install", stage("crash\n"));
    assertEquals(NodeTunnelFile.ROLLED_BACK, p.exitValue(), out(p));
    assertEquals(JOINED, Files.readString(file));
    String log = Files.readString(dir.resolve("host/systemctl.log"));
    assertEquals(2, log.lines().filter(l -> l.startsWith("restart")).count(), log);
  }

  @Test
  @EnabledOnOs(OS.LINUX)
  void aStagedFileOfAnotherDigestTouchesNothing() throws Exception {
    Path file = joinedHost();
    stage(ROUTED);
    Process p = script("tunnel-install", NodeTunnelUpdate.sha256(new byte[0]));
    assertEquals(11, p.exitValue(), out(p));
    assertEquals(JOINED, Files.readString(file));
    assertFalse(Files.exists(dir.resolve("host/systemctl.log")));
  }
}
