package eu.wohlben.qits.systemrunner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.runner.toolkit.RunnerDocker;
import eu.wohlben.qits.runner.toolkit.RunnerIdentity;
import eu.wohlben.qits.runner.toolkit.TeardownItem;
import eu.wohlben.qits.runner.toolkit.testing.FakeDocker;
import eu.wohlben.qits.systemrunner.protocol.NodeMirror;
import eu.wohlben.qits.systemrunner.protocol.NodeMirrorResets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/**
 * The node mirror and the git routing file against {@link FakeDocker} (qits-3003): on creates the
 * container under its derived name, on the lease network with its alias, the lease's resolvers,
 * its environment, its state volume and its memory cap; healthy routes the leases' git reads
 * through it, anything else leaves the file empty; off removes the container and keeps the state;
 * a moved stamp replaces it. The plane runs no thread of its own, so a test needs no close.
 */
@EnabledOnOs(OS.LINUX)
class NodeMirrorPlaneTest {

  private static final RunnerIdentity IDENTITY = SystemRunnerIdentity.IDENTITY;
  private static final String TARGET = "r1";
  private static final String MIRROR = "qits-system-runner-mirror-r1";
  private static final String STATE = "qits-system-runner-mirror-state-r1";
  private static final String NODE_GIT = "qits-system-runner-node-git-r1";
  private static final String ARTIFACTS_VOLUME = "qits-system-runner-mirror-artifacts-r1";
  private static final String IMAGES_VOL = "qits-system-runner-mirror-images-r1";
  private static final String BUILD_NET = "qits-system-runner-build-r1";
  private static final String WRITER = "qits-system-runner-node-git-write-r1";
  private static final String PROBER = "qits-system-runner-mirror-probe-r1";
  private static final String LEASE_NET = "qits-system-runner-leases-r1";
  private static final String RUNNER_IMAGE = "registry.example:5000/qits/qits-system-runner:1";
  private static final String IMAGE = "registry.example:5000/qits/qits-mirror-node:2026.1202.1";
  private static final String GITHOST = "https://githost.qits.example.eu/git";
  private static final String SECRET = "s3cr3t-mirror-secret";

  private static final NodeMirror ON =
      NodeMirror.on(
          IMAGE,
          "node-mirror-client",
          SECRET,
          "https://idp.qits.example.eu/idp/token",
          GITHOST,
          "https://events.qits.example.eu",
          "https://projects.qits.example.eu");

  private static final String GATEWAY = "172.30.0.1";

  /**
   * A git-only mirror's ({@link #ON}) routing probe: plain {@code /ready}, byte-identical to
   * before qits-3004 (so a mirror image that predates it still routes git once the runner
   * upgrades ahead of the image's own pin).
   */
  private static final String READY = "http://172.30.0.1:47380/ready";

  /** The git part's own readiness, asked instead of {@value #READY} only while artifacts is also on. */
  private static final String READY_GIT = "http://172.30.0.1:47380/ready/git";

  private static final String ROUTING =
      "[url \"http://172.30.0.1:47380/git/\"]\n"
          + "\tinsteadOf = https://githost.qits.example.eu/git/\n"
          + "[url \"https://githost.qits.example.eu/\"]\n"
          + "\tpushInsteadOf = https://githost.qits.example.eu/\n";

  @TempDir Path dir;
  private FakeDocker docker;
  private RunnerDocker runnerDocker;

  private NodeMirrorPlane plane;

  /** The images handed to the runner's registry pull, and what it answers. */
  private final List<String> pulled = new java.util.ArrayList<>();

  private Optional<String> pullAnswer = Optional.empty();

  @BeforeEach
  void setUp() throws Exception {
    docker = new FakeDocker(dir);
    runnerDocker = new RunnerDocker(IDENTITY, docker.binary(), Duration.ofSeconds(10));
    // the writer is a --rm container: answered, so the fake keeps no state of it
    docker.answerFor("run", NodeMirrorPlane.WRITER_ARG0, 0, "", "");
    docker.answerFor("run", NodeMirrorPlane.ARTIFACTS_WRITER_ARG0, 0, "", "");
    docker.answerFor("run", NodeMirrorPlane.OPENER_ARG0, 0, "", "");
    // the lease network's inspect: present (ensure) and its gateway, one answer for both
    docker.answerFor("network-inspect", LEASE_NET, 0, GATEWAY + " \n", "");
    // the reachability probe from the lease network: reached unless a test says otherwise
    docker.answerFor("run", READY, 0, "", "");
    docker.answerFor("run", READY_GIT, 0, "", "");
    plane = plane();
  }

  private NodeMirrorPlane plane() {
    return new NodeMirrorPlane(
        IDENTITY,
        TARGET,
        runnerDocker,
        new LeaseNetwork(IDENTITY, TARGET, runnerDocker),
        () -> Optional.of(RUNNER_IMAGE),
        image -> {
          pulled.add(image);
          return pullAnswer;
        },
        dir.resolve("runner-state"),
        BUILD_NET);
  }

  @Test
  void anAbsentImageComesThroughTheRunnersRegistryPullNeverAnAnonymousDockerPull()
      throws Exception {
    mirrorAbsent();
    docker.answerFor("image-inspect", IMAGE, 1, "", "Error: No such image: " + IMAGE);

    plane.converge(ON);

    assertEquals(List.of(IMAGE), pulled);
    assertTrue(docker.calls("pull").isEmpty(), docker.calls()::toString);
    assertFalse(docker.calls("create").isEmpty(), docker.calls()::toString);
  }

  @Test
  void aRefusedPullCreatesNoMirrorAndRoutesToGithost() throws Exception {
    mirrorAbsent();
    docker.answerFor("image-inspect", IMAGE, 1, "", "Error: No such image: " + IMAGE);
    pullAnswer = Optional.of("unauthorized: client credentials required");

    plane.converge(ON);

    assertEquals(List.of(IMAGE), pulled);
    assertTrue(docker.calls("create").isEmpty(), docker.calls()::toString);
  }

  @Test
  void aPresentImageIsNeverPulled() throws Exception {
    mirrorAbsent();
    docker.answerFor("image-inspect", IMAGE, 0, "sha256:aaaa\n", "");

    plane.converge(ON);

    assertTrue(pulled.isEmpty(), pulled::toString);
  }

  private void mirrorIs(String stamp, String status, String health) throws Exception {
    docker.answerFor("inspect", MIRROR, 0, stamp + "|" + status + "|" + health + "\n", "");
  }

  private void mirrorAbsent() throws Exception {
    docker.answerFor("inspect", MIRROR, 1, "", "Error: No such object: " + MIRROR);
  }

  // --- on -----------------------------------------------------------------------------------------

  @Test
  void onCreatesTheMirrorOnTheHostNetworkBoundToTheLeaseGatewayWithItsEnvStateAndMemoryCap()
      throws Exception {
    mirrorAbsent();

    plane.converge(ON);

    List<String> create = docker.calls("create").getFirst();
    // the driver renders the environment sorted by key
    String stamp = plane.desired(ON, GATEWAY).stamp();
    assertEquals(
        List.of(
            "create",
            "--name",
            MIRROR,
            "--network",
            "host",
            "--label",
            "qits.system.runner.mirror=" + stamp,
            "--memory",
            "536870912",
            "--restart",
            "unless-stopped",
            "-v",
            STATE + ":/var/lib/qits-mirror-node",
            "-e",
            "QITS_MIRROR_NODE_BIND_ADDRESS=" + GATEWAY,
            "-e",
            "QITS_MIRROR_NODE_CLIENT_ID=node-mirror-client",
            "-e",
            "QITS_MIRROR_NODE_CLIENT_SECRET=" + SECRET,
            "-e",
            "QITS_MIRROR_NODE_DATA_DIR=/var/lib/qits-mirror-node",
            "-e",
            "QITS_MIRROR_NODE_EVENTS_URL=https://events.qits.example.eu",
            "-e",
            "QITS_MIRROR_NODE_GITHOST_URL=" + GITHOST,
            "-e",
            "QITS_MIRROR_NODE_PORT=47380",
            "-e",
            "QITS_MIRROR_NODE_PROJECTS_URL=https://projects.qits.example.eu",
            "-e",
            "QITS_MIRROR_NODE_TOKEN_URL=https://idp.qits.example.eu/idp/token",
            IMAGE),
        FakeDocker.withoutConfig(create));
    assertFalse(create.contains("qits.system.runner=r1"), "never the owner label");
    assertFalse(create.contains("--dns") || create.contains("--network-alias"), "the host's own");
    assertTrue(
        has(
            List.of(
                "network",
                "inspect",
                "--format",
                "{{range .IPAM.Config}}{{.Gateway}} {{end}}",
                LEASE_NET)),
        "the gateway is read from the lease network: " + docker.calls());
    assertFalse(stamp.contains(SECRET));
    assertTrue(has(List.of("start", MIRROR)), docker.calls()::toString);
    assertEquals(Map.of("qits.system.runner.mirror", "state"), docker.volumes().get(STATE));
  }

  @Test
  void aLeaseNetworkWithoutAnIpv4GatewayRunsNoMirrorAndRoutesNothing() throws Exception {
    mirrorAbsent();
    docker.answerFor("network-inspect", LEASE_NET, 0, "fd00::1 \n", "");

    plane.converge(ON);

    assertTrue(docker.calls("create").isEmpty(), docker.calls()::toString);
    assertEquals("", plane.written());
  }

  @Test
  void aRunningMirrorOfTheConfiguredStampIsLeftAlone() throws Exception {
    mirrorIs(plane.desired(ON, GATEWAY).stamp(), "running", "starting");

    plane.converge(ON);

    assertTrue(docker.calls("create").isEmpty(), docker.calls()::toString);
    assertTrue(docker.calls("rm").isEmpty());
    assertTrue(docker.calls("stop").isEmpty());
  }

  @Test
  void aMovedStampReplacesTheMirrorAndKeepsItsStateVolume() throws Exception {
    docker.volume(STATE, Map.of("qits.system.runner.mirror", "state"));
    mirrorIs("0123456789abcdef", "running", "healthy");

    plane.converge(ON);

    assertTrue(has(List.of("stop", "-t", "10", MIRROR)), docker.calls()::toString);
    assertTrue(has(List.of("rm", "-f", MIRROR)), docker.calls()::toString);
    assertEquals(1, docker.calls("create").size());
    assertTrue(docker.volumes().containsKey(STATE), "the state volume rides across");
  }

  @Test
  void theStampMovesWithTheImageTheSecretAndTheGatewayAndNeverCarriesTheSecret() {
    String stamp = plane.desired(ON, GATEWAY).stamp();
    NodeMirror bumped =
        NodeMirror.on(
            IMAGE.replace("2026.1202.1", "2026.1203.1"),
            ON.clientId(),
            SECRET,
            ON.tokenUrl(),
            GITHOST,
            ON.eventsUrl(),
            ON.projectsUrl());
    NodeMirror rotated =
        NodeMirror.on(
            IMAGE,
            ON.clientId(),
            "another-secret",
            ON.tokenUrl(),
            GITHOST,
            ON.eventsUrl(),
            ON.projectsUrl());
    assertNotEquals(stamp, plane.desired(bumped, GATEWAY).stamp());
    assertNotEquals(stamp, plane.desired(rotated, GATEWAY).stamp());
    assertNotEquals(stamp, plane.desired(ON, "172.31.0.1").stamp(), "a moved gateway");
    assertEquals(stamp, plane.desired(ON, GATEWAY).stamp(), "the same inputs, the same stamp");
  }

  // --- the routing file against real git (qits-3220) ---------------------------------------------

  /** A repository whose global and system config is only {@code routing}, origin {@code origin}. */
  private Path gitRepo(String routing, String origin) throws Exception {
    Path config = dir.resolve("routing-gitconfig");
    Files.writeString(config, routing);
    Path repo = dir.resolve("repo");
    git(repo.getParent(), Map.of(), config, "init", "-q", repo.toString());
    git(repo, Map.of(), config, "remote", "add", "origin", origin);
    return repo;
  }

  /** {@code git <args>} in {@code repo} with {@code globalConfig} as its only outside config. */
  private static String git(Path repo, Map<String, String> env, Path globalConfig, String... args)
      throws Exception {
    List<String> argv = new java.util.ArrayList<>(List.of("git"));
    argv.addAll(List.of(args));
    ProcessBuilder pb = new ProcessBuilder(argv).directory(repo.toFile()).redirectErrorStream(true);
    pb.environment().put("GIT_CONFIG_GLOBAL", globalConfig.toString());
    pb.environment().put("GIT_CONFIG_NOSYSTEM", "1");
    pb.environment().keySet().removeIf(k -> k.startsWith("GIT_CONFIG_") && !k.equals("GIT_CONFIG_GLOBAL") && !k.equals("GIT_CONFIG_NOSYSTEM"));
    pb.environment().putAll(env);
    Process p = pb.start();
    String out = new String(p.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).trim();
    assertEquals(0, p.waitFor(), "git " + String.join(" ", args) + ": " + out);
    return out;
  }

  private static boolean gitInstalled() {
    try {
      return new ProcessBuilder("git", "--version").start().waitFor() == 0;
    } catch (Exception e) {
      return false;
    }
  }

  @Test
  void withRealGitAPlainPushLandsOnTheGithostNotTheMirror() throws Exception {
    org.junit.jupiter.api.Assumptions.assumeTrue(gitInstalled(), "git is not installed");
    Path repo = gitRepo(ROUTING, GITHOST + "/qits/repo");
    Path config = dir.resolve("routing-gitconfig");
    assertEquals(
        GITHOST + "/qits/repo",
        git(repo, Map.of(), config, "remote", "get-url", "--push", "origin"));
  }

  private static final String ELSEWHERE = "https://push.example.eu/git";

  @Test
  void withRealGitAContainersOwnPushRuleWins() throws Exception {
    org.junit.jupiter.api.Assumptions.assumeTrue(gitInstalled(), "git is not installed");
    Path repo = gitRepo(ROUTING, GITHOST + "/qits/repo");
    Path config = dir.resolve("routing-gitconfig");
    // a later config scope that sends githost's pushes elsewhere
    Map<String, String> rule =
        Map.of(
            "GIT_CONFIG_COUNT", "1",
            "GIT_CONFIG_KEY_0", "url." + ELSEWHERE + "/.pushInsteadOf",
            "GIT_CONFIG_VALUE_0", GITHOST + "/");
    assertEquals(ELSEWHERE + "/qits/repo", git(repo, rule, config, "remote", "get-url", "--push", "origin"));
    // and the -c form
    assertEquals(
        ELSEWHERE + "/qits/repo",
        git(
            repo,
            Map.of(),
            config,
            "-c",
            "url." + ELSEWHERE + "/.pushInsteadOf=" + GITHOST + "/",
            "remote",
            "get-url",
            "--push",
            "origin"));
  }

  @Test
  void withRealGitReadsStillGoThroughTheMirror() throws Exception {
    org.junit.jupiter.api.Assumptions.assumeTrue(gitInstalled(), "git is not installed");
    Path repo = gitRepo(ROUTING, GITHOST + "/qits/repo");
    Path config = dir.resolve("routing-gitconfig");
    assertEquals(
        "http://172.30.0.1:47380/git/qits/repo",
        git(repo, Map.of(), config, "remote", "get-url", "origin"));
  }

  @Test
  void aForeignContainerUnderTheMirrorsNameIsLeftAlone() throws Exception {
    mirrorIs("<no value>", "running", "");

    plane.converge(ON);
    plane.converge(NodeMirror.OFF);

    assertTrue(docker.calls("create").isEmpty(), docker.calls()::toString);
    assertTrue(docker.calls("rm").isEmpty());
    assertTrue(docker.calls("stop").isEmpty());
  }

  @Test
  void aReplaceEmptiesTheRoutingBeforeTheMirrorStops() throws Exception {
    docker.volume(STATE, Map.of("qits.system.runner.mirror", "state"));
    mirrorIs(plane.desired(ON, GATEWAY).stamp(), "running", "healthy");
    plane.converge(ON);
    assertEquals(ROUTING, plane.written());
    // a new image or a switched option moves the stamp: the running mirror is replaced
    mirrorIs("0123456789abcdef", "running", "healthy");
    int before = docker.calls().size();

    plane.converge(ON);

    List<List<String>> calls =
        docker.calls().subList(before, docker.calls().size()).stream()
            .map(FakeDocker::withoutConfig)
            .toList();
    int emptied =
        indexOf(
            calls,
            c -> c.contains(NodeMirrorPlane.WRITER_ARG0)
                && c.contains(NodeMirrorPlane.CONTENT_ENV + "="));
    int stopped = indexOf(calls, c -> c.equals(List.of("stop", "-t", "10", MIRROR)));
    assertTrue(emptied >= 0 && emptied < stopped, calls::toString);
    assertEquals("", plane.written(), "no lease is routed to a mirror that is being replaced");
  }

  /**
   * qits-3545, seen on qits-laptop: a replace began, the runner that stopped the old mirror was
   * retired before it removed it, and its successor could not write the routing (the node's disk was
   * full). The stopped mirror serves nothing, so it is replaced without waiting for the routing.
   */
  @Test
  void aStoppedMirrorIsReplacedEvenWhenItsRoutingCannotBeSentBack() throws Exception {
    docker.volume(STATE, Map.of("qits.system.runner.mirror", "state"));
    mirrorIs("0123456789abcdef", "exited", "");
    docker.answerFor("run", NodeMirrorPlane.WRITER_ARG0, 125, "", "docker: no space left on device");

    plane.converge(ON);

    assertTrue(has(List.of("rm", "-f", MIRROR)), docker.calls()::toString);
    assertEquals(1, docker.calls("create").size(), docker.calls()::toString);
  }

  @Test
  void aRunningMirrorStillWaitsForItsRoutingBeforeItIsReplaced() throws Exception {
    docker.volume(STATE, Map.of("qits.system.runner.mirror", "state"));
    mirrorIs(plane.desired(ON, GATEWAY).stamp(), "running", "healthy");
    plane.converge(ON);
    assertEquals(ROUTING, plane.written());
    mirrorIs("0123456789abcdef", "running", "healthy");
    docker.answerFor("run", NodeMirrorPlane.WRITER_ARG0, 125, "", "docker: no space left on device");

    plane.converge(ON);

    assertFalse(has(List.of("stop", "-t", "10", MIRROR)), docker.calls()::toString);
    assertFalse(has(List.of("rm", "-f", MIRROR)), docker.calls()::toString);
    assertTrue(docker.calls("create").isEmpty(), docker.calls()::toString);
  }

  @Test
  void offRemovesAStoppedMirrorEvenWhenItsRoutingCannotBeSentBack() throws Exception {
    mirrorIs(plane.desired(ON, GATEWAY).stamp(), "running", "healthy");
    plane.converge(ON);
    mirrorIs(plane.desired(ON, GATEWAY).stamp(), "exited", "");
    docker.answerFor("run", NodeMirrorPlane.WRITER_ARG0, 125, "", "docker: no space left on device");

    plane.converge(NodeMirror.OFF);

    assertTrue(has(List.of("rm", "-f", MIRROR)), docker.calls()::toString);
  }

  // --- off ----------------------------------------------------------------------------------------

  @Test
  void offStopsAndRemovesTheMirrorKeepsTheStateVolumeAndEmptiesTheRouting() throws Exception {
    docker.volume(STATE, Map.of("qits.system.runner.mirror", "state"));
    mirrorIs(plane.desired(ON, GATEWAY).stamp(), "running", "healthy");
    plane.converge(ON);
    assertEquals(ROUTING, plane.written());

    mirrorIs(plane.desired(ON, GATEWAY).stamp(), "running", "healthy");
    int before = docker.calls().size();
    plane.converge(NodeMirror.OFF);

    List<List<String>> calls =
        docker.calls().subList(before, docker.calls().size()).stream()
            .map(FakeDocker::withoutConfig)
            .toList();
    int emptied =
        indexOf(
            calls,
            c -> c.contains(NodeMirrorPlane.WRITER_ARG0)
                && c.contains(NodeMirrorPlane.CONTENT_ENV + "="));
    int stopped = indexOf(calls, c -> c.equals(List.of("stop", "-t", "10", MIRROR)));
    assertTrue(emptied >= 0 && emptied < stopped, "routing emptied before the mirror stops: " + calls);
    assertTrue(has(List.of("stop", "-t", "10", MIRROR)), docker.calls()::toString);
    assertTrue(has(List.of("rm", "-f", MIRROR)), docker.calls()::toString);
    assertTrue(docker.volumes().containsKey(STATE), "turned off, the mirror keeps its clones");
    assertEquals("", plane.written());
    assertEquals("", lastWritten());
  }

  @Test
  void anAckWithoutTheKeyIsOffAndAnAbsentMirrorCostsOneInspect() throws Exception {
    mirrorAbsent();

    plane.converge(null);

    assertTrue(docker.calls("create").isEmpty());
    assertTrue(docker.calls("rm").isEmpty());
    assertTrue(docker.calls("stop").isEmpty());
    assertEquals("", plane.written(), "written once at the start, empty");
  }

  // --- the reset (qits-3021) ---------------------------------------------------------------------

  private static final NodeMirrorResets RESET_1 = new NodeMirrorResets(1);

  private Path resetsFile() {
    return dir.resolve("runner-state").resolve(NodeMirrorPlane.RESETS_FILE);
  }

  @Test
  void aResetWithTheOptionOffRemovesTheStateVolumeKeepsTheRoutingVolumeAndIsRecorded()
      throws Exception {
    docker.volume(STATE, Map.of("qits.system.runner.mirror", "state"));
    docker.volume(NODE_GIT, Map.of("qits.system.runner", TARGET));
    mirrorAbsent();

    plane.converge(NodeMirror.OFF, RESET_1);

    assertFalse(docker.volumes().containsKey(STATE), "the cache is gone");
    assertTrue(docker.volumes().containsKey(NODE_GIT), "running leases mount the routing volume");
    assertTrue(docker.calls("create").isEmpty(), "off: nothing comes back");
    assertEquals("", plane.written(), "leases clone from githost");
    assertEquals("{\"git\":1}\n", Files.readString(resetsFile()));
    assertEquals(RESET_1, plane.applied());
    assertEquals(
        Map.of("git", 1L, "artifacts", 0L, "images", 0L),
        TargetHealthChecks.nodeMirror(plane, NodeMirror.OFF).data().get("resets"));

    int calls = docker.calls().size();
    plane.converge(NodeMirror.OFF, RESET_1);
    assertFalse(
        docker.calls().subList(calls, docker.calls().size()).stream()
            .anyMatch(c -> c.contains("volume") && c.contains("rm")),
        "an applied generation is not applied again");
  }

  @Test
  void aResetWithTheOptionOnEmptiesTheRoutingFirstThenRemovesMirrorAndVolumeAndClonesAfresh()
      throws Exception {
    docker.volume(STATE, Map.of("qits.system.runner.mirror", "state"));
    docker.volume(NODE_GIT, Map.of("qits.system.runner", TARGET));
    mirrorIs(plane.desired(ON, GATEWAY).stamp(), "running", "healthy");
    plane.converge(ON);
    assertEquals(ROUTING, plane.written());
    // the mirror the reset finds: gone stale (the fake answers one inspect for every look, so the
    // stale stamp is what the reconcile after the reset sees too, and replaces)
    mirrorIs("0123456789abcdef", "running", "healthy");
    int before = docker.calls().size();

    plane.converge(ON, RESET_1);

    List<List<String>> calls =
        docker.calls().subList(before, docker.calls().size()).stream()
            .map(FakeDocker::withoutConfig)
            .toList();
    int emptied =
        indexOf(
            calls,
            c -> c.contains(NodeMirrorPlane.WRITER_ARG0)
                && c.contains(NodeMirrorPlane.CONTENT_ENV + "="));
    int stopped = indexOf(calls, c -> c.equals(List.of("stop", "-t", "10", MIRROR)));
    int removed = indexOf(calls, c -> c.equals(List.of("rm", "-f", MIRROR)));
    int volumeGone = indexOf(calls, c -> c.equals(List.of("volume", "rm", STATE)));
    int volumeBack =
        indexOf(calls, c -> c.size() > 1 && c.get(0).equals("volume") && c.get(1).equals("create") && c.contains(STATE));
    int created = indexOf(calls, c -> c.getFirst().equals("create"));
    assertTrue(emptied >= 0 && emptied < stopped, calls::toString);
    assertTrue(stopped < removed && removed < volumeGone, calls::toString);
    assertTrue(volumeGone < volumeBack && volumeBack < created, calls::toString);
    assertEquals("", plane.written(), "githost until the fresh mirror is healthy and reachable");
    assertTrue(docker.volumes().containsKey(STATE), "a fresh, empty state volume");
    assertTrue(docker.volumes().containsKey(NODE_GIT));
    assertEquals(RESET_1, plane.applied());
  }

  @Test
  void aResetThatCannotRemoveTheVolumeRecordsNothingAndIsTriedAgainAtTheNextLook()
      throws Exception {
    mirrorAbsent();
    docker.answerFor("volume-rm", STATE, 1, "", "Error response from daemon: remove " + STATE + ": volume is in use");

    plane.converge(NodeMirror.OFF, RESET_1);

    assertEquals(NodeMirrorResets.NONE, plane.applied());
    assertFalse(Files.exists(resetsFile()));

    docker.answerFor("volume-rm", STATE, 0, STATE + "\n", "");
    plane.converge(NodeMirror.OFF, RESET_1);
    assertEquals(RESET_1, plane.applied());
  }

  /**
   * qits-3545: a release lease or the preparer reads the state volume read-only. The reset waits
   * for them and leaves the mirror and its routing alone meanwhile, rather than removing the mirror
   * at every look only to find the volume still in use.
   */
  @Test
  void aGitResetWaitsWhileAReleaseContainerMountsTheStateVolumeAndTouchesNothingMeanwhile()
      throws Exception {
    docker.volume(STATE, Map.of("qits.system.runner.mirror", "state"));
    mirrorIs(plane.desired(ON, GATEWAY).stamp(), "running", "healthy");
    plane.converge(ON);
    assertEquals(ROUTING, plane.written());
    docker.answerFor("ps", "{{.Names}}", 0, MIRROR + "\nqits-system-runner-lease-l1-r1\n", "");
    int before = docker.calls().size();

    plane.converge(ON, RESET_1);

    List<List<String>> calls = docker.calls().subList(before, docker.calls().size());
    assertTrue(
        calls.stream().anyMatch(c -> c.contains("volume=" + STATE)), calls::toString);
    assertTrue(calls.stream().noneMatch(c -> c.contains("rm")), calls::toString);
    assertTrue(docker.volumes().containsKey(STATE));
    assertEquals(ROUTING, plane.written(), "the mirror keeps serving while the reset waits");
    assertEquals(NodeMirrorResets.NONE, plane.applied());

    docker.answerFor("ps", "{{.Names}}", 0, MIRROR + "\n", "");
    plane.converge(ON, RESET_1);
    assertEquals(RESET_1, plane.applied(), "the mirror's own mount never holds it back");
  }

  @Test
  void aGitResetWaitsWhileDockerCannotSayWhoMountsTheStateVolume() throws Exception {
    docker.volume(STATE, Map.of("qits.system.runner.mirror", "state"));
    mirrorAbsent();
    docker.answerFor("ps", "{{.Names}}", 1, "", "Cannot connect to the Docker daemon");

    plane.converge(NodeMirror.OFF, RESET_1);

    assertTrue(docker.volumes().containsKey(STATE));
    assertEquals(NodeMirrorResets.NONE, plane.applied());
  }

  @Test
  void aForeignContainerUnderTheNameRefusesTheResetAndIsLeftAlone() throws Exception {
    docker.volume(STATE, Map.of("qits.system.runner.mirror", "state"));
    docker.answerFor("inspect", MIRROR, 0, "<no value>|running|\n", "");

    plane.converge(NodeMirror.OFF, RESET_1);

    assertTrue(docker.calls("rm").isEmpty(), docker.calls()::toString);
    assertTrue(docker.volumes().containsKey(STATE));
    assertEquals(NodeMirrorResets.NONE, plane.applied());
  }

  @Test
  void theAppliedGenerationOutlivesTheProcessAndAnAbsentOrUnreadableRecordIsZero()
      throws Exception {
    mirrorAbsent();
    assertEquals(NodeMirrorResets.NONE, plane.applied(), "no record: generation 0");
    plane.converge(NodeMirror.OFF, new NodeMirrorResets(4));

    NodeMirrorPlane restarted = plane();
    assertEquals(new NodeMirrorResets(4), restarted.applied());
    int before = docker.calls().size();
    restarted.converge(NodeMirror.OFF, new NodeMirrorResets(4));
    assertFalse(
        docker.calls().subList(before, docker.calls().size()).stream()
            .anyMatch(c -> c.contains("volume") && c.contains("rm")),
        "a restart does not reset again");

    Files.writeString(resetsFile(), "not json");
    assertEquals(NodeMirrorResets.NONE, plane().applied());
  }

  @Test
  void noResetAskedTouchesNoVolume() throws Exception {
    docker.volume(STATE, Map.of("qits.system.runner.mirror", "state"));
    mirrorAbsent();

    plane.converge(NodeMirror.OFF, null);
    plane.converge(NodeMirror.OFF, NodeMirrorResets.NONE);

    assertTrue(docker.volumes().containsKey(STATE));
    assertFalse(Files.exists(resetsFile()));
  }

  // --- the routing file ---------------------------------------------------------------------------

  @Test
  void aHealthyMirrorRoutesTheLeasesGitReadsThroughItAndPushesToGithost() throws Exception {
    mirrorIs(plane.desired(ON, GATEWAY).stamp(), "running", "healthy");

    plane.converge(ON);

    assertEquals(ROUTING, plane.written());
    assertEquals(ROUTING, lastWritten());
    List<String> write = writes().getLast();
    assertEquals(
        List.of(
            "run",
            "--rm",
            "--name",
            WRITER,
            "--network",
            "none",
            "-v",
            NODE_GIT + ":/node-git",
            "-e",
            "QITS_NODE_GITCONFIG=" + ROUTING,
            "--entrypoint",
            "/bin/sh",
            RUNNER_IMAGE,
            "-c",
            NodeMirrorPlane.WRITE_SCRIPT,
            "qits-node-gitconfig"),
        FakeDocker.withoutConfig(write));
    assertTrue(NodeMirrorPlane.WRITE_SCRIPT.contains("chmod 0644"));
    assertEquals(Map.of("qits.system.runner", TARGET), docker.volumes().get(NODE_GIT));
  }

  /**
   * qits-3986: the mirror image makes its data directory 0750 for its own uid, and a new state
   * volume copies that, so the preparer could not read {@code /qits-node-git}. Before the git
   * routing is written, the runner makes the volume's root 0755 — once per mirror container and
   * process, and again after the mirror is created anew (a reset makes a new volume).
   */
  @Test
  void theGitStateVolumeIsMadeReadableBeforeTheGitRoutingOncePerMirrorContainer()
      throws Exception {
    String stamp = plane.desired(ON, GATEWAY).stamp();
    mirrorIs(stamp, "running", "healthy");

    plane.converge(ON);

    assertEquals(
        List.of(
            List.of(
                "run",
                "--rm",
                "--name",
                WRITER,
                "--network",
                "none",
                "-v",
                STATE + ":/state",
                "--entrypoint",
                "/bin/sh",
                RUNNER_IMAGE,
                "-c",
                "chmod 0755 /state\n",
                "qits-node-git-open")),
        opens().stream().map(FakeDocker::withoutConfig).toList());
    List<List<String>> runs = docker.calls("run");
    assertTrue(
        runs.indexOf(opens().getFirst()) < runs.indexOf(writes().getFirst()),
        "opened before the routing names the mirror: " + runs);

    plane.converge(ON);
    assertEquals(1, opens().size(), "once per mirror container");

    mirrorAbsent();
    plane.converge(ON);
    mirrorIs(stamp, "running", "healthy");
    plane.converge(ON);
    assertEquals(2, opens().size(), "again for a new mirror container");
  }

  @Test
  void aStateVolumeThatCannotBeOpenedStillRoutesAndIsTriedAgain() throws Exception {
    mirrorIs(plane.desired(ON, GATEWAY).stamp(), "running", "healthy");
    docker.answerFor("run", NodeMirrorPlane.OPENER_ARG0, 125, "", "docker: no space left on device");

    plane.converge(ON);
    assertEquals(ROUTING, plane.written(), "the routing goes on regardless");

    docker.answerFor("run", NodeMirrorPlane.OPENER_ARG0, 0, "", "");
    plane.converge(ON);
    assertEquals(2, opens().size(), "tried again at the next look");
    plane.converge(ON);
    assertEquals(2, opens().size());
  }

  /**
   * qits-3986: a release command waits while a part the mirror runs is not routed yet — the gap
   * after a runner start in which steps 77135 and 77113 got the platform's URLs — and never while
   * the mirror is off or refused, when the platform is the only source.
   */
  @Test
  void aReleaseCommandWaitsExactlyWhileAPartTheMirrorRunsIsNotRouted() throws Exception {
    assertEquals(Optional.empty(), plane.releaseWaits(null), "no Ack yet: nothing to wait for");
    assertEquals(Optional.empty(), plane.releaseWaits(NodeMirror.OFF), "off: the platform's");
    String gitWaits = plane.releaseWaits(ON).orElseThrow();
    assertTrue(gitWaits.contains("node mirror") && gitWaits.contains("git"), gitWaits);
    String both = plane.releaseWaits(BOTH).orElseThrow();
    assertTrue(both.contains("artifacts, git"), both);

    String stamp = plane.desired(BOTH, GATEWAY).stamp();
    mirrorIs(stamp, "running", "healthy");
    docker.answerFor("run", READY_ARTIFACTS, 1, "", "wget: server returned error: HTTP/1.1 503");
    plane.converge(BOTH);
    String artifacts = plane.releaseWaits(BOTH).orElseThrow();
    assertTrue(artifacts.contains("artifacts") && !artifacts.contains("git"), artifacts);

    docker.answerFor("run", READY_ARTIFACTS, 0, "", "");
    plane.converge(BOTH);
    assertEquals(Optional.empty(), plane.releaseWaits(BOTH), "every part routed");

    mirrorIs(stamp, "running", "unhealthy");
    plane.converge(BOTH);
    assertTrue(plane.releaseWaits(BOTH).isPresent(), "unhealthy: it waits again");
  }

  /**
   * qits-4030: a release container that would see the git mirror's objects is made only while git
   * is routed — never in the gap after a runner start or during a replacement — and never waits
   * while git is off or refused.
   */
  @Test
  void aReleaseContainerWaitsExactlyWhileTheMirrorsGitIsNotRouted() throws Exception {
    assertEquals(Optional.empty(), plane.gitWaits(null), "no Ack yet");
    assertEquals(Optional.empty(), plane.gitWaits(NodeMirror.OFF), "off");
    assertTrue(plane.gitWaits(ON).isPresent(), "a new process has routed nothing yet");

    String stamp = plane.desired(ON, GATEWAY).stamp();
    mirrorIs(stamp, "running", "starting");
    plane.converge(ON);
    assertTrue(plane.gitWaits(ON).isPresent(), "starting");

    mirrorIs(stamp, "running", "healthy");
    plane.converge(ON);
    assertEquals(Optional.empty(), plane.gitWaits(ON), "routed");

    mirrorIs(stamp, "running", "unhealthy");
    plane.converge(ON);
    assertTrue(plane.gitWaits(ON).isPresent(), "unhealthy: it waits again");
  }

  @Test
  void anUnhealthyStartingOrStoppedMirrorLeavesTheRoutingEmpty() throws Exception {
    String stamp = plane.desired(ON, GATEWAY).stamp();
    for (String[] state :
        List.of(
            new String[] {"running", "starting"},
            new String[] {"running", "unhealthy"},
            new String[] {"running", ""},
            new String[] {"restarting", "healthy"})) {
      mirrorIs(stamp, state[0], state[1]);
      plane.converge(ON);
      assertEquals("", plane.written(), String.join("/", state));
    }
    assertEquals(1, writes().size(), "written once, then only when it would change");
  }

  @Test
  void aMirrorThatTurnsUnhealthySendsTheLeasesBackToGithostAtTheNextLook() throws Exception {
    String stamp = plane.desired(ON, GATEWAY).stamp();
    mirrorIs(stamp, "running", "healthy");
    plane.converge(ON);
    assertEquals(ROUTING, lastWritten());

    plane.converge(ON);
    assertEquals(1, writes().size(), "unchanged: not written again");

    assertEquals(1, probes().size(), "reached once for this stamp and gateway");

    mirrorIs(stamp, "running", "unhealthy");
    plane.converge(ON);
    assertEquals("", lastWritten());
    assertEquals(2, writes().size());

    mirrorIs(stamp, "running", "healthy");
    plane.converge(ON);
    assertEquals(ROUTING, lastWritten());
    assertEquals(3, writes().size());
    assertEquals(2, probes().size(), "probed again after it was unhealthy");
  }

  // --- the reachability probe (contract amendment 1) ----------------------------------------------

  @Test
  void theProbeIsAWgetOfReadyFromTheLeaseNetworkInTheRunnersOwnImage() throws Exception {
    mirrorIs(plane.desired(ON, GATEWAY).stamp(), "running", "healthy");

    plane.converge(ON);

    assertEquals(
        List.of(
            "run",
            "--rm",
            "--name",
            PROBER,
            "--network",
            LEASE_NET,
            "--entrypoint",
            "wget",
            RUNNER_IMAGE,
            "-q",
            "-O",
            "/dev/null",
            "-T",
            "5",
            READY),
        FakeDocker.withoutConfig(probes().getFirst()));
  }

  /** The mirror's container was healthy and reached before: a probe docker never ran says nothing. */
  @Test
  void aProbeThatTimesOutIsUnknownAndNotDown() throws Exception {
    runnerDocker = new RunnerDocker(IDENTITY, docker.binary(), Duration.ofSeconds(1));
    plane = plane();
    String stamp = plane.desired(ON, GATEWAY).stamp();
    mirrorIs(stamp, "running", "healthy");
    docker.hang("run+" + READY.replaceAll("[^A-Za-z0-9._-]", "_"), 3);
    plane.converge(ON);
    assertEquals("", plane.written(), "never reached: not routed yet");
    assertFalse(
        "unreachable".equals(TargetHealthChecks.nodeMirror(plane, ON).data().get("routing")),
        "and not reported as unreachable either");

    docker.hang("run+" + READY.replaceAll("[^A-Za-z0-9._-]", "_"), 0);
    plane.converge(ON);
    assertEquals(ROUTING, plane.written());
    mirrorIs(stamp, "running", "unhealthy");
    plane.converge(ON);
    assertEquals("", plane.written());

    docker.hang("run+" + READY.replaceAll("[^A-Za-z0-9._-]", "_"), 3);
    mirrorIs(stamp, "running", "healthy");
    plane.converge(ON);
    assertEquals(ROUTING, plane.written(), "healthy, and reached before at this very address");
    assertNotNull(plane.leaseGit());
  }

  @Test
  void anInspectOfTheMirrorThatTimesOutKeepsItsRouting() throws Exception {
    runnerDocker = new RunnerDocker(IDENTITY, docker.binary(), Duration.ofSeconds(1));
    plane = plane();
    mirrorIs(plane.desired(ON, GATEWAY).stamp(), "running", "healthy");
    plane.converge(ON);
    assertEquals(ROUTING, plane.written());
    docker.hang("inspect+" + MIRROR, 3);
    plane.converge(ON);
    assertEquals(ROUTING, plane.written());
    assertNotNull(plane.leaseGit());
    assertEquals(1, writes().size());
  }

  /** The container of a write that timed out holds its name; the next write takes another. */
  @Test
  void aWriteThatTimedOutBlocksNoLaterOneByItsNameAndIsRemoved() throws Exception {
    runnerDocker = new RunnerDocker(IDENTITY, docker.binary(), Duration.ofSeconds(1));
    plane = plane();
    mirrorIs(plane.desired(ON, GATEWAY).stamp(), "running", "healthy");
    docker.hang("run+" + NodeMirrorPlane.WRITER_ARG0, 3);
    plane.converge(ON);
    assertNull(plane.written());
    assertEquals(1, docker.calls("rm").stream().filter(c -> c.contains(WRITER)).count(),
        "removed after the routing");

    docker.hang("run+" + NodeMirrorPlane.WRITER_ARG0, 0);
    plane.converge(ON);
    assertEquals(ROUTING, plane.written());
    String name = writes().getLast().get(writes().getLast().indexOf("--name") + 1);
    assertTrue(name.startsWith(WRITER + "-"), name);
    assertTrue(writes().getLast().contains("qits.system.runner=" + TARGET),
        "found by its label, should it be left: " + writes().getLast());
    assertFalse(writes().getFirst().contains("qits.system.runner=" + TARGET));
  }

  /** The last real answer was a refusal: a silence after it proves nothing. */
  @Test
  void aProbeThatTimesOutAfterARefusalIsNotReached() throws Exception {
    runnerDocker = new RunnerDocker(IDENTITY, docker.binary(), Duration.ofSeconds(1));
    plane = plane();
    String stamp = plane.desired(ON, GATEWAY).stamp();
    mirrorIs(stamp, "running", "healthy");
    plane.converge(ON);
    assertEquals(ROUTING, plane.written());
    mirrorIs(stamp, "running", "unhealthy");
    plane.converge(ON);
    mirrorIs(stamp, "running", "healthy");
    docker.answerFor("run", READY, 1, "", "wget: can't connect to remote host: Connection refused");
    plane.converge(ON);
    assertEquals("", plane.written(), "the probe ran and was refused");
    docker.hang("run+" + READY.replaceAll("[^A-Za-z0-9._-]", "_"), 3);
    plane.converge(ON);
    assertEquals("", plane.written());
    assertNull(plane.leaseGit());
  }

  /** The file is right already; only its second write, after a left writer, does not come through. */
  @Test
  void aSecondWriteOfTheSameRoutingThatTimesOutWithdrawsNothing() throws Exception {
    runnerDocker = new RunnerDocker(IDENTITY, docker.binary(), Duration.ofSeconds(1));
    plane = plane();
    mirrorIs(plane.desired(ON, GATEWAY).stamp(), "running", "healthy");
    docker.answerFor("rm", WRITER, 1, "", "removal of container is already in progress");
    docker.hang("run+" + NodeMirrorPlane.WRITER_ARG0, 3);
    plane.converge(ON);
    docker.hang("run+" + NodeMirrorPlane.WRITER_ARG0, 0);
    plane.converge(ON);
    assertNotNull(plane.leaseGit());
    docker.answerFor("rm", WRITER, 0, "", "");
    plane.converge(ON);
    docker.hang("run+" + NodeMirrorPlane.WRITER_ARG0, 3);
    int before = writes().size();
    plane.converge(ON);
    assertEquals(before + 1, writes().size(), "it is written again");
    assertEquals(ROUTING, plane.written());
    assertNotNull(plane.leaseGit(), "the file holds the routing, the mirror serves");
    docker.hang("run+" + NodeMirrorPlane.WRITER_ARG0, 0);
    plane.converge(ON);
    assertEquals(before + 2, writes().size(), "until it comes through");
  }

  /** A name left by an earlier process: the write goes on under another at once. */
  @Test
  void aNameInUseIsNotWaitedFor() throws Exception {
    mirrorIs(plane.desired(ON, GATEWAY).stamp(), "running", "healthy");
    docker.answerFor("run", READY, 125, "", "Conflict. The container name is already in use");
    plane.converge(ON);
    assertEquals(2, probes().size());
    assertFalse(probes().get(1).contains(PROBER), probes()::toString);
  }

  /**
   * qits-3004 rollout compatibility: a git-only mirror's probe stays {@code /ready} — the question
   * before qits-3004 ever added {@code /ready/git} — so a mirror image that predates it, which
   * would 403 on {@code /ready/git}, still routes git once the runner rolls out ahead of the
   * image's own pin. Turning artifacts on moves the probe to {@code /ready/git}, which a mirror new
   * enough to serve artifacts also understands.
   */
  @Test
  void aGitOnlyMirrorProbesPlainReadyNeverReadyGit() throws Exception {
    mirrorIs(plane.desired(ON, GATEWAY).stamp(), "running", "healthy");
    plane.converge(ON);
    assertEquals(1, probesOf(READY), "artifacts off: the plain, pre-qits-3004 question");
    assertEquals(0, probesOf(READY_GIT));
    assertEquals(ROUTING, plane.written());

    // artifacts turned on too (BOTH): a new stamp replaces the mirror and the git probe moves to
    // its own question, since artifacts implies an image new enough to understand it.
    mirrorIs(plane.desired(BOTH, GATEWAY).stamp(), "running", "healthy");
    docker.answerFor("run", READY_ARTIFACTS, 0, "", "");
    plane.converge(BOTH);
    assertEquals(1, probesOf(READY_GIT), "artifacts on: the git part's own question");
    assertEquals(ROUTING, plane.written());
  }

  @Test
  void aHealthyMirrorTheLeaseNetworkCannotReachRoutesNothingAndIsReportedUnreachable()
      throws Exception {
    String stamp = plane.desired(ON, GATEWAY).stamp();
    mirrorIs(stamp, "running", "healthy");
    docker.answerFor("run", READY, 1, "", "wget: download timed out");

    plane.converge(ON);
    assertEquals("", plane.written());
    assertEquals("unreachable", TargetHealthChecks.nodeMirror(plane, ON).data().get("routing"));

    plane.converge(ON);
    assertEquals(2, probes().size(), "a failed probe is asked again at the next look");

    docker.answerFor("run", READY, 0, "", "");
    plane.converge(ON);
    assertEquals(ROUTING, plane.written());
    assertEquals("mirror", TargetHealthChecks.nodeMirror(plane, ON).data().get("routing"));
  }

  @Test
  void aReplacedMirrorIsProbedAgainBeforeItIsRouted() throws Exception {
    String stamp = plane.desired(ON, GATEWAY).stamp();
    mirrorIs(stamp, "running", "healthy");
    plane.converge(ON);
    assertEquals(1, probes().size());

    // the gateway moved: a new stamp, the mirror replaced, routing withdrawn until reached again
    docker.answerFor("network-inspect", LEASE_NET, 0, "172.31.0.1 \n", "");
    plane.converge(ON);
    assertEquals(1, docker.calls("create").size(), docker.calls()::toString);
    assertEquals("", plane.written(), "the old stamp is not the configured one");

    mirrorIs(plane.desired(ON, "172.31.0.1").stamp(), "running", "healthy");
    docker.answerFor("run", "http://172.31.0.1:47380/ready", 0, "", "");
    plane.converge(ON);
    assertEquals(1, probesOf("http://172.31.0.1:47380/ready"), "the new gateway, probed");
    assertTrue(plane.written().contains("http://172.31.0.1:47380/git/"), plane.written());
  }

  @Test
  void aRestartedRunnerWritesTheRoutingOnceEvenWhenItIsUnchanged() throws Exception {
    mirrorAbsent();
    plane.converge(NodeMirror.OFF);
    plane.converge(NodeMirror.OFF);
    assertEquals(1, writes().size());

    plane().converge(NodeMirror.OFF);
    assertEquals(2, writes().size(), "a new process does not know what is in the file");
  }

  @Test
  void aWriteThatFailsIsTriedAgainAtTheNextLook() throws Exception {
    mirrorAbsent();
    docker.answerFor("run", NodeMirrorPlane.WRITER_ARG0, 1, "", "Error: boom");
    plane.converge(NodeMirror.OFF);
    assertNull(plane.written());

    docker.answerFor("run", NodeMirrorPlane.WRITER_ARG0, 0, "", "");
    plane.converge(NodeMirror.OFF);
    assertEquals("", plane.written());
  }

  @Test
  void aGithostUrlThatCouldBreakOutOfTheConfigIsRefusedAndRoutesNothing() throws Exception {
    NodeMirror hostile =
        NodeMirror.on(
            IMAGE,
            ON.clientId(),
            SECRET,
            ON.tokenUrl(),
            "https://githost.qits.example.eu/git\"]\n[core]\n\tsshCommand = evil",
            ON.eventsUrl(),
            ON.projectsUrl());
    mirrorIs(plane.desired(ON, GATEWAY).stamp(), "running", "healthy");

    plane.converge(hostile);

    assertTrue(docker.calls("create").isEmpty());
    assertEquals("", plane.written());
    assertTrue(NodeMirrorPlane.refusal(ON).isEmpty());
    assertTrue(NodeMirrorPlane.refusal(hostile).isPresent());
    assertEquals(
        ROUTING, NodeMirrorPlane.routing(GATEWAY, GITHOST + "/"), "a trailing slash is not doubled");
  }

  // --- names and reporting ------------------------------------------------------------------------

  @Test
  void itsNamesAreDerivedAndItsTeardownRemovesContainersBeforeVolumes() {
    assertEquals(MIRROR, plane.container());
    assertEquals(STATE, plane.stateVolume());
    assertEquals(NODE_GIT, plane.nodeGitVolume());
    assertEquals(
        List.of(
            new TeardownItem(TeardownItem.Type.CONTAINER, MIRROR),
            new TeardownItem(TeardownItem.Type.CONTAINER, WRITER),
            new TeardownItem(TeardownItem.Type.CONTAINER, PROBER)),
        plane.teardownContainers());
    assertEquals(
        List.of(
            new TeardownItem(TeardownItem.Type.VOLUME, STATE),
            new TeardownItem(TeardownItem.Type.VOLUME, ARTIFACTS_VOLUME),
            new TeardownItem(TeardownItem.Type.VOLUME, IMAGES_VOL),
            new TeardownItem(TeardownItem.Type.VOLUME, NODE_GIT)),
        plane.teardownVolumes());
  }

  @Test
  void theHealthCheckReportsTheMirrorsStateAndIsAlwaysOk() throws Exception {
    mirrorAbsent();
    var absent = TargetHealthChecks.nodeMirror(plane, null);
    assertTrue(absent.ok());
    assertEquals("absent", absent.data().get("state"));
    assertEquals(false, absent.data().get("option"));

    mirrorIs(plane.desired(ON, GATEWAY).stamp(), "running", "unhealthy");
    var unhealthy = TargetHealthChecks.nodeMirror(plane, ON);
    assertTrue(unhealthy.ok(), "a mirror that is down never quarantines the target");
    assertEquals("unhealthy", unhealthy.data().get("state"));
    assertEquals("unwritten", unhealthy.data().get("routing"));

    mirrorIs(plane.desired(ON, GATEWAY).stamp(), "running", "healthy");
    plane.converge(ON);
    var healthy = TargetHealthChecks.nodeMirror(plane, ON);
    assertEquals("healthy", healthy.data().get("state"));
    assertEquals("mirror", healthy.data().get("routing"));
    assertFalse(String.valueOf(healthy.data()).contains(SECRET));
  }

  // --- the artifacts part (qits-3004) ------------------------------------------------------------

  private static final String REGISTRY_URL = "https://registry.qits.example.eu";
  private static final String MIRROR_URL = "https://mirror.qits.example.eu";

  private static final NodeMirror BOTH =
      new NodeMirror(
          true,
          true,
          false,
          IMAGE,
          ON.clientId(),
          SECRET,
          ON.tokenUrl(),
          GITHOST,
          ON.eventsUrl(),
          ON.projectsUrl(),
          REGISTRY_URL,
          MIRROR_URL,
          null);

  private static final NodeMirror ARTIFACTS_ONLY =
      new NodeMirror(
          false,
          true,
          false,
          IMAGE,
          ON.clientId(),
          SECRET,
          ON.tokenUrl(),
          null,
          null,
          null,
          REGISTRY_URL,
          MIRROR_URL,
          null);

  private static final String READY_ARTIFACTS = "http://172.30.0.1:47380/ready/artifacts";

  private static final String ARTIFACTS_ENV =
      "QITS_NODE_MAVEN_REPOSITORY_URL=http://172.30.0.1:47380/artifacts/registry/artifacts/maven/maven\n"
          + "QITS_NODE_MAVEN_CENTRAL_URL=http://172.30.0.1:47380/artifacts/registry/artifacts/maven/central\n"
          + "QITS_NODE_MAVEN_GOOGLE_URL=http://172.30.0.1:47380/artifacts/registry/artifacts/maven/google\n"
          + "QITS_NODE_NPM_REGISTRY_URL=http://172.30.0.1:47380/artifacts/registry/artifacts/npm/npm/\n"
          + "QITS_NODE_NPM_PROXY_URL=http://172.30.0.1:47380/artifacts/registry/artifacts/npm/npmjs/\n"
          + "QITS_NODE_GOPROXY=http://172.30.0.1:47380/artifacts/registry/artifacts/go/go,"
          + "http://172.30.0.1:47380/artifacts/registry/artifacts/go/golang,off\n";

  @Test
  void theArtifactsFileNamesTheFiveNodeUrlsAtTheLeaseGatewayGoproxyLast() {
    assertEquals(ARTIFACTS_ENV, NodeMirrorPlane.artifactsEnv(GATEWAY));
    assertTrue(NodeMirrorPlane.ARTIFACTS_VARIABLES.contains("GOPROXY"), "qits-3308");
    assertEquals(
        "http://172.30.0.1:47380/artifacts/registry/artifacts/maven/google",
        NodeMirrorPlane.nodeArtifacts(GATEWAY).get("QITS_MAVEN_GOOGLE_URL"),
        "qits-4168: the Google Maven mirror beside Central");
    assertEquals(
        "http://172.30.0.1:47380/artifacts/registry/artifacts/go/go,"
            + "http://172.30.0.1:47380/artifacts/registry/artifacts/go/golang,off",
        NodeMirrorPlane.nodeArtifacts(GATEWAY).get("GOPROXY"),
        "hosted first, then the proxy cache, then off");
    assertEquals(
        NodeMirrorPlane.NODE_GOPROXY,
        NodeMirrorPlane.nodeName("GOPROXY"),
        "the RELEASE lease's variable is the one artifacts.env spells GOPROXY with");
    assertTrue(NodeMirrorPlane.ARTIFACTS_WRITE_SCRIPT.contains("chmod 0644 /node-git/artifacts.env.tmp"));
    assertTrue(
        NodeMirrorPlane.ARTIFACTS_WRITE_SCRIPT.contains(
            "mv -f /node-git/artifacts.env.tmp /node-git/artifacts.env"));
    assertTrue(NodeMirrorPlane.ARTIFACTS_WRITE_SCRIPT.contains("$QITS_NODE_ARTIFACTS_ENV"));
  }

  @Test
  void bothOnCreatesOneMirrorWithBothVolumesBothFlagsAndBothUrls() throws Exception {
    mirrorAbsent();

    plane.converge(BOTH);

    List<String> create = FakeDocker.withoutConfig(docker.calls("create").getFirst());
    assertTrue(create.contains(STATE + ":/var/lib/qits-mirror-node"), create::toString);
    assertTrue(
        create.contains(ARTIFACTS_VOLUME + ":/var/lib/qits-mirror-node-artifacts"),
        create::toString);
    for (String env :
        List.of(
            "QITS_MIRROR_NODE_GIT=true",
            "QITS_MIRROR_NODE_ARTIFACTS=true",
            "QITS_MIRROR_NODE_REGISTRY_URL=" + REGISTRY_URL,
            "QITS_MIRROR_NODE_MIRROR_URL=" + MIRROR_URL,
            "QITS_MIRROR_NODE_ARTIFACTS_DIR=/var/lib/qits-mirror-node-artifacts",
            "QITS_MIRROR_NODE_GITHOST_URL=" + GITHOST)) {
      assertTrue(create.contains(env), env + " in " + create);
    }
    assertEquals(Map.of("qits.system.runner.mirror", "state"), docker.volumes().get(STATE));
    assertEquals(
        Map.of("qits.system.runner.mirror", "artifacts"), docker.volumes().get(ARTIFACTS_VOLUME));
  }

  @Test
  void aGitOnlyMirrorCarriesNoArtifactsKeyAndNoArtifactsVolume() throws Exception {
    mirrorAbsent();

    plane.converge(ON);

    List<String> create = FakeDocker.withoutConfig(docker.calls("create").getFirst());
    assertFalse(String.join(" ", create).contains("ARTIFACTS"), create::toString);
    assertFalse(String.join(" ", create).contains("QITS_MIRROR_NODE_GIT="), create::toString);
    assertFalse(docker.volumes().containsKey(ARTIFACTS_VOLUME));
  }

  @Test
  void anArtifactsOnlyMirrorMountsNoGitStateAndNeverRoutesGit() throws Exception {
    mirrorAbsent();
    plane.converge(ARTIFACTS_ONLY);
    List<String> create = FakeDocker.withoutConfig(docker.calls("create").getFirst());
    assertTrue(create.contains("QITS_MIRROR_NODE_GIT=false"), create::toString);
    assertFalse(create.contains(STATE + ":/var/lib/qits-mirror-node"), create::toString);
    assertFalse(String.join(" ", create).contains("GITHOST_URL"), create::toString);
    assertFalse(docker.volumes().containsKey(STATE), "git off: no git state is made");

    mirrorIs(plane.desired(ARTIFACTS_ONLY, GATEWAY).stamp(), "running", "healthy");
    docker.answerFor("run", READY_ARTIFACTS, 0, "", "");
    plane.converge(ARTIFACTS_ONLY);

    assertEquals("", plane.written(), "git is off: githost");
    assertEquals(0, probesOf(READY), "the git part is never asked");
    assertEquals(ARTIFACTS_ENV, plane.writtenArtifacts());
    assertEquals(ARTIFACTS_ENV, lastWrittenArtifacts());
    assertTrue(NodeMirrorPlane.refusal(ARTIFACTS_ONLY).isEmpty(), "no git address needed");
  }

  @Test
  void bothOnAndHealthyRoutesGitArtifactsAndNewReleaseLeases() throws Exception {
    mirrorIs(plane.desired(BOTH, GATEWAY).stamp(), "running", "healthy");
    docker.answerFor("run", READY_ARTIFACTS, 0, "", "");

    plane.converge(BOTH);

    assertEquals(ROUTING, plane.written());
    assertEquals(ARTIFACTS_ENV, plane.writtenArtifacts());
    List<String> write = FakeDocker.withoutConfig(artifactsWrites().getLast());
    assertEquals(
        List.of(
            "run",
            "--rm",
            "--name",
            WRITER,
            "--network",
            "none",
            "-v",
            NODE_GIT + ":/node-git",
            "-e",
            "QITS_NODE_ARTIFACTS_ENV=" + ARTIFACTS_ENV,
            "--entrypoint",
            "/bin/sh",
            RUNNER_IMAGE,
            "-c",
            NodeMirrorPlane.ARTIFACTS_WRITE_SCRIPT,
            "qits-node-artifacts-env"),
        write);
    assertEquals(NodeMirrorPlane.nodeArtifacts(GATEWAY), plane.leaseArtifacts());
    // the artifacts part asked from the lease network alone (qits-4010: no CI lease on bridge)
    List<String> networks =
        probes().stream()
            .filter(c -> c.contains(READY_ARTIFACTS))
            .map(c -> c.get(c.indexOf("--network") + 1))
            .toList();
    assertEquals(List.of(LEASE_NET), networks);
    assertEquals(1, probesOf(READY_GIT), "git asked for its own part: artifacts is also on");

    Map<?, ?> artifacts =
        (Map<?, ?>) TargetHealthChecks.nodeMirror(plane, BOTH).data().get("artifacts");
    assertEquals(Map.of("on", true, "ready", true, "routed", true), artifacts);

    plane.converge(BOTH);
    assertEquals(1, artifactsWrites().size(), "unchanged: not written again");
    assertEquals(1, probesOf(READY_ARTIFACTS), "reached once per stamp and gateway");
  }

  @Test
  void anArtifactsPartNotReadyLeavesTheArtifactsFileEmptyAndReleaseOnThePlatform() throws Exception {
    mirrorIs(plane.desired(BOTH, GATEWAY).stamp(), "running", "healthy");
    docker.answerFor("run", READY_ARTIFACTS, 1, "", "wget: server returned error: HTTP/1.1 503");

    plane.converge(BOTH);

    assertEquals(ROUTING, plane.written(), "the git part is ready on its own");
    assertEquals("", plane.writtenArtifacts());
    assertEquals(Map.of(), plane.leaseArtifacts());
    assertEquals(1, probesOf(READY_ARTIFACTS));
    Map<?, ?> artifacts =
        (Map<?, ?>) TargetHealthChecks.nodeMirror(plane, BOTH).data().get("artifacts");
    assertEquals(Map.of("on", true, "ready", false, "routed", false), artifacts);
  }

  @Test
  void anUnhealthyOrStaleMirrorRoutesNoArtifactsAndWithdrawsThemFromNewReleaseLeases()
      throws Exception {
    String stamp = plane.desired(BOTH, GATEWAY).stamp();
    mirrorIs(stamp, "running", "healthy");
    docker.answerFor("run", READY_ARTIFACTS, 0, "", "");
    plane.converge(BOTH);
    assertEquals(NodeMirrorPlane.nodeArtifacts(GATEWAY), plane.leaseArtifacts());

    mirrorIs(stamp, "running", "unhealthy");
    plane.converge(BOTH);
    assertEquals("", plane.writtenArtifacts());
    assertEquals(Map.of(), plane.leaseArtifacts(), "a RELEASE lease created now reads the platform");

    mirrorIs(stamp, "running", "healthy");
    plane.converge(BOTH);
    assertEquals(ARTIFACTS_ENV, plane.writtenArtifacts());
    assertEquals(2, probesOf(READY_ARTIFACTS), "asked again after unhealthy");

    mirrorIs("0123456789abcdef", "running", "healthy");
    plane.converge(BOTH);
    assertEquals("", plane.writtenArtifacts(), "another stamp is not the configured one");
    assertEquals(Map.of(), plane.leaseArtifacts());
  }

  @Test
  void withoutABuildNetworkAReleaseLeaseIsStillRouted() throws Exception {
    NodeMirrorPlane noBuild =
        new NodeMirrorPlane(
            IDENTITY,
            TARGET,
            runnerDocker,
            new LeaseNetwork(IDENTITY, TARGET, runnerDocker),
            () -> Optional.of(RUNNER_IMAGE),
            image -> Optional.empty(),
            dir.resolve("runner-state"));
    mirrorIs(noBuild.desired(BOTH, GATEWAY).stamp(), "running", "healthy");
    docker.answerFor("run", READY_ARTIFACTS, 0, "", "");

    noBuild.converge(BOTH);

    assertEquals(ARTIFACTS_ENV, noBuild.writtenArtifacts());
    assertEquals(
        NodeMirrorPlane.nodeArtifacts(GATEWAY),
        noBuild.leaseArtifacts(),
        "qits-3377: a RELEASE lease is on the lease network, not the build network");
  }

  /**
   * qits-3377: a RELEASE lease gets the node's artifacts values exactly while the artifacts
   * routing is written — reached from the lease network it runs on — and loses them for new leases
   * as soon as the mirror is unhealthy, not ready, or the option goes off. {@link
   * NodeMirrorPlane#artifactsFor} hands each type its own.
   */
  @Test
  void aReleaseLeaseGetsTheNodesValuesExactlyWhileTheArtifactsRoutingIsWritten() throws Exception {
    assertEquals(Map.of(), plane.leaseArtifacts(), "nothing before the first look");
    String stamp = plane.desired(BOTH, GATEWAY).stamp();
    mirrorIs(stamp, "running", "healthy");
    docker.answerFor("run", READY_ARTIFACTS, 0, "", "");

    plane.converge(BOTH);
    Map<String, String> node = NodeMirrorPlane.nodeArtifacts(GATEWAY);
    assertEquals(node, plane.leaseArtifacts());
    Map<String, String> withGit = new java.util.LinkedHashMap<>(node);
    withGit.put(NodeMirrorPlane.NODE_GIT_URL, "http://172.30.0.1:47380/git/");
    assertEquals(
        withGit,
        plane.artifactsFor(SlotPolicy.NodeArtifacts.LEASE_NETWORK),
        "qits-3377: git is on too, so RELEASE also gets the git base");
    assertEquals(Map.of(), plane.artifactsFor(SlotPolicy.NodeArtifacts.SPEC), "reads the file");

    mirrorIs(stamp, "running", "unhealthy");
    plane.converge(BOTH);
    assertEquals(Map.of(), plane.leaseArtifacts(), "a RELEASE lease created now reads the platform");
    assertEquals(Map.of(), plane.artifactsFor(SlotPolicy.NodeArtifacts.LEASE_NETWORK));

    mirrorIs(stamp, "running", "healthy");
    plane.converge(BOTH);
    assertEquals(node, plane.leaseArtifacts(), "back once healthy and reached again");

    docker.volume(ARTIFACTS_VOLUME, Map.of("qits.system.runner.mirror", "artifacts"));
    plane.converge(ON);
    assertEquals(Map.of(), plane.leaseArtifacts(), "artifacts off: the platform's");
  }

  /**
   * qits-3377: a RELEASE lease gets {@value NodeMirrorPlane#NODE_GIT_URL} exactly while the git
   * routing is written — the git part healthy and reached from the lease network — and has none
   * while the mirror is unhealthy, its git part not reached, or git off. No credential goes with
   * it: the value is the mirror's plain address.
   */
  @Test
  void aReleaseLeaseGetsTheGitBaseExactlyWhileTheGitRoutingIsWritten() throws Exception {
    String git = "http://172.30.0.1:47380/git/";
    assertNull(plane.leaseGit(), "nothing before the first look");
    String stamp = plane.desired(ON, GATEWAY).stamp();
    mirrorIs(stamp, "running", "healthy");

    plane.converge(ON);
    assertEquals(ROUTING, plane.written());
    assertEquals(git, plane.leaseGit());
    assertEquals(git, NodeMirrorPlane.nodeGitUrl(GATEWAY));
    assertEquals(
        Map.of(NodeMirrorPlane.NODE_GIT_URL, git),
        plane.artifactsFor(SlotPolicy.NodeArtifacts.LEASE_NETWORK),
        "git on, artifacts off: the git base alone");
    assertEquals(Map.of(), plane.artifactsFor(SlotPolicy.NodeArtifacts.SPEC));
    for (String value : plane.artifactsFor(SlotPolicy.NodeArtifacts.LEASE_NETWORK).values()) {
      assertFalse(value.contains(SECRET), "no secret in a lease's value");
    }

    mirrorIs(stamp, "running", "unhealthy");
    plane.converge(ON);
    assertEquals("", plane.written());
    assertNull(plane.leaseGit(), "unhealthy: a RELEASE lease created now fetches from githost");
    assertEquals(Map.of(), plane.artifactsFor(SlotPolicy.NodeArtifacts.LEASE_NETWORK));

    mirrorIs(stamp, "running", "healthy");
    docker.answerFor("run", READY, 1, "", "wget: download timed out");
    plane.converge(ON);
    assertNull(plane.leaseGit(), "healthy but not reached from the lease network");

    docker.answerFor("run", READY, 0, "", "");
    plane.converge(ON);
    assertEquals(git, plane.leaseGit(), "back once reached again");

    plane.converge(NodeMirror.OFF);
    assertNull(plane.leaseGit(), "git off: githost alone");
    assertEquals(Map.of(), plane.artifactsFor(SlotPolicy.NodeArtifacts.LEASE_NETWORK));
  }

  @Test
  void anArtifactsOnlyMirrorGivesAReleaseLeaseNoGitBase() throws Exception {
    mirrorIs(plane.desired(ARTIFACTS_ONLY, GATEWAY).stamp(), "running", "healthy");
    docker.answerFor("run", READY_ARTIFACTS, 0, "", "");

    plane.converge(ARTIFACTS_ONLY);

    assertNull(plane.leaseGit());
    assertEquals(
        NodeMirrorPlane.nodeArtifacts(GATEWAY),
        plane.artifactsFor(SlotPolicy.NodeArtifacts.LEASE_NETWORK));
  }

  @Test
  void anArtifactsPartNotReadyFromTheLeaseNetworkRoutesNoReleaseLease() throws Exception {
    mirrorIs(plane.desired(BOTH, GATEWAY).stamp(), "running", "healthy");
    docker.answerFor("run", READY_ARTIFACTS, 1, "", "wget: server returned error: HTTP/1.1 503");

    plane.converge(BOTH);

    assertEquals("", plane.writtenArtifacts());
    assertEquals(Map.of(), plane.leaseArtifacts());
  }

  @Test
  void aResetWithdrawsTheNodesValuesFromNewReleaseLeases() throws Exception {
    mirrorIs(plane.desired(BOTH, GATEWAY).stamp(), "running", "healthy");
    docker.answerFor("run", READY_ARTIFACTS, 0, "", "");
    docker.volume(ARTIFACTS_VOLUME, Map.of("qits.system.runner.mirror", "artifacts"));
    plane.converge(BOTH);
    assertEquals(NodeMirrorPlane.nodeArtifacts(GATEWAY), plane.leaseArtifacts());
    // what the reconcile after the reset finds: gone, so it is created afresh
    mirrorIs("0123456789abcdef", "running", "healthy");

    plane.converge(BOTH, new NodeMirrorResets(0, 1));

    assertEquals("", plane.writtenArtifacts(), "the platform until the fresh mirror is ready");
    assertEquals(Map.of(), plane.leaseArtifacts());
  }

  @Test
  void turningArtifactsOffKeepsItsVolumeEmptiesItsFileAndReplacesTheMirror() throws Exception {
    mirrorIs(plane.desired(BOTH, GATEWAY).stamp(), "running", "healthy");
    docker.answerFor("run", READY_ARTIFACTS, 0, "", "");
    docker.volume(ARTIFACTS_VOLUME, Map.of("qits.system.runner.mirror", "artifacts"));
    plane.converge(BOTH);
    assertEquals(ARTIFACTS_ENV, plane.writtenArtifacts());

    plane.converge(ON);

    assertTrue(has(List.of("rm", "-f", MIRROR)), "another stamp: " + docker.calls());
    assertEquals(1, docker.calls("create").size());
    assertTrue(docker.volumes().containsKey(ARTIFACTS_VOLUME), "turned off, the cache stays");
    assertEquals("", plane.writtenArtifacts());
    assertEquals("", lastWrittenArtifacts());
    assertEquals(Map.of(), plane.leaseArtifacts());
    assertFalse(
        FakeDocker.withoutConfig(docker.calls("create").getFirst())
            .contains(ARTIFACTS_VOLUME + ":/var/lib/qits-mirror-node-artifacts"),
        "an off option's volume is not mounted");
  }

  @Test
  void theStampMovesWithEitherOptionAndBothUrls() {
    String both = plane.desired(BOTH, GATEWAY).stamp();
    assertNotEquals(plane.desired(ON, GATEWAY).stamp(), both);
    assertNotEquals(plane.desired(ARTIFACTS_ONLY, GATEWAY).stamp(), both);
    NodeMirror otherRegistry =
        new NodeMirror(
            true, true, false, IMAGE, ON.clientId(), SECRET, ON.tokenUrl(), GITHOST, ON.eventsUrl(),
            ON.projectsUrl(), "https://registry.qits.example.org", MIRROR_URL, null);
    NodeMirror otherMirror =
        new NodeMirror(
            true, true, false, IMAGE, ON.clientId(), SECRET, ON.tokenUrl(), GITHOST, ON.eventsUrl(),
            ON.projectsUrl(), REGISTRY_URL, "https://mirror.qits.example.org", null);
    assertNotEquals(both, plane.desired(otherRegistry, GATEWAY).stamp());
    assertNotEquals(both, plane.desired(otherMirror, GATEWAY).stamp());
    assertEquals(both, plane.desired(BOTH, GATEWAY).stamp());
  }

  @Test
  void anArtifactsOptionWithoutPlainHttpsBasesIsRefused() {
    NodeMirror noRegistry =
        new NodeMirror(
            true, true, false, IMAGE, ON.clientId(), SECRET, ON.tokenUrl(), GITHOST, ON.eventsUrl(),
            ON.projectsUrl(), null, MIRROR_URL, null);
    NodeMirror hostile =
        new NodeMirror(
            false, true, false, IMAGE, ON.clientId(), SECRET, ON.tokenUrl(), null, null, null,
            REGISTRY_URL, "https://mirror.qits.example.eu\nX=1", null);
    assertTrue(NodeMirrorPlane.refusal(noRegistry).isPresent());
    assertTrue(NodeMirrorPlane.refusal(hostile).isPresent());
    assertTrue(NodeMirrorPlane.refusal(BOTH).isEmpty());
  }

  @Test
  void anArtifactsResetEmptiesTheRoutingRemovesOnlyTheArtifactsVolumeAndKeepsTheGitState()
      throws Exception {
    docker.volume(STATE, Map.of("qits.system.runner.mirror", "state"));
    docker.volume(ARTIFACTS_VOLUME, Map.of("qits.system.runner.mirror", "artifacts"));
    docker.volume(NODE_GIT, Map.of("qits.system.runner", TARGET));
    mirrorIs(plane.desired(BOTH, GATEWAY).stamp(), "running", "healthy");
    docker.answerFor("run", READY_ARTIFACTS, 0, "", "");
    plane.converge(BOTH);
    assertEquals(ARTIFACTS_ENV, plane.writtenArtifacts());
    // what the reconcile after the reset finds: gone, so it is created afresh
    mirrorIs("0123456789abcdef", "running", "healthy");
    int before = docker.calls().size();

    plane.converge(BOTH, new NodeMirrorResets(0, 1));

    List<List<String>> calls =
        docker.calls().subList(before, docker.calls().size()).stream()
            .map(FakeDocker::withoutConfig)
            .toList();
    int emptied =
        indexOf(
            calls,
            c -> c.contains(NodeMirrorPlane.ARTIFACTS_WRITER_ARG0)
                && c.contains(NodeMirrorPlane.ARTIFACTS_CONTENT_ENV + "="));
    int stopped = indexOf(calls, c -> c.equals(List.of("stop", "-t", "10", MIRROR)));
    int volumeGone = indexOf(calls, c -> c.equals(List.of("volume", "rm", ARTIFACTS_VOLUME)));
    int created = indexOf(calls, c -> c.getFirst().equals("create"));
    assertTrue(emptied >= 0 && emptied < stopped && stopped < volumeGone, calls::toString);
    assertTrue(volumeGone < created, calls::toString);
    assertEquals(-1, indexOf(calls, c -> c.equals(List.of("volume", "rm", STATE))), "git kept");
    assertEquals(-1, indexOf(calls, c -> c.equals(List.of("volume", "rm", NODE_GIT))));
    assertTrue(docker.volumes().containsKey(STATE), "the git mirror keeps its clones");
    assertTrue(docker.volumes().containsKey(NODE_GIT), "running leases mount the routing volume");
    assertTrue(docker.volumes().containsKey(ARTIFACTS_VOLUME), "a fresh, empty artifacts volume");
    assertEquals(new NodeMirrorResets(0, 1), plane.applied());
    assertEquals("{\"git\":0,\"artifacts\":1}\n", Files.readString(resetsFile()));
    assertEquals("", plane.writtenArtifacts(), "the platform until the fresh mirror is ready");
    assertEquals(Map.of(), plane.leaseArtifacts());
    assertEquals(
        Map.of("git", 0L, "artifacts", 1L, "images", 0L),
        TargetHealthChecks.nodeMirror(plane, BOTH).data().get("resets"));

    int again = docker.calls().size();
    plane.converge(BOTH, new NodeMirrorResets(0, 1));
    assertFalse(
        docker.calls().subList(again, docker.calls().size()).stream()
            .anyMatch(c -> c.contains("volume") && c.contains("rm")),
        "an applied generation is not applied again");
  }

  @Test
  void aGitResetNeverTouchesTheArtifactsVolumeAndKeepsTheArtifactsGeneration() throws Exception {
    docker.volume(STATE, Map.of("qits.system.runner.mirror", "state"));
    docker.volume(ARTIFACTS_VOLUME, Map.of("qits.system.runner.mirror", "artifacts"));
    mirrorAbsent();
    plane.converge(NodeMirror.OFF, new NodeMirrorResets(0, 2));
    assertFalse(docker.volumes().containsKey(ARTIFACTS_VOLUME));
    docker.volume(ARTIFACTS_VOLUME, Map.of("qits.system.runner.mirror", "artifacts"));

    plane.converge(NodeMirror.OFF, new NodeMirrorResets(1, 2));

    assertFalse(docker.volumes().containsKey(STATE), "the git cache is gone");
    assertTrue(docker.volumes().containsKey(ARTIFACTS_VOLUME), "the artifacts cache is not");
    assertEquals(new NodeMirrorResets(1, 2), plane.applied());
    assertEquals(new NodeMirrorResets(1, 2), plane().applied(), "both kept across a restart");
  }

  @Test
  void anArtifactsResetThatCannotRemoveTheVolumeRecordsNothing() throws Exception {
    mirrorAbsent();
    docker.answerFor(
        "volume-rm", ARTIFACTS_VOLUME, 1, "", "Error response from daemon: volume is in use");

    plane.converge(NodeMirror.OFF, new NodeMirrorResets(0, 1));

    assertEquals(NodeMirrorResets.NONE, plane.applied());
    assertFalse(Files.exists(resetsFile()));
  }

  // --- the image part (qits-3005) ----------------------------------------------------------------

  private static final String BUILD_GW = "172.31.0.1";
  private static final String IMAGE_MIRROR_URL = "https://mirror.qits.example.eu";

  private static final NodeMirror IMAGES_ONLY =
      new NodeMirror(
          false,
          false,
          true,
          IMAGE,
          ON.clientId(),
          SECRET,
          ON.tokenUrl(),
          null,
          null,
          null,
          REGISTRY_URL,
          null,
          IMAGE_MIRROR_URL);

  private static final NodeMirror GIT_AND_IMAGES =
      new NodeMirror(
          true,
          false,
          true,
          IMAGE,
          ON.clientId(),
          SECRET,
          ON.tokenUrl(),
          GITHOST,
          ON.eventsUrl(),
          ON.projectsUrl(),
          REGISTRY_URL,
          null,
          IMAGE_MIRROR_URL);

  /** How often an images plane asked for the build network, and what that ensure answers. */
  private int buildNetworkEnsures;

  private Optional<String> buildNetworkAnswer = Optional.empty();

  /** {@link #plane()} with a counting build-network ensure, and the build network's gateway. */
  private NodeMirrorPlane imagesPlane() throws Exception {
    docker.answerFor("network-inspect", BUILD_NET, 0, BUILD_GW + " \n", "");
    return new NodeMirrorPlane(
        IDENTITY,
        TARGET,
        runnerDocker,
        new LeaseNetwork(IDENTITY, TARGET, runnerDocker),
        () -> Optional.of(RUNNER_IMAGE),
        image -> {
          pulled.add(image);
          return pullAnswer;
        },
        dir.resolve("runner-state"),
        BUILD_NET,
        () -> {
          buildNetworkEnsures++;
          return buildNetworkAnswer.isPresent()
              ? buildNetworkAnswer
              : new BuildPlane(IDENTITY, TARGET, runnerDocker, BuildkitSettings.DEFAULTS, 1)
                  .ensureNetwork();
        });
  }

  private List<String> mirrorCreate() {
    return FakeDocker.withoutConfig(
        docker.calls("create").stream().filter(c -> c.contains(MIRROR)).findFirst().orElseThrow());
  }

  private boolean volumeRemoved(String volume) {
    return has(List.of("volume", "rm", volume));
  }

  @Test
  void anImagesOnlyMirrorBindsTheBuildGatewayMountsTheImageCacheAndRoutesNothing()
      throws Exception {
    NodeMirrorPlane plane = imagesPlane();
    mirrorAbsent();

    plane.converge(IMAGES_ONLY);

    List<String> create = mirrorCreate();
    assertEquals("host", create.get(create.indexOf("--network") + 1), "still the host network");
    assertTrue(create.contains(IMAGES_VOL + ":/var/lib/qits-mirror-node-images"), create::toString);
    assertFalse(create.contains(STATE + ":/var/lib/qits-mirror-node"), "no git state");
    assertFalse(
        create.contains(ARTIFACTS_VOLUME + ":/var/lib/qits-mirror-node-artifacts"),
        "no artifacts cache");
    for (String env :
        List.of(
            "QITS_MIRROR_NODE_GIT=false",
            "QITS_MIRROR_NODE_IMAGES=true",
            "QITS_MIRROR_NODE_REGISTRY_URL=" + REGISTRY_URL,
            "QITS_MIRROR_NODE_IMAGE_MIRROR_URL=" + IMAGE_MIRROR_URL,
            "QITS_MIRROR_NODE_IMAGES_BIND_ADDRESS=" + BUILD_GW,
            "QITS_MIRROR_NODE_IMAGES_PORT=47381",
            "QITS_MIRROR_NODE_IMAGES_DIR=/var/lib/qits-mirror-node-images")) {
      assertTrue(create.contains(env), env + " in " + create);
    }
    assertFalse(
        create.stream()
            .anyMatch(
                a -> a.startsWith("QITS_MIRROR_NODE_GITHOST_URL=")
                    || a.startsWith("QITS_MIRROR_NODE_ARTIFACTS")
                    || a.startsWith("QITS_MIRROR_NODE_MIRROR_URL=")),
        "neither git's nor artifacts' keys: " + create);
    assertEquals(1, buildNetworkEnsures, "the build network is ensured before its gateway is read");
    assertTrue(
        has(
            List.of(
                "network",
                "inspect",
                "--format",
                "{{range .IPAM.Config}}{{.Gateway}} {{end}}",
                BUILD_NET)),
        docker.calls()::toString);
    assertEquals(Map.of("qits.system.runner.mirror", "images"), docker.volumes().get(IMAGES_VOL));
    assertFalse(docker.volumes().containsKey(STATE));

    // healthy: neither routing file names the mirror, and nothing is probed for them
    mirrorIs(plane.desired(IMAGES_ONLY, GATEWAY, BUILD_GW).stamp(), "running", "healthy");
    plane.converge(IMAGES_ONLY);
    assertEquals("", plane.written(), "an images-only mirror routes no git");
    assertEquals("", plane.writtenArtifacts(), "nor artifacts");
    assertEquals(Map.of(), plane.leaseArtifacts());
    assertTrue(probes().isEmpty(), docker.calls()::toString);
    assertEquals(
        new BuildPlane.NodeCache(BUILD_GW, "registry.qits.example.eu", "mirror.qits.example.eu"),
        plane.nodeCache(IMAGES_ONLY));
  }

  @Test
  void gitAndImagesRunOneContainerWithBothVolumesAndTheGitRouting() throws Exception {
    NodeMirrorPlane plane = imagesPlane();
    mirrorAbsent();

    plane.converge(GIT_AND_IMAGES);

    List<String> create = mirrorCreate();
    assertTrue(create.contains(STATE + ":/var/lib/qits-mirror-node"), create::toString);
    assertTrue(create.contains(IMAGES_VOL + ":/var/lib/qits-mirror-node-images"), create::toString);
    for (String env :
        List.of(
            "QITS_MIRROR_NODE_GIT=true",
            "QITS_MIRROR_NODE_IMAGES=true",
            "QITS_MIRROR_NODE_BIND_ADDRESS=" + GATEWAY,
            "QITS_MIRROR_NODE_PORT=47380",
            "QITS_MIRROR_NODE_GITHOST_URL=" + GITHOST,
            "QITS_MIRROR_NODE_IMAGES_BIND_ADDRESS=" + BUILD_GW,
            "QITS_MIRROR_NODE_IMAGES_PORT=47381")) {
      assertTrue(create.contains(env), env + " in " + create);
    }
    assertEquals(1, docker.calls("create").size(), "one container serves both");

    mirrorIs(plane.desired(GIT_AND_IMAGES, GATEWAY, BUILD_GW).stamp(), "running", "healthy");
    plane.converge(GIT_AND_IMAGES);
    assertEquals(ROUTING, plane.written(), "git still routes through it");
    assertTrue(plane.nodeCache(GIT_AND_IMAGES) != null);
  }

  @Test
  void allOffRemovesTheContainerAndKeepsEveryVolume() throws Exception {
    NodeMirrorPlane plane = imagesPlane();
    docker.volume(STATE, Map.of("qits.system.runner.mirror", "state"));
    docker.volume(IMAGES_VOL, Map.of("qits.system.runner.mirror", "images"));
    mirrorIs(plane.desired(GIT_AND_IMAGES, GATEWAY, BUILD_GW).stamp(), "running", "healthy");

    plane.converge(NodeMirror.OFF);

    assertTrue(has(List.of("rm", "-f", MIRROR)), docker.calls()::toString);
    assertTrue(docker.volumes().containsKey(STATE));
    assertTrue(docker.volumes().containsKey(IMAGES_VOL));
    assertTrue(docker.calls("create").isEmpty());
    assertNull(plane.nodeCache(NodeMirror.OFF));
    assertNull(plane.nodeCache(GIT_AND_IMAGES), "nothing built while off");
  }

  @Test
  void withoutImagesTheMirrorNeverAsksForTheBuildNetworkAndTheBuilderGetsNoCache()
      throws Exception {
    NodeMirrorPlane plane = imagesPlane();
    assertEquals(plane.desired(ON, GATEWAY).stamp(), plane.desired(ON, GATEWAY, null).stamp());
    mirrorAbsent();

    plane.converge(ON);

    assertEquals(0, buildNetworkEnsures);
    assertFalse(mirrorCreate().stream().anyMatch(a -> a.startsWith("QITS_MIRROR_NODE_IMAGES")));
    assertFalse(docker.volumes().containsKey(IMAGES_VOL));
    assertNull(plane.nodeCache(ON), "no image cache for the builder while images is off");
    assertNull(plane.nodeCache(BOTH), "nor for artifacts");
  }

  @Test
  void theStampMovesWhenImagesTogglesAndWithTheBuildGatewayAndTheImageMirror() {
    String gitOnly = plane.desired(ON, GATEWAY).stamp();
    String both = plane.desired(GIT_AND_IMAGES, GATEWAY, BUILD_GW).stamp();
    assertNotEquals(gitOnly, both, "turning images on replaces the mirror");
    assertNotEquals(both, plane.desired(IMAGES_ONLY, GATEWAY, BUILD_GW).stamp(), "git off");
    assertNotEquals(
        both, plane.desired(GIT_AND_IMAGES, GATEWAY, "172.31.9.1").stamp(), "a moved gateway");
    NodeMirror otherMirror =
        new NodeMirror(
            true, false, true, IMAGE, ON.clientId(), SECRET, ON.tokenUrl(), GITHOST,
            ON.eventsUrl(), ON.projectsUrl(), REGISTRY_URL, null, "https://mirror.qits.example.org");
    assertNotEquals(both, plane.desired(otherMirror, GATEWAY, BUILD_GW).stamp());
    assertFalse(both.contains(SECRET));
  }

  @Test
  void aBuildNetworkThatCannotBeMadeRunsNoMirror() throws Exception {
    NodeMirrorPlane plane = imagesPlane();
    mirrorAbsent();
    buildNetworkAnswer = Optional.of("could not create the build network " + BUILD_NET + ": boom");

    plane.converge(IMAGES_ONLY);

    assertTrue(docker.calls("create").isEmpty(), docker.calls()::toString);
    assertNull(plane.nodeCache(IMAGES_ONLY));
  }

  @Test
  void anImagesResetRemovesOnlyTheImageCacheAndRecordsItsGeneration() throws Exception {
    NodeMirrorPlane plane = imagesPlane();
    docker.volume(STATE, Map.of("qits.system.runner.mirror", "state"));
    docker.volume(ARTIFACTS_VOLUME, Map.of("qits.system.runner.mirror", "artifacts"));
    docker.volume(IMAGES_VOL, Map.of("qits.system.runner.mirror", "images"));
    docker.volume(NODE_GIT, Map.of("qits.system.runner", TARGET));
    mirrorIs(plane.desired(GIT_AND_IMAGES, GATEWAY, BUILD_GW).stamp(), "running", "healthy");
    plane.converge(GIT_AND_IMAGES);
    assertEquals(ROUTING, plane.written());
    // gone stale, as in the git reset above: the fake answers one inspect for every look, so the
    // reconcile after the reset replaces what it finds
    mirrorIs("0123456789abcdef", "running", "healthy");
    int before = docker.calls().size();

    plane.converge(GIT_AND_IMAGES, new NodeMirrorResets(0, 0, 1));

    List<List<String>> calls =
        docker.calls().subList(before, docker.calls().size()).stream()
            .map(FakeDocker::withoutConfig)
            .toList();
    assertTrue(calls.contains(List.of("rm", "-f", MIRROR)), calls::toString);
    assertTrue(calls.contains(List.of("volume", "rm", IMAGES_VOL)), calls::toString);
    assertFalse(calls.contains(List.of("volume", "rm", STATE)), "the git state stays: " + calls);
    assertFalse(calls.contains(List.of("volume", "rm", ARTIFACTS_VOLUME)), "and artifacts'");
    assertEquals("", plane.written(), "git goes back to githost while the mirror is replaced");
    assertTrue(docker.volumes().containsKey(IMAGES_VOL), "a fresh, empty image cache");
    assertTrue(calls.stream().anyMatch(c -> c.getFirst().equals("create")), "started again: on");
    assertEquals(new NodeMirrorResets(0, 0, 1), plane.applied());
    assertEquals("{\"git\":0,\"images\":1}\n", Files.readString(resetsFile()));
    assertEquals(
        Map.of("git", 0L, "artifacts", 0L, "images", 1L),
        TargetHealthChecks.nodeMirror(plane, GIT_AND_IMAGES).data().get("resets"));
  }

  @Test
  void aGitOrArtifactsResetNeverRemovesTheImageCacheAndKeepsItsGeneration() throws Exception {
    NodeMirrorPlane plane = imagesPlane();
    docker.volume(STATE, Map.of("qits.system.runner.mirror", "state"));
    docker.volume(IMAGES_VOL, Map.of("qits.system.runner.mirror", "images"));
    mirrorAbsent();
    plane.converge(NodeMirror.OFF, new NodeMirrorResets(0, 0, 4));
    assertTrue(volumeRemoved(IMAGES_VOL));
    docker.volume(IMAGES_VOL, Map.of("qits.system.runner.mirror", "images"));
    int before = docker.calls().size();

    plane.converge(NodeMirror.OFF, new NodeMirrorResets(1, 2, 4));

    List<List<String>> calls =
        docker.calls().subList(before, docker.calls().size()).stream()
            .map(FakeDocker::withoutConfig)
            .toList();
    assertTrue(calls.contains(List.of("volume", "rm", STATE)), calls::toString);
    assertTrue(calls.contains(List.of("volume", "rm", ARTIFACTS_VOLUME)), calls::toString);
    assertFalse(calls.contains(List.of("volume", "rm", IMAGES_VOL)), "the image cache stays");
    assertTrue(docker.volumes().containsKey(IMAGES_VOL));
    assertEquals(new NodeMirrorResets(1, 2, 4), plane.applied(), "images' generation is kept");
    assertEquals(
        "{\"git\":1,\"artifacts\":2,\"images\":4}\n", Files.readString(resetsFile()));
  }

  @Test
  void anOldRecordReadsImagesAsZero() throws Exception {
    Files.createDirectories(resetsFile().getParent());
    Files.writeString(resetsFile(), "{\"git\":3,\"artifacts\":1}\n");
    mirrorAbsent();
    NodeMirrorPlane restarted = imagesPlane();
    assertEquals(new NodeMirrorResets(3, 1, 0), restarted.applied());

    restarted.converge(NodeMirror.OFF, new NodeMirrorResets(3, 1, 1));

    assertFalse(volumeRemoved(STATE), "git generation 3 was applied already");
    assertFalse(volumeRemoved(ARTIFACTS_VOLUME), "artifacts generation 1 too");
    assertTrue(volumeRemoved(IMAGES_VOL), docker.calls()::toString);
    assertEquals(
        "{\"git\":3,\"artifacts\":1,\"images\":1}\n", Files.readString(resetsFile()));
  }

  @Test
  void theHealthCheckReportsTheImagePart() throws Exception {
    NodeMirrorPlane plane = imagesPlane();
    mirrorAbsent();
    plane.converge(IMAGES_ONLY);

    var report = TargetHealthChecks.nodeMirror(plane, IMAGES_ONLY);

    assertTrue(report.ok());
    @SuppressWarnings("unchecked")
    Map<String, Object> images = (Map<String, Object>) report.data().get("images");
    assertEquals(true, images.get("on"));
    assertEquals(false, images.get("ready"), "absent is not ready");
    assertEquals(BUILD_GW, images.get("buildGateway"));
    assertEquals(IMAGES_VOL, images.get("volume"));
    assertEquals(true, images.get("builder"), "the builder pulls through it");
    assertEquals(Map.of("git", 0L, "artifacts", 0L, "images", 0L), report.data().get("resets"));
    assertTrue(report.detail().contains("images not ready"), report.detail());
    assertFalse(String.valueOf(report.data()).contains(SECRET));

    mirrorIs(plane.desired(IMAGES_ONLY, GATEWAY, BUILD_GW).stamp(), "running", "healthy");
    @SuppressWarnings("unchecked")
    Map<String, Object> healthy =
        (Map<String, Object>) TargetHealthChecks.nodeMirror(plane, IMAGES_ONLY).data().get("images");
    assertEquals(true, healthy.get("ready"));
    assertEquals(
        false,
        ((Map<?, ?>) TargetHealthChecks.nodeMirror(plane, ON).data().get("images")).get("on"));
  }

  @Test
  void anImagesOptionWithoutPlainHttpsBasesIsRefusedAndNeedsNoGitUrls() {
    assertTrue(NodeMirrorPlane.refusal(IMAGES_ONLY).isEmpty(), "git urls are git's alone");
    assertTrue(NodeMirrorPlane.refusal(GIT_AND_IMAGES).isEmpty());
    NodeMirror noImageMirror =
        new NodeMirror(
            false, false, true, IMAGE, ON.clientId(), SECRET, ON.tokenUrl(), null, null, null,
            REGISTRY_URL, MIRROR_URL, null);
    assertTrue(NodeMirrorPlane.refusal(noImageMirror).isPresent(), "mirrorUrl is artifacts'");
    NodeMirror hostile =
        new NodeMirror(
            false, false, true, IMAGE, ON.clientId(), SECRET, ON.tokenUrl(), null, null, null,
            REGISTRY_URL, null, "https://mirror\"x");
    assertTrue(NodeMirrorPlane.refusal(hostile).isPresent());
  }

  // --- helpers ------------------------------------------------------------------------------------

  private List<List<String>> writes() {
    return docker.calls("run").stream()
        .filter(c -> c.contains(NodeMirrorPlane.WRITER_ARG0))
        .toList();
  }

  private List<List<String>> opens() {
    return docker.calls("run").stream()
        .filter(c -> c.contains(NodeMirrorPlane.OPENER_ARG0))
        .toList();
  }

  private List<List<String>> probes() {
    return docker.calls("run").stream().filter(c -> c.contains("wget")).toList();
  }

  private List<List<String>> artifactsWrites() {
    return docker.calls("run").stream()
        .filter(c -> c.contains(NodeMirrorPlane.ARTIFACTS_WRITER_ARG0))
        .toList();
  }

  private String lastWrittenArtifacts() {
    List<String> write = artifactsWrites().getLast();
    String env = write.get(write.indexOf("-e") + 1);
    return env.substring((NodeMirrorPlane.ARTIFACTS_CONTENT_ENV + "=").length());
  }

  private long probesOf(String url) {
    return probes().stream().filter(c -> c.contains(url)).count();
  }

  private String lastWritten() {
    List<String> write = writes().getLast();
    String env = write.get(write.indexOf("-e") + 1);
    return env.substring((NodeMirrorPlane.CONTENT_ENV + "=").length());
  }

  private boolean has(List<String> call) {
    return docker.calls().stream().map(FakeDocker::withoutConfig).anyMatch(call::equals);
  }

  private static int indexOf(
      List<List<String>> calls, java.util.function.Predicate<List<String>> which) {
    for (int i = 0; i < calls.size(); i++) {
      if (which.test(calls.get(i))) {
        return i;
      }
    }
    return -1;
  }

  // --- the Go module prefix (qits-3357) -----------------------------------------------------------

  private static NodeMirror withPrefix(NodeMirror base, String prefix) {
    return new NodeMirror(
        base.git(), base.artifacts(), base.images(), base.image(), base.clientId(),
        base.clientSecret(), base.tokenUrl(), base.githostUrl(), base.eventsUrl(),
        base.projectsUrl(), base.registryUrl(), base.mirrorUrl(), base.imageMirrorUrl(), prefix);
  }

  @Test
  void theGoModulePrefixIsPassedOnlyWhileArtifactsIsOnAndOnlyWhenSent() {
    String key = "QITS_MIRROR_NODE_GO_MODULE_PREFIX";
    assertEquals(
        "qits.example.eu",
        NodeMirrorPlane.environment(withPrefix(BOTH, "qits.example.eu"), GATEWAY).get(key));
    assertEquals(
        "qits.example.eu",
        NodeMirrorPlane.environment(withPrefix(ARTIFACTS_ONLY, "qits.example.eu"), GATEWAY).get(key));
    assertFalse(NodeMirrorPlane.environment(BOTH, GATEWAY).containsKey(key), "a host before it");
    assertFalse(
        NodeMirrorPlane.environment(withPrefix(ON, "qits.example.eu"), GATEWAY).containsKey(key),
        "artifacts off");
    assertFalse(
        NodeMirrorPlane.environment(withPrefix(GIT_AND_IMAGES, "qits.example.eu"), GATEWAY, BUILD_GW)
            .containsKey(key),
        "images without artifacts");
  }

  @Test
  void theStampMovesWithTheGoModulePrefixAndHoldsWithoutIt() {
    String before = plane.desired(BOTH, GATEWAY).stamp();
    assertEquals(before, plane.desired(withPrefix(BOTH, null), GATEWAY).stamp(), "absent: unchanged");
    String with = plane.desired(withPrefix(BOTH, "qits.example.eu"), GATEWAY).stamp();
    assertNotEquals(before, with);
    assertNotEquals(with, plane.desired(withPrefix(BOTH, "qits.example.org"), GATEWAY).stamp());
    assertEquals(
        plane.desired(ON, GATEWAY).stamp(),
        plane.desired(withPrefix(ON, "qits.example.eu"), GATEWAY).stamp(),
        "artifacts off: the prefix shapes nothing");
  }

  @Test
  void aMalformedGoModulePrefixIsRefused() {
    for (String bad : List.of("", "localhost", "Qits.example.eu", "qits.example.eu\nX=1", "https://qits.example.eu")) {
      assertTrue(NodeMirrorPlane.refusal(withPrefix(BOTH, bad)).isPresent(), bad);
    }
    assertTrue(NodeMirrorPlane.refusal(withPrefix(BOTH, "qits.example.eu")).isEmpty());
    assertTrue(NodeMirrorPlane.refusal(withPrefix(ON, "not checked while artifacts is off")).isEmpty());
  }

  @Test
  void aNewGoModulePrefixReplacesTheMirrorWithTheRoutingEmptiedFirst() throws Exception {
    docker.volume(STATE, Map.of("qits.system.runner.mirror", "state"));
    docker.volume(ARTIFACTS_VOLUME, Map.of("qits.system.runner.mirror", "artifacts"));
    mirrorIs(plane.desired(BOTH, GATEWAY).stamp(), "running", "healthy");
    plane.converge(BOTH);
    assertEquals(ROUTING, plane.written());
    int before = docker.calls().size();

    NodeMirror prefixed = withPrefix(BOTH, "qits.example.eu");
    plane.converge(prefixed);

    List<List<String>> calls =
        docker.calls().subList(before, docker.calls().size()).stream()
            .map(FakeDocker::withoutConfig)
            .toList();
    int emptied =
        indexOf(
            calls,
            c -> c.contains(NodeMirrorPlane.WRITER_ARG0)
                && c.contains(NodeMirrorPlane.CONTENT_ENV + "="));
    int stopped = indexOf(calls, c -> c.equals(List.of("stop", "-t", "10", MIRROR)));
    assertTrue(emptied >= 0 && emptied < stopped, "routing emptied before the mirror stops: " + calls);
    assertTrue(
        calls.stream()
            .anyMatch(
                c -> c.contains(MIRROR)
                    && c.contains("QITS_MIRROR_NODE_GO_MODULE_PREFIX=qits.example.eu")),
        "the new mirror carries the prefix: " + calls);
  }
}
