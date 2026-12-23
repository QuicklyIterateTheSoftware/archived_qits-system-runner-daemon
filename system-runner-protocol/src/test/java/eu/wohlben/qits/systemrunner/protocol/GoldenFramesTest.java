package eu.wohlben.qits.systemrunner.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.runner.protocol.Ack;
import eu.wohlben.qits.runner.protocol.Backlog;
import eu.wohlben.qits.runner.protocol.Heartbeat;
import eu.wohlben.qits.runner.protocol.Hello;
import eu.wohlben.qits.runner.protocol.Nothing;
import eu.wohlben.qits.runner.protocol.Quarantined;
import eu.wohlben.qits.runner.protocol.Reinstated;
import eu.wohlben.qits.runner.protocol.Reserve;
import eu.wohlben.qits.runner.protocol.Retire;
import eu.wohlben.qits.runner.protocol.RunnerCapabilities;
import eu.wohlben.qits.runner.protocol.RunnerCodec;
import eu.wohlben.qits.runner.protocol.RunnerMessage;
import eu.wohlben.qits.runner.protocol.Upgrade;
import eu.wohlben.qits.runner.protocol.UpgradeReady;
import eu.wohlben.qits.runner.protocol.health.CheckResult;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * The golden frames shared with the Go codec (qits-4294): one JSON file per frame variant in {@code
 * src/test/resources/golden-frames/}, a copy of qits-system-golib's {@code
 * protocol/goldenframes/frames/}. The two copies must stay identical.
 *
 * <p>This codec is the authority: every file is what {@link #catalog()}'s frame encodes to, and
 * every file decodes and re-encodes to itself, byte for byte. {@code -Dgolden.update=true} writes
 * the files from the catalog instead; copy them to the Go side after.
 *
 * <p>An {@link Ack} and a {@link Hello} are read the way the runner and the host read them: the
 * extensions through {@link SystemRunnerAck} and the capabilities through {@link
 * SystemRunnerCapabilities}, so a key neither knows is not part of the golden.
 *
 * <p>Each file is the compact JSON {@link SystemRunnerCodecTest.Json} writes, then a newline. Maps
 * whose order is not the codec's own (a spec's env, an image build's args, the registry mirrors,
 * a check's data) are written with their keys sorted, so a Go map encodes to the same bytes.
 */
class GoldenFramesTest {

  private static final RunnerCodec<SystemRunnerMessage> CODEC =
      new RunnerCodec<>(SystemRunnerProtocol.VOCABULARY, new SystemRunnerCodec());

  private static final Path DIR = Path.of("src/test/resources/golden-frames");

  private static final String D = "qits.example";
  private static final String REGISTRY = "registry." + D;
  private static final String WS_IMAGE = REGISTRY + "/qits/workspace:2026.1222.33227";
  private static final String RELEASE_PREFIX = REGISTRY + "/qits/build-images";
  private static final String RELEASE_IMAGE = RELEASE_PREFIX + "/release-tools:2026.1222.33227";
  private static final String BUILDKIT_IMAGE = RELEASE_PREFIX + "/buildkit:2026.1222.33227";

  private static final String L1 = "8273c743-e0bb-4d93-90d4-391aa10d9151";
  private static final String L2 = "5ca0e7e9-7dd8-4128-bbdd-58aa40d9b397";
  private static final String L3 = "0f3c2b1a-9e8d-4c7b-a6f5-e4d3c2b1a098";
  private static final String L4 = "1d2e3f40-5a6b-4c7d-8e9f-a0b1c2d3e4f5";
  private static final String L5 = "2e3f4051-6b7c-4d8e-9fa0-b1c2d3e4f5a6";
  private static final String L6 = "3f405162-7c8d-4e9f-a0b1-c2d3e4f5a6b7";
  private static final String TARGET = "7b0e1c2d-3e4f-4a5b-8c6d-7e8f9a0b1c2d";
  private static final String ID8 = "7b0e1c2d";
  private static final UUID R1 = UUID.fromString("6f1e2d3c-4b5a-4968-8776-655443322110");
  private static final String S1 = "0b9c7a3e-5d1f-4e2a-9b8c-7d6e5f4a3b2c";
  private static final String LEASE_CONTAINER = "qits-system-runner-lease-" + L1 + "-" + ID8;
  private static final String WORK_VOLUME = "qits-system-runner-work-ws-42-" + ID8;
  private static final String OLD_WS = "qits-workspaces-runner-ws-42-1a2b3c4d";
  private static final String SHA = "0123456789abcdef0123456789abcdef01234567";

  @Test
  void everyCatalogFrameEncodesToItsGoldenFile() throws IOException {
    Map<String, RunnerMessage> catalog = catalog();
    if (Boolean.getBoolean("golden.update")) {
      Files.createDirectories(DIR);
      for (Map.Entry<String, RunnerMessage> e : catalog.entrySet()) {
        Files.writeString(DIR.resolve(e.getKey() + ".json"), encode(e.getValue()) + "\n");
      }
    }
    for (Map.Entry<String, RunnerMessage> e : catalog.entrySet()) {
      assertEquals(read(e.getKey()), encode(e.getValue()) + "\n", e.getKey());
    }
  }

  @Test
  void everyGoldenFileDecodesAndReEncodesToItselfByteForByte() throws IOException {
    for (String name : files()) {
      String golden = read(name);
      @SuppressWarnings("unchecked")
      Map<String, Object> wire = (Map<String, Object>) new Parser(golden).parseDocument();
      RunnerMessage decoded = retype(CODEC.decode(wire));
      assertEquals(golden, encode(decoded) + "\n", name);
    }
  }

  @Test
  void theGoldenFilesAreExactlyTheCatalog() throws IOException {
    assertEquals(new TreeSet<>(catalog().keySet()), new TreeSet<>(files()));
  }

  @Test
  void theCatalogCoversEveryFrameTypeAndEveryEnumValueTheWireSpells() {
    Map<String, RunnerMessage> catalog = catalog();
    Map<Class<?>, Boolean> kinds = new LinkedHashMap<>();
    for (Class<?> permitted : SystemRunnerMessage.class.getPermittedSubclasses()) {
      kinds.put(permitted, false);
    }
    List<DockerOp> ops = new ArrayList<>(List.of(DockerOp.values()));
    List<SlotType> slots = new ArrayList<>(List.of(SlotType.values()));
    for (RunnerMessage frame : catalog.values()) {
      kinds.computeIfPresent(frame.getClass(), (k, v) -> true);
      if (frame instanceof Docker d) {
        ops.remove(d.op());
      }
      if (frame instanceof Estate estate) {
        estate.leases().forEach(l -> slots.remove(l.slotType()));
      }
    }
    kinds.forEach((kind, seen) -> assertTrue(seen, kind::getSimpleName));
    assertEquals(List.of(), ops);
    assertEquals(List.of(), slots);
  }

  // --- the catalog -------------------------------------------------------------------------------

  /** Every golden file's frame, by file name; the authority the files are written from. */
  static Map<String, RunnerMessage> catalog() {
    Map<String, RunnerMessage> c = new LinkedHashMap<>();

    // runner -> qits-system, lifecycle
    c.put("hello", new Hello("2026.1222.33227", 1, 4, capabilities(), List.of(), Map.of()));
    c.put(
        "hello-held-leases",
        new Hello("2026.1222.33227", 1, 4, capabilities(), List.of(L1, L2), Map.of()));
    c.put(
        "hello-capabilities-unknown",
        new Hello(
            "2026.1222.33227",
            1,
            0,
            new SystemRunnerCapabilities(false, "arm64", "linux", 0, null, null, null, false)
                .toWire(),
            List.of(),
            Map.of()));
    c.put("heartbeat", new Heartbeat());
    c.put("reserve", new Reserve());
    c.put("upgrade-ready", new UpgradeReady("2026.1222.203357"));

    // qits-system -> runner, lifecycle
    c.put("ack", ack(4, List.of(L1), fullAck()));
    c.put("ack-first-connection", ack(4, null, gitOnlyAck()));
    c.put("ack-draining", ack(0, List.of(), offAck()));
    c.put("ack-before-host-names-images", ack(2, null, new SystemRunnerAck(null, null, null)));
    c.put("backlog", new Backlog(3));
    c.put("nothing", new Nothing());
    c.put(
        "upgrade",
        new Upgrade(
            "2026.1222.40000",
            REGISTRY + "/qits/qits-system-runner:2026.1222.40000",
            "sha256:" + "ab".repeat(32)));
    c.put(
        "upgrade-without-digest",
        new Upgrade("2026.1222.40000", REGISTRY + "/qits/qits-system-runner:2026.1222.40000", null));
    c.put("retire-superseded", new Retire("superseded by 2026.1222.40000"));
    c.put("retire-deleted", Retire.deleted("target deleted by an operator"));
    c.put("quarantined", new Quarantined("health check failed 3 times", "2026-12-22T04:00:00Z"));
    c.put("reinstated", new Reinstated("admin"));

    // qits-system -> runner, target frames
    c.put("estate-empty", new Estate(List.of(), List.of()));
    c.put(
        "estate-host-cleanup-own",
        new Estate(List.of(), List.of(), List.of(), List.of(), "OWN"));
    c.put(
        "estate-host-cleanup-node-with-purges",
        new Estate(
            List.of(),
            List.of(WORK_VOLUME, OLD_WS),
            List.of(WS_IMAGE),
            List.of("ws-7"),
            "NODE"));
    c.put(
        "estate-lease-workspace",
        new Estate(
            List.of(workspace()), List.of(), List.of(WS_IMAGE), List.of("ws-42"), "OWN"));
    c.put("estate-lease-desk", new Estate(List.of(desk()), List.of(), List.of(), List.of("desk-7"), "OWN"));
    c.put(
        "estate-lease-ended",
        new Estate(
            List.of(
                new LeaseEntry(L2, SlotType.DESK, DesiredState.ENDED, null, null, "desk-7", null)),
            List.of(),
            List.of(),
            List.of(),
            "OWN"));
    c.put(
        "estate-lease-release",
        new Estate(List.of(release()), List.of(), List.of(), List.of("rel-qrels-rr-1"), "NODE"));
    c.put(
        "estate-lease-release-preparer",
        new Estate(List.of(preparer()), List.of(), List.of(), List.of("rel-qrels-rr-1"), "OWN"));
    c.put(
        "estate-lease-image-build",
        new Estate(List.of(imageBuild()), List.of(), List.of(), List.of("rel-qrels-rr-1"), "OWN"));
    c.put(
        "estate-lease-image-build-git",
        new Estate(List.of(imageBuildGit()), List.of(), List.of(), List.of(), "OWN"));
    c.put("probe-login", new ProbeLogin());
    c.put("health-check", new HealthCheck("4b7f1d2e-0c9a-4e8b-b1a2-c3d4e5f6a7b8"));
    c.put("health-check-without-request-id", new HealthCheck(null));
    c.put("sign-in", new SignIn(S1, "claude"));
    c.put("sign-in-code", new SignInCode(S1, "abc-123"));
    c.put("sign-in-cancel", new SignInCancel(S1));
    c.put(
        "docker-list-containers",
        new Docker(R1, DockerOp.LIST_CONTAINERS, null, null, null, null, null));
    c.put(
        "docker-inspect-container",
        new Docker(R1, DockerOp.INSPECT_CONTAINER, LEASE_CONTAINER, null, null, null, null));
    c.put(
        "docker-logs",
        new Docker(R1, DockerOp.LOGS, LEASE_CONTAINER, 500, "2026-12-22T03:00:00Z", null, null));
    c.put(
        "docker-exec",
        new Docker(
            R1, DockerOp.EXEC, LEASE_CONTAINER, null, null, List.of("cat", "/etc/os-release"), 30));
    c.put("docker-stop", new Docker(R1, DockerOp.STOP, LEASE_CONTAINER, null, null, null, null));
    c.put("docker-remove", new Docker(R1, DockerOp.REMOVE, LEASE_CONTAINER, null, null, null, null));
    c.put("docker-list-volumes", new Docker(R1, DockerOp.LIST_VOLUMES, null, null, null, null, null));
    c.put(
        "docker-inspect-volume",
        new Docker(R1, DockerOp.INSPECT_VOLUME, WORK_VOLUME, null, null, null, null));
    c.put(
        "docker-log-page",
        new Docker(
            R1, DockerOp.LOG_PAGE, LEASE_CONTAINER, null, "2026-12-22T03:00:00.123456789Z", null,
            null));
    c.put("docker-disk-usage", new Docker(R1, DockerOp.DISK_USAGE, null, null, null, null, null));
    c.put("docker-volume-sizes", new Docker(R1, DockerOp.VOLUME_SIZES, null, null, null, null, null));
    c.put(
        "docker-gc-images",
        new Docker(
            R1,
            DockerOp.GC_IMAGES,
            null,
            null,
            null,
            null,
            null,
            "{\"dryRun\":false,\"minAge\":\"PT2H\",\"keep\":[\"" + WS_IMAGE + "\"],"
                + "\"keepPrefixes\":[\"" + RELEASE_PREFIX + "/\"]}"));
    c.put(
        "docker-gc-volumes",
        new Docker(
            R1, DockerOp.GC_VOLUMES, null, null, null, null, null,
            "{\"dryRun\":true,\"minAge\":null}"));
    c.put(
        "docker-gc-build-cache",
        new Docker(
            R1, DockerOp.GC_BUILD_CACHE, null, null, null, null, null,
            "{\"dryRun\":false,\"keepStorageBytes\":10000000000,"
                + "\"builderKeepStorageBytes\":20000000000}"));
    c.put(
        "docker-gc-without-request",
        new Docker(R1, DockerOp.GC_VOLUMES, null, null, null, null, null, null));
    c.put(
        "exec-start",
        new Exec(
            R1,
            ExecOp.START,
            L3,
            "e1",
            List.of("bash", "-c", "./mvnw -B verify"),
            sorted("MAVEN_OPTS", "-Xmx2g", "QITS_TOKEN", "qits_tok_X"),
            "/work/rel-qrels-rr-1",
            null,
            "rel-qrels-rr-1",
            true,
            null,
            true));
    c.put(
        "exec-states",
        new Exec(R1, ExecOp.STATES, L3, null, null, null, null, null, null, null, List.of("e1", "e2")));
    c.put(
        "exec-log-page",
        new Exec(R1, ExecOp.LOG_PAGE, L3, "e1", null, null, null, 4096L, null, null, null));
    c.put("exec-cancel", new Exec(R1, ExecOp.CANCEL, L3, "e1", null, null, null, null));

    // runner -> qits-system, target frames
    c.put(
        "inventory",
        new Inventory(
            List.of(
                new LeaseReport(L1, LeaseState.RUNNING, "sha256:aaa", null, null),
                new LeaseReport(L2, LeaseState.EXITED, "sha256:bbb", 137, null),
                new LeaseReport(L3, LeaseState.FAILED, null, null, "no space left on device"),
                new LeaseReport(L4, LeaseState.STARTING, null, null, null),
                new LeaseReport(L5, LeaseState.ENDED, null, null, null)),
            List.of(WORK_VOLUME)));
    c.put("inventory-empty", new Inventory(List.of(), List.of()));
    c.put(
        "inventory-memory-facts",
        new Inventory(
            List.of(
                new LeaseReport(
                    L1,
                    LeaseState.RUNNING,
                    "sha256:aaa",
                    null,
                    null,
                    2L,
                    1L,
                    3L << 30,
                    null,
                    List.of("10.77.0.53", "1.1.1.1"),
                    true,
                    4L << 30,
                    null,
                    3L),
                new LeaseReport(
                    L2, LeaseState.EXITED, "sha256:bbb", 137, null, 1L, 1L, 4L << 30, true)),
            List.of(),
            new NodeMemory(
                292L,
                297L,
                32L << 30,
                64L << 30,
                12L << 30,
                2,
                20L << 30,
                8L << 30,
                7L << 30,
                0.25,
                16,
                3.5,
                1.5,
                37.0)));
    c.put(
        "inventory-image-build-digest",
        new Inventory(
            List.of(
                new LeaseReport(
                    L6,
                    LeaseState.EXITED,
                    "sha256:ccc",
                    0,
                    null,
                    null,
                    null,
                    null,
                    false,
                    List.of(),
                    false,
                    null,
                    "sha256:" + "cd".repeat(32))),
            List.of(),
            new NodeMemory(null, 297L, null, null, null)));
    c.put(
        "usage",
        new NodeUsage(37.5, 16, 64L << 30, 20L << 30, 500_000_000_000L, 123_456_789_012L));
    c.put("usage-partial", new NodeUsage(null, 4, null, null, null, null));
    // A whole double is spelled as Java spells it, with its ".0": the Go codec must too.
    c.put("usage-whole-percent", new NodeUsage(100.0, 8, null, null, null, null));
    c.put(
        "login-state",
        new LoginState(
            LoginPresence.PRESENT,
            LoginPresence.ABSENT,
            "2026-12-22T04:00:00Z",
            "qits-system-runner-dot-claude-" + ID8));
    c.put(
        "health-checked",
        new HealthChecked(
            true,
            "fine",
            "4b7f1d2e-0c9a-4e8b-b1a2-c3d4e5f6a7b8",
            List.of(
                new CheckResult("docker", true, "29.1.0", sortedData()),
                new CheckResult("disk", false, "92% used", Map.of()))));
    c.put("health-checked-minimal", new HealthChecked(false, null, null, List.of()));
    c.put(
        "sign-in-progress-awaiting-browser",
        new SignInProgress(
            S1,
            "claude",
            SignInState.AWAITING_BROWSER,
            "https://claude.example/oauth/authorize?code=true&client_id=x&state=y",
            null,
            null));
    c.put(
        "sign-in-progress-awaiting-code",
        new SignInProgress(
            S1, "kimi", SignInState.AWAITING_CODE, "https://kimi.example/device", "ABCD-1234", null));
    c.put(
        "sign-in-progress-failed",
        new SignInProgress(S1, "claude", SignInState.FAILED, null, null, "the code was refused"));
    c.put(
        "docker-result",
        new DockerResult(R1, DockerStatus.OK, "hi\n", false, 0, ""));
    c.put("docker-result-refused", new DockerResult(R1, DockerStatus.REFUSED, null, false, null, null));
    c.put(
        "docker-result-not-found",
        new DockerResult(R1, DockerStatus.NOT_FOUND, "no such container", false, null, null));
    c.put(
        "docker-result-failed-truncated",
        new DockerResult(R1, DockerStatus.FAILED, "line 1\nline 2\n", true, 1, "boom\n"));
    c.put(
        "docker-result-gc-images-report",
        new DockerResult(
            R1,
            DockerStatus.OK,
            "{\"scope\":\"NODE\",\"targetId\":\"" + TARGET + "\",\"dryRun\":false,\"examined\":3,"
                + "\"bytesReclaimed\":734003200,\"removed\":[{\"id\":\"sha256:"
                + "ef".repeat(32)
                + "\",\"tags\":[],\"sizeBytes\":734003200,\"reason\":\"DANGLING\"}],"
                + "\"kept\":[{\"id\":\"sha256:"
                + "12".repeat(32)
                + "\",\"tags\":[\""
                + WS_IMAGE
                + "\"],\"sizeBytes\":2147483648,\"reason\":\"IN_USE\"}],"
                + "\"failed\":[],\"stopped\":null}",
            false,
            0,
            null));
    c.put(
        "exec-result-states",
        new ExecResult(
            R1,
            DockerStatus.OK,
            null,
            null,
            null,
            false,
            List.of(
                new ExecReport("e1", ExecState.RUNNING, null, null, null),
                new ExecReport("e2", ExecState.EXITED, 137, true, "killed by the OOM killer"))));
    c.put(
        "exec-result-log-page",
        new ExecResult(R1, DockerStatus.OK, null, "[INFO] BUILD SUCCESS\n", 8192L, true, List.of()));
    c.put(
        "exec-result-refused",
        ExecResult.of(R1, DockerStatus.REFUSED, "at most 4 commands run in one lease"));
    c.put(
        "exec-exited",
        new ExecExited(L3, new ExecReport("e1", ExecState.EXITED, 0, false, null)));
    c.put(
        "exec-exited-cancelled",
        new ExecExited(L3, new ExecReport("e2", ExecState.CANCELLED, null, null, "cancelled")));
    return c;
  }

  private static RunnerCapabilities capabilities() {
    return new SystemRunnerCapabilities(
            true,
            "amd64",
            "linux",
            4,
            "ABCD:EFGH:IJKL",
            "node-1",
            "qits-system-runner-dot-claude-" + ID8,
            true,
            true,
            true,
            true)
        .toWire();
  }

  private static Ack ack(int slots, List<String> adopted, SystemRunnerAck extensions) {
    return new Ack(SystemRunnerProtocol.CAPABILITY_VERSION, slots, adopted, extensions.extensions());
  }

  private static SystemRunnerAck fullAck() {
    return new SystemRunnerAck(
        new SlotImages(REGISTRY + "/qits/workspace", REGISTRY + "/qits/workspace", RELEASE_PREFIX),
        WS_IMAGE,
        sorted("docker.io", "https://mirror.example/docker", "ghcr.io", "https://mirror.example/ghcr"),
        new NodeMirror(
            true,
            true,
            true,
            REGISTRY + "/qits/qits-mirror-node:2026.1222.33227",
            "node-mirror-" + ID8,
            "s3cr3t",
            "https://idp." + D + "/idp/token",
            "https://githost." + D + "/git",
            "https://events." + D,
            "https://projects." + D,
            "https://" + REGISTRY,
            "https://mirror." + D,
            "https://mirror." + D,
            D),
        new NodeMirrorResets(3, 1, 2),
        8000);
  }

  private static SystemRunnerAck gitOnlyAck() {
    return new SystemRunnerAck(
        new SlotImages(REGISTRY + "/qits/workspace", REGISTRY + "/qits/workspace", RELEASE_PREFIX),
        WS_IMAGE,
        new LinkedHashMap<>(),
        NodeMirror.on(
            REGISTRY + "/qits/qits-mirror-node:2026.1222.33227",
            "node-mirror-" + ID8,
            "s3cr3t",
            "https://idp." + D + "/idp/token",
            "https://githost." + D + "/git",
            "https://events." + D,
            "https://projects." + D),
        new NodeMirrorResets(1));
  }

  private static SystemRunnerAck offAck() {
    return new SystemRunnerAck(
        new SlotImages(REGISTRY + "/qits/workspace", REGISTRY + "/qits/workspace", null),
        null,
        null,
        NodeMirror.OFF);
  }

  private static LeaseSpec workspaceSpec() {
    return new LeaseSpec(
        WS_IMAGE,
        sorted("QITS_TOKEN", "qits_tok_X", "TZ", "Europe/Berlin"),
        "1000",
        new Limits("4g", "8g", 4096L, "2", 600));
  }

  private static LeaseEntry workspace() {
    return new LeaseEntry(
        L1,
        SlotType.WORKSPACE,
        DesiredState.RUNNING,
        workspaceSpec(),
        "sha256:aaa",
        "ws-42",
        new Adopt(OLD_WS, OLD_WS),
        2);
  }

  private static LeaseEntry desk() {
    return new LeaseEntry(
        L2,
        SlotType.DESK,
        DesiredState.RUNNING,
        new LeaseSpec(WS_IMAGE, Map.of(), null, null),
        "sha256:bbb",
        "desk-7",
        null);
  }

  private static LeaseEntry release() {
    return new LeaseEntry(
        L3,
        SlotType.RELEASE,
        DesiredState.RUNNING,
        new LeaseSpec(
            RELEASE_IMAGE,
            sorted(
                SystemRunnerProtocol.RELEASE_IMAGE_BUILDER,
                SystemRunnerProtocol.IMAGE_BUILDER_ROOTLESS,
                SystemRunnerProtocol.RELEASE_STEP,
                "./mvnw -B verify"),
            "1001",
            new Limits("4000m", null, null, null, null),
            MountPolicy.GIT_READ_ONLY,
            List.of("kvm")),
        "sha256:ddd",
        "rel-qrels-rr-1",
        null,
        0,
        "4000m",
        null,
        new LeaseRepository("qits", "qits-system-golib"),
        null,
        5);
  }

  private static LeaseEntry preparer() {
    return new LeaseEntry(
        L4,
        SlotType.RELEASE,
        DesiredState.RUNNING,
        new LeaseSpec(RELEASE_IMAGE, Map.of(), "1001", new Limits("1g", null, 2048L, null, null)),
        "sha256:eee",
        null,
        null,
        1,
        null,
        SystemRunnerProtocol.ROLE_PREPARER);
  }

  private static LeaseEntry imageBuild() {
    return new LeaseEntry(
        L5,
        SlotType.IMAGE_BUILD,
        DesiredState.RUNNING,
        new LeaseSpec(
            BUILDKIT_IMAGE,
            sorted(SystemRunnerProtocol.IMAGE_BUILD_REGISTRY_AUTH, "{\"auths\":{}}"),
            null,
            new Limits("2000m", null, null, null, null)),
        "sha256:fff",
        "rel-qrels-rr-1",
        null,
        0,
        "2000m",
        null,
        null,
        new ImageBuild(
            "worktrees/qits-system-golib",
            ".",
            "docker",
            "Dockerfile",
            "runtime",
            REGISTRY + "/qits/qits-system-runner:2026.1222.40000",
            true,
            null,
            sorted("GO_VERSION", "1.27.4", "VERSION", "2026.1222.40000"),
            List.of(REGISTRY + "/qits/qits-system-runner:latest"),
            REGISTRY + "/qits/qits-system-runner:buildcache",
            true),
        0);
  }

  private static LeaseEntry imageBuildGit() {
    return new LeaseEntry(
        L6,
        SlotType.IMAGE_BUILD,
        DesiredState.RUNNING,
        new LeaseSpec(
            BUILDKIT_IMAGE,
            sorted(
                SystemRunnerProtocol.IMAGE_BUILD_GIT_SHA,
                SHA,
                SystemRunnerProtocol.IMAGE_BUILD_GIT_TOKEN,
                "qits_tok_G",
                SystemRunnerProtocol.IMAGE_BUILD_GIT_URL,
                "https://githost." + D + "/git/qits/qits-system-golib.git"),
            null,
            new Limits("2000m", null, null, null, null)),
        "sha256:999",
        null,
        null,
        0,
        "2000m",
        null,
        new LeaseRepository("qits", "qits-system-golib"),
        new ImageBuild(
            null, null, null, null, null, null, false, "out", Map.of(), List.of(), null, false),
        7);
  }

  /** A map in key order, as a Go map encodes: pairs of key and value. */
  private static Map<String, String> sorted(String... pairs) {
    Map<String, String> unsorted = new LinkedHashMap<>();
    for (int i = 0; i < pairs.length; i += 2) {
      unsorted.put(pairs[i], pairs[i + 1]);
    }
    Map<String, String> map = new LinkedHashMap<>();
    unsorted.keySet().stream().sorted().forEach(k -> map.put(k, unsorted.get(k)));
    return map;
  }

  private static Map<String, Object> sortedData() {
    Map<String, Object> data = new LinkedHashMap<>();
    data.put("containers", 7);
    data.put("ratio", 0.5);
    data.put("version", "29.1.0");
    return data;
  }

  // --- reading and writing -----------------------------------------------------------------------

  /** A decoded frame as the runner and the host read it: Ack and Hello through their typed views. */
  private static RunnerMessage retype(RunnerMessage message) {
    if (message instanceof Ack a) {
      return new Ack(
          a.capabilityVersion(), a.slots(), a.adopted(), SystemRunnerAck.of(a).extensions());
    }
    if (message instanceof Hello h) {
      return new Hello(
          h.runnerVersion(),
          h.capabilityVersion(),
          h.slots(),
          h.capabilities() == null ? null : SystemRunnerCapabilities.of(h.capabilities()).toWire(),
          h.held(),
          Map.of());
    }
    return message;
  }

  private static String encode(RunnerMessage message) {
    return SystemRunnerCodecTest.Json.write(CODEC.encode(message));
  }

  private static String read(String name) throws IOException {
    return Files.readString(DIR.resolve(name + ".json"), StandardCharsets.UTF_8);
  }

  private static List<String> files() throws IOException {
    try (Stream<Path> paths = Files.list(DIR)) {
      return paths
          .map(p -> p.getFileName().toString())
          .filter(n -> n.endsWith(".json"))
          .map(n -> n.substring(0, n.length() - ".json".length()))
          .sorted()
          .toList();
    }
  }

  /**
   * A JSON reader shaped like the two the peers use (Jackson, and Vert.x on top of it): objects in
   * arrival order, an integer as {@code Integer}, {@code Long} or {@code BigInteger} by size, any
   * other number as {@code Double}. Test-only, so this jar keeps its one dependency.
   */
  static final class Parser {
    private final String s;
    private int i;

    Parser(String s) {
      this.s = s;
    }

    Object parseDocument() {
      Object value = value();
      ws();
      if (i != s.length()) {
        throw new IllegalArgumentException("trailing content at " + i);
      }
      return value;
    }

    private Object value() {
      ws();
      char c = s.charAt(i);
      switch (c) {
        case '{' -> {
          i++;
          Map<String, Object> map = new LinkedHashMap<>();
          ws();
          if (s.charAt(i) == '}') {
            i++;
            return map;
          }
          while (true) {
            ws();
            String key = string();
            ws();
            expect(':');
            map.put(key, value());
            ws();
            if (s.charAt(i) == ',') {
              i++;
            } else {
              expect('}');
              return map;
            }
          }
        }
        case '[' -> {
          i++;
          List<Object> list = new ArrayList<>();
          ws();
          if (s.charAt(i) == ']') {
            i++;
            return list;
          }
          while (true) {
            list.add(value());
            ws();
            if (s.charAt(i) == ',') {
              i++;
            } else {
              expect(']');
              return list;
            }
          }
        }
        case '"' -> {
          return string();
        }
        default -> {
          if (s.startsWith("true", i)) {
            i += 4;
            return true;
          }
          if (s.startsWith("false", i)) {
            i += 5;
            return false;
          }
          if (s.startsWith("null", i)) {
            i += 4;
            return null;
          }
          return number();
        }
      }
    }

    private Object number() {
      int start = i;
      while (i < s.length() && "+-0123456789.eE".indexOf(s.charAt(i)) >= 0) {
        i++;
      }
      String text = s.substring(start, i);
      if (text.contains(".") || text.contains("e") || text.contains("E")) {
        return Double.parseDouble(text);
      }
      BigInteger big = new BigInteger(text);
      if (big.bitLength() < 32) {
        return big.intValue();
      }
      if (big.bitLength() < 64) {
        return big.longValue();
      }
      return big;
    }

    private String string() {
      expect('"');
      StringBuilder out = new StringBuilder();
      while (true) {
        char c = s.charAt(i++);
        if (c == '"') {
          return out.toString();
        }
        if (c != '\\') {
          out.append(c);
          continue;
        }
        char e = s.charAt(i++);
        switch (e) {
          case '"', '\\', '/' -> out.append(e);
          case 'b' -> out.append('\b');
          case 'f' -> out.append('\f');
          case 'n' -> out.append('\n');
          case 'r' -> out.append('\r');
          case 't' -> out.append('\t');
          case 'u' -> {
            out.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
            i += 4;
          }
          default -> throw new IllegalArgumentException("bad escape at " + i);
        }
      }
    }

    private void expect(char c) {
      if (s.charAt(i) != c) {
        throw new IllegalArgumentException("expected '" + c + "' at " + i);
      }
      i++;
    }

    private void ws() {
      while (i < s.length() && Character.isWhitespace(s.charAt(i))) {
        i++;
      }
    }
  }
}
