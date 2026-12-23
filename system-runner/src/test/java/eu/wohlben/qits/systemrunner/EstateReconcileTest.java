package eu.wohlben.qits.systemrunner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.runner.protocol.Ack;
import eu.wohlben.qits.runner.protocol.Hello;
import eu.wohlben.qits.runner.protocol.Reserve;
import eu.wohlben.qits.runner.protocol.RunnerCodec;
import eu.wohlben.qits.runner.protocol.UpgradeReady;
import eu.wohlben.qits.runner.toolkit.Decommission;
import eu.wohlben.qits.runner.toolkit.HostFacts;
import eu.wohlben.qits.runner.toolkit.Housekeeping;
import eu.wohlben.qits.runner.toolkit.HousekeepingContext;
import eu.wohlben.qits.runner.toolkit.RunnerDocker;
import eu.wohlben.qits.runner.toolkit.RunnerExit;
import eu.wohlben.qits.runner.toolkit.RunnerIdentity;
import eu.wohlben.qits.runner.toolkit.RunnerRuntime;
import eu.wohlben.qits.runner.toolkit.RunnerSettings;
import eu.wohlben.qits.runner.toolkit.SelfUpdate;
import eu.wohlben.qits.runner.toolkit.SuccessorNetworking;
import eu.wohlben.qits.runner.toolkit.TeardownItem;
import eu.wohlben.qits.runner.toolkit.Telemetry;
import eu.wohlben.qits.runner.toolkit.testing.FakeDocker;
import eu.wohlben.qits.runner.toolkit.testing.FakeRunnerHost;
import eu.wohlben.qits.systemrunner.protocol.Adopt;
import eu.wohlben.qits.systemrunner.protocol.DesiredState;
import eu.wohlben.qits.systemrunner.protocol.Estate;
import eu.wohlben.qits.systemrunner.protocol.Exec;
import eu.wohlben.qits.systemrunner.protocol.ExecOp;
import eu.wohlben.qits.systemrunner.protocol.ExecResult;
import eu.wohlben.qits.systemrunner.protocol.Docker;
import eu.wohlben.qits.systemrunner.protocol.DockerOp;
import eu.wohlben.qits.systemrunner.protocol.DockerResult;
import eu.wohlben.qits.systemrunner.protocol.DockerStatus;
import eu.wohlben.qits.systemrunner.protocol.HealthCheck;
import eu.wohlben.qits.systemrunner.protocol.HealthChecked;
import eu.wohlben.qits.systemrunner.protocol.Inventory;
import eu.wohlben.qits.systemrunner.protocol.ImageBuild;
import eu.wohlben.qits.systemrunner.protocol.LeaseEntry;
import eu.wohlben.qits.systemrunner.protocol.LeaseRepository;
import eu.wohlben.qits.systemrunner.protocol.LeaseReport;
import eu.wohlben.qits.systemrunner.protocol.LeaseSpec;
import eu.wohlben.qits.systemrunner.protocol.LeaseState;
import eu.wohlben.qits.systemrunner.protocol.Limits;
import eu.wohlben.qits.systemrunner.protocol.LoginPresence;
import eu.wohlben.qits.systemrunner.protocol.LoginState;
import eu.wohlben.qits.systemrunner.protocol.MountPolicy;
import eu.wohlben.qits.systemrunner.protocol.NodeMemory;
import eu.wohlben.qits.systemrunner.protocol.NodeMirror;
import eu.wohlben.qits.systemrunner.protocol.NodeMirrorResets;
import eu.wohlben.qits.systemrunner.protocol.SignIn;
import eu.wohlben.qits.systemrunner.protocol.SignInProgress;
import eu.wohlben.qits.systemrunner.protocol.SignInState;
import eu.wohlben.qits.systemrunner.protocol.SlotImages;
import eu.wohlben.qits.systemrunner.protocol.SlotType;
import eu.wohlben.qits.systemrunner.protocol.SystemRunnerAck;
import eu.wohlben.qits.systemrunner.protocol.SystemRunnerBinary;
import eu.wohlben.qits.systemrunner.protocol.SystemRunnerCapabilities;
import eu.wohlben.qits.systemrunner.protocol.SystemRunnerCodec;
import eu.wohlben.qits.systemrunner.protocol.SystemRunnerMessage;
import eu.wohlben.qits.systemrunner.protocol.SystemRunnerProtocol;
import io.vertx.core.Vertx;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.jboss.logging.Logger;
import org.junit.jupiter.api.io.TempDir;

/**
 * The target runner's estate reconcile, end to end, against qits-runner-toolkit's own fixtures:
 * {@link FakeRunnerHost} (register door, token endpoint, control socket, each scripted here) and
 * {@link FakeDocker} (a script the production process seam forks as docker). The runtime is the
 * toolkit's {@link RunnerRuntime} with {@link SystemRunnerDomain}, exactly what {@code Main} hands
 * {@code RunnerLauncher}; only the node's clocks are shrunk. The shape is
 * qits-projects-desk-runner-daemon's {@code DeskRunnerTest}: start, recreate on a spec hash, remove
 * on ENDED, adopt — and the refusals a lease is FAILED for.
 */
@EnabledOnOs(OS.LINUX)
class EstateReconcileTest {

  private static final RunnerIdentity IDENTITY = SystemRunnerIdentity.IDENTITY;

  private static final RunnerCodec<SystemRunnerMessage> CODEC =
      new RunnerCodec<>(IDENTITY.vocabulary(), new SystemRunnerCodec());

  private static final String SELF = "0123456789ab";
  private static final String TARGET = "r1";

  private static final String REGISTRY = "registry.example:5000/qits/";
  private static final String WS_IMAGE = REGISTRY + "workspace:2026.1023.1";
  private static final String WS_NEXT = REGISTRY + "workspace:2026.1024.1";
  private static final String DESK_IMAGE = REGISTRY + "project-agent:2026.1023.1";
  private static final String WARM = REGISTRY + "workspace:2026.1027.1";
  private static final String WARM2 = REGISTRY + "workspace:2026.1027.2";
  private static final SystemRunnerAck ACK =
      new SystemRunnerAck(
          new SlotImages(
              REGISTRY + "workspace",
              REGISTRY + "project-agent",
              REGISTRY + "build-images"),
          WS_IMAGE,
          null);

  private static final String L1 = "8273c743-e0bb-4d93-90d4-391aa10d9151";
  private static final String L2 = "5ca0e7e9-7dd8-4128-bbdd-58aa40d9b397";
  private static final String DESK_ID = "9d6f1c2a-1b2c-4d5e-8f90-0a1b2c3d4e5f";

  private static final String H1 = "sha256-hash-one";
  private static final String H2 = "sha256-hash-two";

  private static final String DOT_CLAUDE = "qits-system-runner-dot-claude-r1";
  private static final String M2 = "qits-system-runner-m2-r1";
  private static final String PNPM = "qits-system-runner-pnpm-r1";
  private static final String NODE_GIT = "qits-system-runner-node-git-r1";

  private static final String CI_GIT = "qits-system-runner-ci-git-r1";
  private static final String CI_M2 = "qits-system-runner-ci-m2-r1";
  private static final String CI_PNPM = "qits-system-runner-ci-pnpm-r1";
  private static final String CI_DAEMON = "qits-system-runner-ci-daemon-r1";
  private static final String CI_GOMOD = "qits-system-runner-ci-gomod-r1";
  private static final String BUILDER = "qits-system-runner-buildkitd-r1";
  private static final String BUILD_NET = "qits-system-runner-build-r1";
  private static final String LEASE_NET = "qits-system-runner-leases-r1";

  private static final String OLD_WS = "qits-workspaces-runner-ws-42-0f0e0d0c";

  private static final String RELEASE_IMAGE = REGISTRY + "build-images/ci-slot:2026.1207.1";
  private static final String RR = "rel-qrels-rr-1";
  private static final String STEP = "./mvnw -B verify";

  private final Vertx vertx = Vertx.vertx();
  private FakeRunnerHost host;
  private FakeDocker docker;
  private SystemRunnerDomain domain;
  private RunnerRuntime<SystemRunnerMessage> runner;
  private CompletableFuture<Integer> exit;
  private final Map<String, String> extraEnv = new HashMap<>();

  /** The domain's clock: the system's, moved forward when a test outwaits a cache (qits-2091). */
  private final ShiftedClock clock = new ShiftedClock();

  /** Undone after each test: a log handler a test added, for one. */
  private final List<Runnable> cleanups = new ArrayList<>();

  /** No cgroup tree and no vmstat unless a test builds one: every memory fact null. */
  private CgroupSettings cgroups;

  @TempDir Path state;
  @TempDir Path dockerDir;

  /** The runner's own resolv.conf as {@link PlatformDns} reads it; written where a test needs it. */
  private Path resolvConf;

  /** Whether the node tunnel's DNS answers: not on this node unless a test says so. */
  private NodeTunnel.Probe tunnelProbe = NodeTunnel.NEVER;

  /** Where the runner's log goes: nowhere unless a test reads what was shipped (qits-3206). */
  private Telemetry telemetry = Telemetry.off();

  /** Run first in the domain's every {@code onAck}: nothing unless a test holds the Ack back. */
  private Runnable beforeAck = () -> {};

  /** How often the domain looks at the node. */
  private Duration lookEvery = Duration.ofMillis(200);

  /** The node's kvm device: none, whatever the machine running the suite has (qits-4172). */
  private KvmProbe kvm = KvmProbe.ABSENT;

  /** The node mirror's helper image: the runner's own (none here) unless a test names one. */
  private Supplier<Optional<String>> mirrorHelper;

  /** Whether a speculative pull fits on the disk: the domain's own (reserve off) unless set. */
  private PullRoom pullRoom;

  @BeforeEach
  void setUp() throws Exception {
    host = new FakeRunnerHost(vertx, IDENTITY, CODEC);
    docker = new FakeDocker(dockerDir);
    docker.answerFor("run", "status", 0, "{\"loggedIn\": true}\n", "");
    docker.answerFor("run", LoginProbe.KIMI_CHECK, 0, "", "");
    docker.answer("info", 0, "ENGINE-ID-1|node-1\n", "");
    // no preparer ran on this node, unless a test says so
    docker.answerFor("volume-inspect", RELEASE_WORK, 1, "", "Error: No such volume: " + RELEASE_WORK);
    shrinkLook("need 1048576\ndone\n");
    cgroups = new CgroupSettings(dockerDir.resolve("no-cgroup"), dockerDir.resolve("no-vmstat"));
    resolvConf = dockerDir.resolve("resolv.conf");
  }

  @AfterEach
  void tearDown() throws Exception {
    cleanups.forEach(Runnable::run);
    if (runner != null) {
      runner.stop(RunnerExit.OK);
      exit.get(10, TimeUnit.SECONDS);
    }
    if (domain != null) {
      domain.close();
    }
    host.close();
    vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
  }

  // ---- register and hello -----------------------------------------------------------------------

  @Test
  void itRegistersAtTheSystemDoorAndSaysHelloWithTheTargetsCapabilities() throws Exception {
    estateThenAck();
    start();

    Hello hello = host.await(Hello.class);
    assertEquals(List.of("/system/api/targets/r1/register"), host.registerPaths);
    assertEquals(SystemRunnerBinary.VERSION, hello.runnerVersion());
    assertEquals(1, hello.capabilityVersion());
    assertEquals(
        new SystemRunnerCapabilities(
            true, "amd64", "linux", 2, "ENGINE-ID-1", "node-1", DOT_CLAUDE, true, true, false,
            true),
        SystemRunnerCapabilities.of(hello.capabilities()));
    assertFalse(CODEC.encode(hello).containsKey("heldLeases"), "absent on a first connection");
  }

  // ---- kvm (qits-4172) ---------------------------------------------------------------------------

  private static LeaseEntry kvmDesk(String leaseId, String hash) {
    LeaseSpec plain = spec(DESK_IMAGE, env());
    return new LeaseEntry(
        leaseId,
        SlotType.DESK,
        DesiredState.RUNNING,
        new LeaseSpec(
            plain.image(), plain.env(), plain.user(), plain.limits(), null, List.of("kvm")),
        hash,
        "desk-" + DESK_ID,
        null);
  }

  @Test
  void aNodeWithKvmSaysSoInItsHelloAndALeaseThatRequiresItGetsTheDeviceAndItsGroup()
      throws Exception {
    kvm = () -> Optional.of(new KvmProbe.Device("/dev/kvm", 994));
    estateThenAck(kvmDesk(L1, H1), workspace(L2, H2));
    start();

    assertTrue(SystemRunnerCapabilities.of(host.await(Hello.class).capabilities()).kvm());
    awaitTrue(() -> !runsOf(lease(L1)).isEmpty() && !runsOf(lease(L2)).isEmpty());
    List<String> run = runOf(lease(L1));
    assertEquals("/dev/kvm", run.get(run.indexOf("--device") + 1), run::toString);
    assertEquals("994", run.get(run.indexOf("--group-add") + 1), run::toString);
    List<String> plain = runOf(lease(L2));
    assertFalse(plain.contains("--device"), plain::toString);
    assertFalse(plain.contains("--group-add"), plain::toString);
  }

  @Test
  void aLeaseThatRequiresKvmOnANodeWithoutItFailsAndNoContainerIsMade() throws Exception {
    estateThenAck(kvmDesk(L1, H1));
    start();

    assertFalse(SystemRunnerCapabilities.of(host.await(Hello.class).capabilities()).kvm());
    Inventory failed = awaitInventory(i -> leaseOf(i, L1, r -> r.state() == LeaseState.FAILED));
    assertTrue(report(failed, L1).detail().contains("requires kvm"), report(failed, L1)::detail);
    assertTrue(runsOf(lease(L1)).isEmpty(), "no container");
  }

  // ---- pull before drain (qits-4786) ------------------------------------------------------------

  @Test
  void aSelfUpdatingRunnerPullsBeforeItDrainsSaysSoInItsHelloAndSendsUpgradeReady()
      throws Exception {
    estateThenAck();
    start();

    assertTrue(
        SystemRunnerCapabilities.of(host.await(Hello.class).capabilities()).pullsBeforeDrain());
    assertTrue(domain.pullsBeforeDrain());
    domain.onUpgradeReady("2026.1222.203357", runner.session());
    assertEquals(new UpgradeReady("2026.1222.203357"), host.await(UpgradeReady.class));
  }

  @Test
  void aDeployerManagedRunnerDrainsAsTheToolkitAlwaysDidAndSaysNothingOfPullingFirst()
      throws Exception {
    extraEnv.put(IDENTITY.env(RunnerSettings.SELF_UPDATE), "false");
    estateThenAck();
    start();

    assertFalse(
        SystemRunnerCapabilities.of(host.await(Hello.class).capabilities()).pullsBeforeDrain());
    assertFalse(domain.pullsBeforeDrain());
  }

  // ---- node records (qits-3206) -----------------------------------------------------------------

  /**
   * The node's docker events go to the target's own bucket — {@code service.name}
   * {@code qits-target-<id>}, resource {@code qits.target.id} — and never into the runner's own
   * log's; the stream that is started again after it ends ships nothing twice.
   */
  @Test
  void dockerEventsAreShippedToTheTargetsOwnBucketAndNeverToTheRunnersLog() throws Exception {
    String id = "4f6c1e0b2a9d4f6c1e0b2a9d4f6c1e0b2a9d4f6c1e0b2a9d4f6c1e0b2a9d0001";
    long at = System.currentTimeMillis() * 1_000_000L;
    String text = "die " + lease(L1) + " exit 137";
    docker
        .answer(
            "events",
            0,
            "qits-event|" + at + "|die|" + id + "|" + lease(L1) + "|" + WS_IMAGE + "|137|\n",
            "")
        .holdOpen("events", 1);
    telemetry =
        new Telemetry(
            vertx,
            IDENTITY.logName(),
            new eu.wohlben.qits.runner.toolkit.Http(vertx, 5_000),
            host.base() + FakeRunnerHost.OTEL_PATH,
            Map.of("service.name", IDENTITY.serviceName()),
            SystemRunnerBinary.VERSION,
            new Telemetry.Settings(4096, 512, 100),
            System::nanoTime);
    estateThenAck();
    start();

    awaitTrue(() -> shippedWith(text).size() == 1);
    awaitTrue(() -> shippingStreams().size() >= 2);
    Thread.sleep(500);

    List<byte[]> bodies = shippedWith(text);
    assertEquals(1, bodies.size(), "shipped once, though the second stream printed it again");
    byte[] body = bodies.getFirst();
    assertEquals("qits-target-" + TARGET, resourceValue(body, "service.name"));
    assertEquals(TARGET, resourceValue(body, "qits.target.id"));
    for (String expected : List.of("docker-event", L1, "137")) {
      assertTrue(contains(body, expected), expected);
    }
    assertTrue(
        host.telemetryBodies.stream()
            .filter(b -> IDENTITY.serviceName().equals(resourceValue(b, "service.name")))
            .noneMatch(b -> contains(b, "docker-event")),
        "nothing of it under the runner's own name");
    assertTrue(
        shippingStreams().get(1).contains("--since"), shippingStreams()::toString);
  }

  /** The node-record streams, without the UDP conntrack sweep's own (qits-3554). */
  private List<List<String>> shippingStreams() {
    return docker.calls("events").stream()
        .filter(c -> !c.contains(UdpConntrackSweep.EVENTS_FORMAT))
        .toList();
  }

  /** The bodies the collector got that hold {@code text}. */
  private List<byte[]> shippedWith(String text) {
    synchronized (host.telemetryBodies) {
      return host.telemetryBodies.stream().filter(b -> contains(b, text)).toList();
    }
  }

  private static boolean contains(byte[] body, String text) {
    return indexOf(body, text.getBytes(java.nio.charset.StandardCharsets.UTF_8), 0) >= 0;
  }

  /**
   * A resource attribute's string value, read off the OTLP protobuf by its shape: the key, then
   * {@code AnyValue} (field 2) holding {@code string_value} (field 1), each with a one-byte length.
   */
  private static String resourceValue(byte[] body, String key) {
    byte[] k = key.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    int at = indexOf(body, k, 0);
    while (at >= 0) {
      int p = at + k.length;
      if (p + 4 <= body.length && body[p] == 0x12 && body[p + 2] == 0x0a) {
        int length = body[p + 3];
        return new String(body, p + 4, length, java.nio.charset.StandardCharsets.UTF_8);
      }
      at = indexOf(body, k, at + 1);
    }
    return null;
  }

  private static int indexOf(byte[] body, byte[] part, int from) {
    outer:
    for (int i = from; i <= body.length - part.length; i++) {
      for (int j = 0; j < part.length; j++) {
        if (body[i + j] != part[j]) {
          continue outer;
        }
      }
      return i;
    }
    return -1;
  }

  // ---- start ------------------------------------------------------------------------------------

  @Test
  void anEstateStartsAnAbsentWorkspaceLeaseUnderItsPolicyWithItsVolumesMadeLabelledFirst()
      throws Exception {
    docker.answerFor("image-inspect", WS_IMAGE, 1, "", "Error: No such image");
    estateThenAck(workspace(L1, H1));
    start();

    awaitTrue(() -> !runsOf(lease(L1)).isEmpty());
    List<String> run = runOf(lease(L1));
    assertEquals(
        List.of(
            "create",
            "--init",
            "--name",
            lease(L1),
            "--network",
            LEASE_NET,
            "--user",
            "1000",
            "--label",
            "qits.system.runner=r1",
            "--label",
            "qits.system.runner.lease=" + L1,
            "--label",
            "qits.system.runner.mounts=" + mounts(work("ws-42")),
            "--label",
            "qits.system.runner.slot-type=WORKSPACE",
            "--label",
            "qits.system.runner.spec-hash=" + H1,
            "--memory",
            "4g",
            "--memory-swap",
            "4g",
            "--pids-limit",
            "512",
            "--cpus",
            "2",
            "--oom-score-adj",
            "800",
            "-v",
            work("ws-42") + ":/workspace",
            "-v",
            DOT_CLAUDE + ":/claude-home",
            "-v",
            M2 + ":/caches/m2",
            "-v",
            PNPM + ":/caches/pnpm",
            "-v",
            NODE_GIT + ":/run/qits-node",
            "-e",
            "CLAUDE_CONFIG_DIR=/claude-home/.claude",
            "-e",
            "QITS_TOKEN=qits_tok_LEASE",
            "-e",
            "TZ=UTC",
            WS_IMAGE),
        run,
        "the lease network (qits-2269), no extra host, no docker socket, --init (qits-1598), no"
            + " restart, no sandbox flags");
    assertTrue(docker.calls("service").isEmpty(), "no qits-private here: no qits-dns asked after");
    assertFalse(
        has(docker.calls(), List.of("network", "connect", PlatformDns.NETWORK, lease(L1))),
        "and never joined to it");
    List<List<String>> calls = docker.calls();
    List<String> pull =
        calls.stream()
            .filter(c -> c.contains("pull") && c.contains(WS_IMAGE))
            .findFirst()
            .orElseThrow(() -> new AssertionError(calls));
    assertEquals("--config", pull.getFirst(), "pulled under the runner's own throwaway login");
    assertTrue(calls.indexOf(pull) < calls.indexOf(run), "pulled before it is run: " + calls);
    assertEquals(
        Map.of("qits.system.runner", TARGET, "qits.system.runner.work-key", "ws-42"),
        docker.volumes().get(work("ws-42")));
    for (String node : List.of(DOT_CLAUDE, M2, PNPM, NODE_GIT)) {
      assertEquals(Map.of("qits.system.runner", TARGET), docker.volumes().get(node), node);
    }
    // FakeDocker's inspect answers nothing unscripted, so the periodic look reads the new container
    // as gone; say it runs, and the next estate holds it for good.
    created(lease(L1));
    docker.answerFor(
        "inspect", lease(L1), 0, "c-" + L1 + "|running|0|" + L1 + "|WORKSPACE|" + H1 + "|"
            + mounts(work("ws-42")) + "\n", "");
    host.send(new Estate(List.of(workspace(L1, H1)), List.of()));
    awaitTrue(() -> runner.session().held().equals(List.of(L1)));
    assertTrue(host.all(Reserve.class).isEmpty(), "the server allocates: no reserve, ever");
  }

  /**
   * qits-2513: the runtime hands the host's first estate to the domain only once the {@code Ack}'s
   * handling has returned, so the estate always meets the {@code Ack}'s slot images. Before it the
   * two ran concurrently, and an estate converged first refused its lease for want of a pinned slot
   * image and reported it FAILED — what qits-2475's re-convergence at the {@code Ack} repaired.
   * Now nothing of the estate is taken when the {@code Ack} begins, the lease is created at the
   * estate's first convergence, and no inventory ever reports it FAILED.
   */
  @Test
  void anEstateRightBehindTheAckMeetsItsSlotImagesAndItsLeaseIsNeverRefused() throws Exception {
    List<Set<String>> imagesAtAck = new java.util.concurrent.CopyOnWriteArrayList<>();
    beforeAck = () -> imagesAtAck.add(domain.currentImages());
    estateThenAck(workspace(L1, H1));
    start();

    awaitTrue(() -> !runsOf(lease(L1)).isEmpty());
    assertEquals(
        List.of(Set.of()), imagesAtAck, "no estate, and no earlier Ack, taken when the Ack began");
    assertEquals(WS_IMAGE, runOf(lease(L1)).getLast(), "created at the estate's first convergence");
    created(lease(L1));
    docker.answerFor(
        "inspect", lease(L1), 0, "c-" + L1 + "|running|0|" + L1 + "|WORKSPACE|" + H1 + "|"
            + mounts(work("ws-42")) + "\n", "");
    Inventory running = awaitInventory(i -> stateOf(i, L1) == LeaseState.RUNNING);
    assertEquals(new LeaseReport(L1, LeaseState.RUNNING, H1, null, null), report(running, L1));
    assertTrue(
        host.all(Inventory.class).stream().noneMatch(i -> stateOf(i, L1) == LeaseState.FAILED),
        () -> "never refused: " + host.all(Inventory.class));
  }

  @Test
  void aDeskLeaseRunsWithInitAndRestartUnlessStopped() throws Exception {
    estateThenAck(desk(L2, H1));
    start();

    awaitTrue(() -> !runsOf(lease(L2)).isEmpty());
    List<String> run = runOf(lease(L2));
    assertEquals(List.of("create", "--init", "--name", lease(L2)), run.subList(0, 4));
    int restart = run.indexOf("--restart");
    assertTrue(restart > 0 && run.get(restart + 1).equals("unless-stopped"), run::toString);
    assertTrue(run.contains(work("desk-" + DESK_ID) + ":/workspace"), run::toString);
    assertTrue(run.contains(DOT_CLAUDE + ":/claude-home"), run::toString);
    assertTrue(run.contains("qits.system.runner.slot-type=DESK"), run::toString);
    assertEquals(LEASE_NET, run.get(run.indexOf("--network") + 1), "the lease network (qits-2269)");
  }

  @Test
  void aRunningLeaseOfTheSameSpecIsLeftAloneAndReportedRunning() throws Exception {
    seen(L1, "running", 0, "WORKSPACE", H1, mounts(work("ws-42")));
    estateThenAck(workspace(L1, H1));
    start();

    Inventory inventory =
        awaitInventory(i -> i.leases().stream().anyMatch(r -> r.leaseId().equals(L1)));
    assertEquals(
        new LeaseReport(L1, LeaseState.RUNNING, H1, null, null), report(inventory, L1));
    awaitTrue(() -> runner.session().held().equals(List.of(L1)));
    for (String verb : List.of("run", "start", "stop", "rm")) {
      assertFalse(touched(verb, lease(L1)), docker.calls()::toString);
    }
  }

  /**
   * qits-1868: the look keeps ticking after the runtime's run returned, so closing the domain
   * meets a docker call in flight. Closing waits for it — an interrupted call would return at once
   * while the process it forked runs on, still writing into the suite's directory — and starts no
   * other.
   */
  @Test
  void closingTheDomainWaitsForTheDockerCallInFlightAndStartsNoOther() throws Exception {
    seen(L1, "running", 0, "WORKSPACE", H1, mounts(work("ws-42")));
    estateThenAck(workspace(L1, H1));
    start();
    awaitInventory(i -> i.leases().stream().anyMatch(r -> r.leaseId().equals(L1)));
    runner.stop(RunnerExit.OK);
    exit.get(30, TimeUnit.SECONDS);
    runner = null;
    // The look's own inspect of the lease hangs, so the next look is inside it when closing comes.
    docker.hang("inspect+" + safe(lease(L1)), 3);
    Thread.sleep(500);
    // Taken before closing: an interrupted call's child is killed but its own child, the script's
    // sleep, is orphaned and leaves the descendants, so asking afterwards would miss it.
    List<ProcessHandle> inFlight = ProcessHandle.current().descendants().toList();
    assertFalse(inFlight.isEmpty(), "a docker call is in flight when closing comes");

    domain.close();
    List<ProcessHandle> alive = inFlight.stream().filter(ProcessHandle::isAlive).toList();
    int calls = docker.calls().size();
    domain = null;

    assertEquals(
        List.of(),
        alive.stream().map(p -> p.info().commandLine().orElse(String.valueOf(p.pid()))).toList(),
        "no docker process outlives the close");
    Thread.sleep(1_000);
    assertEquals(calls, docker.calls().size(), docker.calls()::toString);
  }

  @Test
  void anExitedLeaseIsReportedWithItsExitCodeAndNeverRestarted() throws Exception {
    seen(L1, "exited", 137, "WORKSPACE", H1, mounts(work("ws-42")));
    estateThenAck(workspace(L1, H1));
    start();

    Inventory inventory =
        awaitInventory(
            i -> i.leases().stream().anyMatch(r -> r.state() == LeaseState.EXITED));
    assertEquals(new LeaseReport(L1, LeaseState.EXITED, H1, 137, null), report(inventory, L1));
    assertFalse(touched("start", lease(L1)), "its token may be gone; the owner ends it");
    assertFalse(touched("run", lease(L1)));
  }

  @Test
  void aLeasesOomKillsAreReportedWhileItRunsAndKeptWhenItExits() throws Exception {
    Path tree = Files.createDirectories(dockerDir.resolve("host-cgroup"));
    Files.writeString(tree.resolve("memory.events"), "oom 0\noom_kill 292\n");
    Files.writeString(tree.resolve("memory.max"), "max\n");
    Path vmstat = Files.writeString(dockerDir.resolve("vmstat"), "oom_kill 297\n");
    // FakeDocker's info names no cgroup driver: the scope is found by the search.
    Path scope =
        Files.createDirectories(tree.resolve("system.slice/docker-c-" + L1 + ".scope"));
    Files.writeString(scope.resolve("memory.events"), "oom 1\noom_kill 1\n");
    Files.writeString(scope.resolve("memory.peak"), "1073741824\n");
    cgroups = new CgroupSettings(tree, vmstat);
    seen(L1, "running", 0, "WORKSPACE", H1, mounts(work("ws-42")));
    estateThenAck(workspace(L1, H1));
    start();

    Inventory running = awaitInventory(i -> stateOf(i, L1) == LeaseState.RUNNING);
    assertEquals(
        new LeaseReport(L1, LeaseState.RUNNING, H1, null, null, 1L, 1L, 1L << 30, null),
        report(running, L1));
    assertEquals(new NodeMemory(292L, 297L, null, null, 8L << 30, 1), running.node());

    // The OOM kill ends it: the cgroup goes with the container, docker says OOMKilled.
    Files.writeString(scope.resolve("memory.events"), "oom 1\noom_kill 2\n");
    awaitInventory(i -> leaseOf(i, L1, r -> Long.valueOf(2L).equals(r.oomKills())));
    for (String f : List.of("memory.events", "memory.peak")) {
      Files.delete(scope.resolve(f));
    }
    Files.delete(scope);
    Files.writeString(tree.resolve("memory.events"), "oom 0\noom_kill 294\n");
    docker.answerFor(
        "inspect",
        lease(L1),
        0,
        "c-" + L1 + "|exited|137|" + L1 + "|WORKSPACE|" + H1 + "|" + mounts(work("ws-42"))
            + "|true\n",
        "");
    Inventory exited = awaitInventory(i -> stateOf(i, L1) == LeaseState.EXITED);
    assertEquals(
        new LeaseReport(L1, LeaseState.EXITED, H1, 137, null, 2L, 1L, 1L << 30, true),
        report(exited, L1));
    assertEquals(new NodeMemory(294L, 297L, null, null, 8L << 30, 1), exited.node());
  }

  @Test
  void anUnchangedPeakUnder64MiBSendsNoNewInventory() throws Exception {
    Path tree = Files.createDirectories(dockerDir.resolve("host-cgroup"));
    Path scope =
        Files.createDirectories(tree.resolve("system.slice/docker-c-" + L1 + ".scope"));
    Files.writeString(scope.resolve("memory.events"), "oom 0\noom_kill 0\n");
    Files.writeString(scope.resolve("memory.peak"), "1073741824\n");
    cgroups = new CgroupSettings(tree, dockerDir.resolve("no-vmstat"));
    seen(L1, "running", 0, "WORKSPACE", H1, mounts(work("ws-42")));
    estateThenAck(workspace(L1, H1));
    start();

    awaitInventory(i -> stateOf(i, L1) == LeaseState.RUNNING);
    awaitTrue(() -> runner.session().held().equals(List.of(L1)));
    Thread.sleep(500);
    int before = host.all(Inventory.class).size();
    Files.writeString(scope.resolve("memory.peak"), String.valueOf((1L << 30) + (63L << 20)));
    // Many looks (every 200 ms here), and a growth below the step: no frame for it.
    Thread.sleep(1_500);
    assertEquals(before, host.all(Inventory.class).size(), () -> host.all(Inventory.class).toString());
    Files.writeString(scope.resolve("memory.peak"), String.valueOf((1L << 30) + (64L << 20)));
    long grown = (1L << 30) + (64L << 20);
    awaitInventory(i -> leaseOf(i, L1, r -> Long.valueOf(grown).equals(r.memoryPeakBytes())));
    assertEquals(before + 1, host.all(Inventory.class).size(), "one frame for the step");
  }

  // ---- recreate on a spec hash --------------------------------------------------------------------

  @Test
  void aLeaseOfAnotherSpecHashIsStoppedRemovedAndRunAgainKeepingItsWorkVolume() throws Exception {
    seen(L1, "running", 0, "WORKSPACE", "an-older-hash", mounts(work("ws-42")));
    Map<String, String> labels =
        Map.of("qits.system.runner", TARGET, "qits.system.runner.work-key", "ws-42");
    docker.volume(work("ws-42"), labels);
    estateThenAck(workspace(L1, H1));
    start();

    awaitTrue(() -> !runsOf(lease(L1)).isEmpty());
    List<List<String>> calls = docker.calls().stream().map(FakeDocker::withoutConfig).toList();
    int stop = calls.indexOf(List.of("stop", lease(L1)));
    int removed = calls.indexOf(List.of("rm", "-f", lease(L1)));
    int run = calls.indexOf(runOf(lease(L1)));
    assertTrue(stop >= 0 && removed > stop && run > removed, "stop, rm, run: " + calls);
    assertTrue(runOf(lease(L1)).contains("qits.system.runner.spec-hash=" + H1));
    assertEquals(labels, docker.volumes().get(work("ws-42")), "the volume is the work; it stays");
    assertTrue(
        docker.calls("volume").stream()
            .noneMatch(c -> c.contains("rm") && c.contains(work("ws-42"))),
        calls::toString);
  }

  // ---- remove on ENDED, and on absence ----------------------------------------------------------

  @Test
  void anEndedLeaseIsStoppedAndRemovedItsWorkVolumeKeptAndReportedEnded() throws Exception {
    seen(L1, "running", 0, "WORKSPACE", H1, mounts(work("ws-42")));
    docker.volume(
        work("ws-42"), Map.of("qits.system.runner", TARGET, "qits.system.runner.work-key", "ws-42"));
    estateThenAck(workspace(L1, H1));
    try (LogCapture log = LogCapture.start(SystemRunnerDomain.class)) {
      start();
      awaitTrue(() -> runner.session().held().equals(List.of(L1)));
      // The first estate's own convergence before the ENDED one is sent (qits-3678): the lease is
      // held from the session's start, before the host has even answered the Hello, so without it
      // the ENDED estate can reach the runner ahead of the host's Ack and RUNNING estate — and the
      // newest estate to arrive, the RUNNING one, is the one converged.
      awaitTrue(() -> convergences(log) >= 1);
    }

    // Once removed, docker's inspect of the name answers nothing.
    host.send(
        new Estate(
            List.of(
                new LeaseEntry(L1, SlotType.WORKSPACE, DesiredState.ENDED, null, null, "ws-42", null)),
            List.of()));
    awaitCall(c -> has(c, List.of("rm", "-f", lease(L1))));
    docker.answerFor("inspect", lease(L1), 0, "", "");
    host.send(
        new Estate(
            List.of(
                new LeaseEntry(L1, SlotType.WORKSPACE, DesiredState.ENDED, null, null, "ws-42", null)),
            List.of()));
    Inventory inventory =
        awaitInventory(i -> i.leases().stream().anyMatch(r -> r.state() == LeaseState.ENDED));
    assertEquals(new LeaseReport(L1, LeaseState.ENDED, null, null, null), report(inventory, L1));
    awaitTrue(() -> runner.session().held().isEmpty());
    List<List<String>> calls = docker.calls().stream().map(FakeDocker::withoutConfig).toList();
    assertTrue(calls.indexOf(List.of("stop", lease(L1))) < calls.indexOf(List.of("rm", "-f", lease(L1))));
    assertTrue(docker.volumes().containsKey(work("ws-42")), "kept until a purge names it");
    assertEquals(List.of(work("ws-42")), inventory.volumes());
  }

  @Test
  void aHeldLeaseTheEstateNoLongerListsIsStoppedAndRemovedOnlyAfterAnEstate() throws Exception {
    seen(L1, "running", 0, "WORKSPACE", H1, mounts(work("ws-42")));
    estateThenAck();
    start();

    // FakeDocker records a call before it acts on its state, so the removal is awaited on the state
    // itself, not on the recorded rm.
    awaitTrue(() -> !docker.containers().containsKey(lease(L1)));
    List<List<String>> calls = docker.calls().stream().map(FakeDocker::withoutConfig).toList();
    assertTrue(calls.contains(List.of("rm", "-f", lease(L1))), calls::toString);
    int stop = calls.indexOf(List.of("stop", "c-" + L1));
    assertTrue(
        stop >= 0 && stop < calls.indexOf(List.of("rm", "-f", lease(L1))),
        "stopped before the reconcile: " + calls);
  }

  // ---- a docker that does not answer for one container (qits-4383) ------------------------------

  /**
   * One container docker does not answer for: the node's report still goes out, says of it what was
   * last known, and nothing takes its lease for failed or gone.
   */
  @Test
  void aContainerDockerDoesNotAnswerForNeitherHoldsTheReportUpNorIsTakenForGone()
      throws Exception {
    extraEnv.put(IDENTITY.env(RunnerSettings.DOCKER_TIMEOUT), "2");
    seen(L1, "running", 0, "WORKSPACE", H1, mounts(work("ws-42")));
    seen(L2, "running", 0, "WORKSPACE", H1, mounts(work("ws-2")));
    LeaseEntry one = workspace(L1, H1);
    LeaseEntry two = workspace(L2, H1, "ws-2", WS_IMAGE);
    estateThenAck(one, two);
    start();
    awaitTrue(() -> runner.session().held().size() == 2);

    docker.hang("inspect+" + safe(lease(L1)), 3);
    seen(L2, "exited", 3, "WORKSPACE", H1, mounts(work("ws-2")));
    int before = host.all(Inventory.class).size();
    try (LogCapture log = LogCapture.start(LeaseLauncher.class)) {
      host.send(new Estate(List.of(one, two), List.of()));
      awaitInventory(i -> stateOf(i, L2) == LeaseState.EXITED);
      awaitTrue(() -> log.lines().stream().anyMatch(l -> l.contains("as running, as last seen")));
    }
    int converged = host.all(Inventory.class).size();
    awaitTrue(() -> host.all(Inventory.class).size() > converged);
    assertTrue(
        host.all(Inventory.class).stream().skip(before)
            .allMatch(i -> stateOf(i, L1) == LeaseState.RUNNING),
        () -> host.all(Inventory.class).toString());
    assertEquals(List.of(L1), runner.session().held());

    // it is not removed when the estate does not list it any more
    int unlisted = host.all(Inventory.class).size();
    host.send(new Estate(List.of(), List.of()));
    awaitTrue(() -> host.all(Inventory.class).size() > unlisted);
    assertTrue(
        host.all(Inventory.class).stream().allMatch(
            i -> i.leases().stream().noneMatch(
                r -> r.leaseId().equals(L1) && r.state() != LeaseState.RUNNING)),
        () -> host.all(Inventory.class).toString());
    assertFalse(touched("rm", lease(L1)), docker.calls()::toString);

    // its end is asked for: it goes without that answer, and is not reported ended before
    Estate ends =
        new Estate(
            List.of(
                new LeaseEntry(
                    L1, SlotType.WORKSPACE, DesiredState.ENDED, null, null, "ws-42", null)),
            List.of());
    docker.answerFor("rm", lease(L1), 1, "", NO_DOCKER);
    try (LogCapture log = LogCapture.start(LeaseLauncher.class)) {
      host.send(ends);
      awaitTrue(() -> log.lines().stream().anyMatch(l -> l.contains("tries lease " + L1)));
    }
    assertTrue(
        host.all(Inventory.class).stream().noneMatch(i -> stateOf(i, L1) == LeaseState.ENDED));
    for (String e : List.of("code", "out", "err")) {
      Files.delete(dockerDir.resolve("answers/rm+" + safe(lease(L1)) + "." + e));
    }
    host.send(ends);
    awaitTrue(() -> !docker.containers().containsKey(lease(L1)));
    awaitInventory(i -> stateOf(i, L1) == LeaseState.ENDED);
  }

  /** After a restart of the runner nothing is known of it but what {@code docker ps} says. */
  @Test
  void aContainerNeverReadIsReportedAsDockerListsIt() throws Exception {
    extraEnv.put(IDENTITY.env(RunnerSettings.DOCKER_TIMEOUT), "2");
    seen(L1, "running", 0, "WORKSPACE", H1, mounts(work("ws-42")));
    docker.answerFor(
        "ps",
        "{{.ID}}|{{.State}}|{{.Label \"qits.system.runner.lease\"}}",
        0,
        lease(L1) + "|running|" + L1 + "\n",
        "");
    docker.hang("inspect+" + safe(lease(L1)), 3);
    estateThenAck(workspace(L1, H1));
    start();

    awaitTrue(() -> !host.all(Inventory.class).isEmpty());
    awaitTrue(() -> host.all(Inventory.class).size() >= 2);
    assertTrue(
        host.all(Inventory.class).stream().allMatch(
            i -> report(i, L1).equals(new LeaseReport(L1, LeaseState.RUNNING, null, null, null))),
        () -> host.all(Inventory.class).toString());
    awaitTrue(() -> runner.session().held().equals(List.of(L1)));
    for (String verb : List.of("create", "stop", "rm")) {
      assertFalse(touched(verb, lease(L1)), docker.calls()::toString);
    }
  }

  private static final String NO_DOCKER =
      "Cannot connect to the Docker daemon at unix:///var/run/docker.sock.";

  private void neverFailedNorExited() {
    assertTrue(
        host.all(Inventory.class).stream()
            .noneMatch(
                i -> stateOf(i, L1) == LeaseState.FAILED || stateOf(i, L1) == LeaseState.EXITED),
        () -> host.all(Inventory.class).toString());
  }

  private void neverFailedNorRemoved() {
    neverFailedNorExited();
    assertTrue(docker.containers().containsKey(lease(L1)));
    assertFalse(touched("rm", lease(L1)), docker.calls()::toString);
  }

  /** The runner restarts while docker answers nothing, then docker recovers. */
  @Test
  void aRestartWhileDockerAnswersNothingFailsNoRunningLease() throws Exception {
    seen(L1, "running", 0, "WORKSPACE", H1, mounts(work("ws-42")));
    docker.answer("ps", 1, "", NO_DOCKER);
    docker.answerFor("inspect", lease(L1), 1, "", NO_DOCKER);
    estateThenAck(workspace(L1, H1));
    try (LogCapture log = LogCapture.start(LeaseLauncher.class)) {
      start();
      awaitTrue(() -> log.lines().stream().anyMatch(l -> l.contains("tries lease " + L1)));
    }
    seen(L1, "running", 0, "WORKSPACE", H1, mounts(work("ws-42")));
    for (String e : List.of("code", "out", "err")) {
      Files.deleteIfExists(dockerDir.resolve("answers/ps." + e));
    }
    awaitInventory(i -> stateOf(i, L1) == LeaseState.RUNNING);
    host.send(new Estate(List.of(workspace(L1, H1)), List.of()));
    awaitTrue(() -> runner.session().held().equals(List.of(L1)));
    neverFailedNorRemoved();
  }

  /** Last read as created; now {@code docker ps} says running, and the inspect hangs. */
  @Test
  void aContainerDockerListsAsRunningIsNotFailedBecauseItWasLastReadAsCreated() throws Exception {
    extraEnv.put(IDENTITY.env(RunnerSettings.DOCKER_TIMEOUT), "1");
    seen(L1, "created", 0, "WORKSPACE", H1, mounts(work("ws-42")));
    estateThenAck(workspace(L1, H1));
    start();
    awaitInventory(i -> stateOf(i, L1) == LeaseState.STARTING);
    docker.hang("inspect+" + safe(lease(L1)), 3);
    docker.answerFor("ps", "{{.ID}}|{{.State}}|{{.Label \"qits.system.runner.lease\"}}", 0,
        lease(L1) + "|running|" + L1 + "\n", "");
    awaitInventory(i -> stateOf(i, L1) == LeaseState.RUNNING);
    try (LogCapture log = LogCapture.start(LeaseLauncher.class)) {
      host.send(new Estate(List.of(workspace(L1, H1)), List.of()));
      awaitTrue(() -> log.lines().stream().anyMatch(l -> l.contains("as running, as last seen")));
    }
    neverFailedNorRemoved();
  }

  /** The spec changed, and docker does not say whether the volume it needs is there. */
  @Test
  void aSilentVolumeInspectLeavesARunningLeaseAlone() throws Exception {
    extraEnv.put(IDENTITY.env(ExternalVolumes.CREDENTIAL_VOLUME), "ext-dot-claude");
    docker.answerFor("volume-inspect", "ext-dot-claude", 1, "", NO_DOCKER);
    seen(L1, "running", 0, "WORKSPACE", "an-older-hash", mounts(work("ws-42")));
    estateThenAck(workspace(L1, H1));
    try (LogCapture log = LogCapture.start(LeaseLauncher.class)) {
      start();
      awaitTrue(() -> log.lines().stream().anyMatch(l -> l.contains("tries lease " + L1)));
      host.send(new Estate(List.of(workspace(L1, H1)), List.of()));
      awaitTrue(() -> log.lines().stream().filter(l -> l.contains("tries lease")).count() >= 2);
    }
    awaitInventory(i -> stateOf(i, L1) == LeaseState.RUNNING);
    assertEquals(List.of(L1), runner.session().held(), "it runs, so it keeps its slot");
    assertFalse(touched("stop", lease(L1)), docker.calls()::toString);
    neverFailedNorRemoved();
  }

  /** Stopped to be replaced, and docker does not say that it is removed: the lease goes on. */
  @Test
  void aSilentRemovalOfAReplacedContainerIsNeitherAFailureNorTheLeasesExit() throws Exception {
    extraEnv.put(IDENTITY.env(RunnerSettings.DOCKER_TIMEOUT), "2");
    seen(L1, "running", 0, "WORKSPACE", "an-older-hash", mounts(work("ws-42")));
    docker.hang("rm+" + safe(lease(L1)), 4);
    docker.answerFor("rm", lease(L1), 0, "", "");
    estateThenAck(workspace(L1, H1));
    start();
    awaitCall(c -> has(c, List.of("rm", "-f", lease(L1))));
    seen(L1, "exited", 143, "WORKSPACE", "an-older-hash", mounts(work("ws-42")));
    Inventory waits =
        awaitInventory(i -> leaseOf(i, L1, r -> r.state() == LeaseState.STARTING));
    assertTrue(
        report(waits, L1).detail().contains("docker rm did not answer within 2s"),
        waits::toString);
    assertTrue(runsOf(lease(L1)).isEmpty());

    docker.hang("rm+" + safe(lease(L1)), 0);
    host.send(new Estate(List.of(workspace(L1, H1)), List.of()));
    awaitTrue(() -> !runsOf(lease(L1)).isEmpty());
    assertTrue(
        host.all(Inventory.class).stream().noneMatch(
            i -> stateOf(i, L1) == LeaseState.FAILED || stateOf(i, L1) == LeaseState.EXITED),
        () -> host.all(Inventory.class).toString());
  }

  /** Docker made it after the deadline: joined and started, not made once more. */
  @Test
  void aContainerMadeAfterTheDeadlineIsStartedAndNotMadeAgain() throws Exception {
    extraEnv.put(IDENTITY.env(RunnerSettings.DOCKER_TIMEOUT), "2");
    docker.hang("create+" + safe(WS_IMAGE), 4);
    docker.answerFor("create", WS_IMAGE, 0, "", "");
    estateThenAck(workspace(L1, H1));
    start();
    Inventory waits =
        awaitInventory(i -> leaseOf(i, L1, r -> r.detail() != null));
    assertEquals(LeaseState.STARTING, stateOf(waits, L1));
    assertTrue(report(waits, L1).detail().contains("docker create"), waits::toString);
    assertFalse(touched("rm", lease(L1)), "it may be there in a moment");

    // still being made: its name is taken, which is no refusal either
    docker.hang("create+" + safe(WS_IMAGE), 0);
    docker.answerFor("create", WS_IMAGE, 1, "",
        "Error response from daemon: Conflict. The container name \"/" + lease(L1)
            + "\" is already in use by container \"c1\".");
    host.send(new Estate(List.of(workspace(L1, H1)), List.of()));
    awaitInventory(i -> leaseOf(i, L1, r -> String.valueOf(r.detail()).contains("in use")));

    seen(L1, "created", 0, "WORKSPACE", H1, mounts(work("ws-42")));
    host.send(new Estate(List.of(workspace(L1, H1)), List.of()));
    awaitCall(c -> has(c, List.of("start", lease(L1))));
    assertEquals(2, runsOf(lease(L1)).size(), docker.calls()::toString);
    neverFailedNorRemoved();
  }

  /** A lease docker never makes does not wait for ever. */
  @Test
  void aLeaseDockerDoesNotMakeForHalfAnHourFails() throws Exception {
    docker.answerFor("create", WS_IMAGE, 1, "", NO_DOCKER);
    estateThenAck(workspace(L1, H1));
    start();
    awaitInventory(i -> leaseOf(i, L1, r -> r.detail() != null));
    clock.advance(LeaseLauncher.SILENT_MAX.minusMinutes(1));
    int calls = runsOf(lease(L1)).size();
    host.send(new Estate(List.of(workspace(L1, H1)), List.of()));
    awaitTrue(() -> runsOf(lease(L1)).size() > calls);
    assertTrue(
        host.all(Inventory.class).stream().noneMatch(i -> stateOf(i, L1) == LeaseState.FAILED));
    clock.advance(Duration.ofMinutes(2));
    host.send(new Estate(List.of(workspace(L1, H1)), List.of()));
    Inventory failed = awaitInventory(i -> stateOf(i, L1) == LeaseState.FAILED);
    assertTrue(report(failed, L1).detail().contains("within 30 min"), failed::toString);
  }

  /** What the runner before this one made and never started is made again, after a while. */
  @Test
  void aContainerAnotherRunnerMadeAndNeverStartedIsMadeAgain() throws Exception {
    seen(L1, "created", 0, "WORKSPACE", H1, mounts(work("ws-42")));
    estateThenAck(workspace(L1, H1));
    start();
    awaitInventory(i -> leaseOf(i, L1, r -> r.detail() != null));
    assertFalse(touched("rm", lease(L1)), "the other runner may just be starting it");
    clock.advance(Duration.ofSeconds(11));
    host.send(new Estate(List.of(workspace(L1, H1)), List.of()));
    awaitTrue(() -> !runsOf(lease(L1)).isEmpty());
    List<List<String>> calls = docker.calls().stream().map(FakeDocker::withoutConfig).toList();
    assertTrue(
        calls.indexOf(List.of("rm", "-f", lease(L1))) < calls.indexOf(runOf(lease(L1))),
        calls::toString);
  }

  /** The end of an image build is final to its owner, so it is told with the digest or later. */
  @Test
  void aFinishedImageBuildIsNotReportedBeforeDockerGaveItsDigest() throws Exception {
    String digest = "sha256:" + "a".repeat(64);
    seen(L1, "exited", 0, "IMAGE_BUILD", H1, noVolumeMounts());
    docker.answerFor("logs", lease(L1), 1, "", NO_DOCKER);
    docker.answerFor("logs", "c-" + L1, 1, "", NO_DOCKER);
    estateThenAck(imageBuild(L1, H1));
    start();
    awaitInventory(i -> stateOf(i, L1) == LeaseState.RUNNING);
    docker.answerFor("logs", "c-" + L1, 0, SystemRunnerProtocol.IMAGE_DIGEST_PREFIX + digest, "");
    Inventory ended = awaitInventory(i -> stateOf(i, L1) == LeaseState.EXITED);
    assertEquals(digest, report(ended, L1).digest());
    assertTrue(
        host.all(Inventory.class).stream()
            .allMatch(
                i ->
                    stateOf(i, L1) != LeaseState.EXITED
                        || digest.equals(report(i, L1).digest())));
  }

  /** Neither a failure nor an exit, and why it waits: what docker's words here must read as. */
  private Inventory waits(String words) throws Exception {
    Inventory waits =
        awaitInventory(i -> leaseOf(i, L1, r -> String.valueOf(r.detail()).contains(words)));
    assertEquals(LeaseState.STARTING, stateOf(waits, L1), waits::toString);
    neverFailedNorExited();
    return waits;
  }

  /** It never ran, and docker reports it as {@code removing} with exit code 0 meanwhile. */
  @Test
  void aNeverStartedContainerWhoseRemovalIsSlowIsNotReportedAsExited() throws Exception {
    extraEnv.put(IDENTITY.env(RunnerSettings.DOCKER_TIMEOUT), "2");
    seen(L1, "created", 0, "WORKSPACE", H1, mounts(work("ws-42")));
    docker.answerFor("rm", lease(L1), 0, "", "");
    docker.hang("rm+" + safe(lease(L1)), 4);
    estateThenAck(workspace(L1, H1));
    start();
    awaitInventory(i -> leaseOf(i, L1, r -> r.detail() != null));
    clock.advance(Duration.ofSeconds(11));
    host.send(new Estate(List.of(workspace(L1, H1)), List.of()));
    awaitCall(c -> has(c, List.of("rm", "-f", lease(L1))));
    seen(L1, "removing", 0, "WORKSPACE", H1, mounts(work("ws-42")));
    waits("docker rm did not answer within 2s");

    // the next pass finds it so, and keeps the reason
    docker.hang("rm+" + safe(lease(L1)), 0);
    docker.answerFor("rm", lease(L1), 1, "",
        "Error response from daemon: removal of container c1 is already in progress");
    host.send(new Estate(List.of(workspace(L1, H1)), List.of()));
    waits("already in progress");
    assertTrue(runsOf(lease(L1)).isEmpty());

    docker.answerFor("rm", lease(L1), 0, "", "");
    host.send(new Estate(List.of(workspace(L1, H1)), List.of()));
    awaitTrue(() -> !runsOf(lease(L1)).isEmpty());
    neverFailedNorExited();
  }

  /** What docker could not remove is no finished build, and does not wait for ever either. */
  @Test
  void aDeadContainerIsNoFinishedBuildAndFailsTheLeaseOnlyAfterHalfAnHour() throws Exception {
    seen(L1, "dead", 0, "IMAGE_BUILD", H1, noVolumeMounts());
    docker.answerFor("rm", lease(L1), 1, "",
        "Error response from daemon: unable to remove filesystem: device or resource busy");
    estateThenAck(imageBuild(L1, H1));
    start();
    waits("resource busy");
    clock.advance(LeaseLauncher.SILENT_MAX.plusMinutes(1));
    host.send(new Estate(List.of(imageBuild(L1, H1)), List.of()));
    awaitInventory(i -> stateOf(i, L1) == LeaseState.FAILED);
    assertTrue(
        host.all(Inventory.class).stream().noneMatch(i -> stateOf(i, L1) == LeaseState.EXITED));
  }

  /** Docker gave up waiting for its own parts, or the container went before its start. */
  @Test
  void aStartAnOverloadedDockerGaveUpOnIsTriedAgain() throws Exception {
    docker.answerFor("start", lease(L1), 1, "",
        "Error response from daemon: failed to create task for container: failed to create shim"
            + " task: context deadline exceeded: unknown\nfailed to start containers: x");
    estateThenAck(workspace(L1, H1));
    start();
    waits("deadline exceeded");
    docker.answerFor("start", lease(L1), 1, "",
        "Error response from daemon: container is marked for removal and cannot be started");
    host.send(new Estate(List.of(workspace(L1, H1)), List.of()));
    waits("marked for removal");
    docker.answerFor("start", lease(L1), 0, "", "");
    int made = runsOf(lease(L1)).size();
    host.send(new Estate(List.of(workspace(L1, H1)), List.of()));
    awaitTrue(() -> runsOf(lease(L1)).size() > made);
    neverFailedNorExited();
  }

  /** Whatever docker's words are: it runs, so its lease is not failed, however long it takes. */
  @Test
  void aRunningContainerDockerCannotRemoveIsNeverFailed() throws Exception {
    seen(L1, "running", 0, "WORKSPACE", "an-older-hash", mounts(work("ws-42")));
    docker.answerFor("stop", lease(L1), 1, "", "Error response from daemon: cannot stop container");
    docker.answerFor("rm", lease(L1), 1, "",
        "Error response from daemon: cannot remove container \"x\": permission denied");
    estateThenAck(workspace(L1, H1));
    try (LogCapture log = LogCapture.start(LeaseLauncher.class)) {
      start();
      awaitTrue(() -> log.lines().stream().anyMatch(l -> l.contains("tries lease " + L1)));
      clock.advance(LeaseLauncher.SILENT_MAX.plusMinutes(1));
      host.send(new Estate(List.of(workspace(L1, H1)), List.of()));
      awaitTrue(() -> log.lines().stream().filter(l -> l.contains("tries lease")).count() >= 2);
    }
    awaitInventory(i -> stateOf(i, L1) == LeaseState.RUNNING);
    neverFailedNorExited();
    assertTrue(docker.containers().containsKey(lease(L1)));
  }

  /** Docker went during a pull: tried again, and the pulls in between do not start the 30 min anew. */
  @Test
  void aPullThatLostDockerIsTriedAgainForHalfAnHour() throws Exception {
    missing(WS_NEXT);
    docker.answerFor("pull", WS_NEXT, 1, "", NO_DOCKER);
    LeaseEntry entry = workspace(L1, H1, "ws-42", WS_NEXT);
    estateThenAck(entry);
    start();
    waits("Cannot connect to the Docker daemon");

    docker.hang("pull+" + safe(WS_NEXT), 2);
    clock.advance(LeaseLauncher.SILENT_MAX.minusMinutes(10));
    host.send(new Estate(List.of(entry), List.of()));
    awaitTrue(() -> pullsOf(WS_NEXT) == 2);
    awaitInventory(i -> leaseOf(i, L1, r -> String.valueOf(r.detail()).startsWith("pulling ")));
    neverFailedNorExited();
    clock.advance(Duration.ofMinutes(11));
    Inventory failed = awaitInventory(i -> stateOf(i, L1) == LeaseState.FAILED);
    assertTrue(report(failed, L1).detail().contains("within 30 min"), failed::toString);
  }

  /** Two finished builds, the log of one unreadable: whichever docker lists first. */
  @Test
  void aBuildWhoseLogDockerDoesNotGiveHoldsUpNoOtherAndFailsAfterHalfAnHour() throws Exception {
    String digest = "sha256:" + "a".repeat(64);
    String other = "6ca0e7e9-7dd8-4128-bbdd-58aa40d9b397";
    // one that cannot be read on either side of the one that can
    for (String id : List.of(L1, L2, other)) {
      seen(id, "exited", 0, "IMAGE_BUILD", H1, noVolumeMounts());
      docker.answerFor("logs", "c-" + id, 1, "", NO_DOCKER);
    }
    docker.answerFor(
        "logs", "c-" + other, 0, SystemRunnerProtocol.IMAGE_DIGEST_PREFIX + digest, "");
    Estate estate =
        new Estate(
            List.of(imageBuild(L1, H1), imageBuild(L2, H1), imageBuild(other, H1)), List.of());
    estateThenAck(imageBuild(L1, H1), imageBuild(L2, H1), imageBuild(other, H1));
    start();
    awaitInventory(i -> stateOf(i, other) == LeaseState.EXITED);
    awaitTrue(() -> docker.calls("logs").stream().anyMatch(c -> c.contains("c-" + L1))
        && docker.calls("logs").stream().anyMatch(c -> c.contains("c-" + L2)));
    host.send(estate);
    neverFailedNorExited();

    clock.advance(LeaseLauncher.SILENT_MAX.plusMinutes(1));
    host.send(estate);
    Inventory failed =
        awaitInventory(
            i -> stateOf(i, L1) == LeaseState.FAILED && stateOf(i, L2) == LeaseState.FAILED);
    assertTrue(report(failed, L1).detail().contains("digest"), failed::toString);
    assertNull(report(failed, L1).exitCode());
    assertEquals(LeaseState.EXITED, stateOf(failed, other));
    assertTrue(
        host.all(Inventory.class).stream().noneMatch(i -> stateOf(i, L1) == LeaseState.EXITED));
  }

  /** A pushed image has a digest; a check and an export have none, and end without one. */
  @Test
  void aPushWithoutADigestIsNoBuiltImageButABuildThatPushesNothingEnds() throws Exception {
    LeaseEntry push = imageBuild(L1, H1);
    LeaseEntry check =
        new LeaseEntry(
            L2, SlotType.IMAGE_BUILD, DesiredState.RUNNING, push.spec(), H1, null, null, 0, null,
            null, push.repository(),
            new ImageBuild(
                null, ".", "docker", "Dockerfile", "check", null, false, null, Map.of()));
    for (String id : List.of(L1, L2)) {
      seen(id, "exited", 0, "IMAGE_BUILD", H1, noVolumeMounts());
      docker.answerFor("logs", "c-" + id, 0, "#9 DONE 1.2s\n", "");
    }
    estateThenAck(push, check);
    start();
    Inventory ended = awaitInventory(i -> stateOf(i, L2) == LeaseState.EXITED);
    assertEquals(0, report(ended, L2).exitCode());
    neverFailedNorExited();
    clock.advance(LeaseLauncher.SILENT_MAX.plusMinutes(1));
    awaitInventory(i -> stateOf(i, L1) == LeaseState.FAILED);
  }

  /** Granted another memory while docker was still making it. */
  @Test
  void aContainerStartedLateHasTheMemoryGrantedMeanwhile() throws Exception {
    docker.answer("create", 1, "", NO_DOCKER);
    estateThenAck(pipeline(L1, H1, "1g"));
    start();
    waits("Cannot connect");
    docker.container(lease(L1), Map.of("qits.system.runner", TARGET, "qits.system.runner.lease", L1));
    docker.answerFor(
        "inspect",
        lease(L1),
        0,
        "c-" + L1 + "|created|0|" + L1 + "|RELEASE|" + H1 + "|" + releaseMounts(work(RR))
            + "|false|null|0|" + LEASE_NET + " |1073741824\n",
        "");
    host.send(new Estate(List.of(pipeline(L1, H1, "2048m")), List.of()));
    List<String> update =
        List.of("update", "--memory", "2147483648", "--memory-swap", "4294967296", lease(L1));
    awaitCall(c -> has(c, update));
    assertTrue(
        docker.calls().indexOf(List.of("start", lease(L1))) < docker.calls().indexOf(update),
        docker.calls()::toString);
  }

  /** No plain volume for a request while docker does not say whether a preparer ran here. */
  @Test
  void aRequestsVolumeIsNotMadePlainWhileDockerDoesNotSay() throws Exception {
    docker.answerFor("volume-inspect", RELEASE_WORK, 1, "", NO_DOCKER);
    estateThenAck(release(L1, H1));
    start();
    Inventory waits = awaitInventory(i -> leaseOf(i, L1, r -> r.detail() != null));
    assertEquals(LeaseState.STARTING, stateOf(waits, L1));
    assertFalse(docker.volumes().containsKey(work(RR)), docker.volumes()::toString);
  }

  /** A helper another thread runs is left alone; what one left goes after a while. */
  @Test
  void aContainerOfTheRunnersThatBelongsToNoLeaseIsRemovedOnlyAfterAWhile() throws Exception {
    String helper = "qits-system-runner-udp-conntrack-r1-7";
    docker.container(helper, Map.of("qits.system.runner", TARGET));
    seen(L1, "running", 0, "WORKSPACE", H1, mounts(work("ws-42")));
    estateThenAck();
    start();
    awaitTrue(() -> !docker.containers().containsKey(lease(L1)));
    int before = host.all(Inventory.class).size();
    host.send(new Estate(List.of(), List.of()));
    awaitTrue(() -> host.all(Inventory.class).size() > before);
    assertTrue(docker.containers().containsKey(helper), "it may be at work");

    clock.advance(SystemRunnerDomain.STRAY_AFTER.plusSeconds(1));
    host.send(new Estate(List.of(), List.of()));
    awaitTrue(() -> !docker.containers().containsKey(helper));
  }

  // ---- adopt ------------------------------------------------------------------------------------

  @Test
  void anAdoptingLeaseRemovesTheRetiredContainerAndMountsItsVolumeAsTheWorkVolume()
      throws Exception {
    docker.container(OLD_WS, Map.of("qits.workspaces.runner", "0f0e0d0c-old"));
    docker.answerFor("inspect", OLD_WS, 0, "old-container-id\n", "");
    docker.volume(OLD_WS, Map.of("qits.workspaces.runner", "0f0e0d0c-old"));
    docker.answerFor("volume-inspect", OLD_WS, 0, OLD_WS + "\n", "");
    LeaseEntry adopting =
        new LeaseEntry(
            L1,
            SlotType.WORKSPACE,
            DesiredState.RUNNING,
            spec(WS_IMAGE, env()),
            H1,
            "ws-42",
            new Adopt(OLD_WS, OLD_WS));
    estateThenAck(adopting);
    start();

    awaitTrue(() -> !runsOf(lease(L1)).isEmpty());
    List<List<String>> calls = docker.calls().stream().map(FakeDocker::withoutConfig).toList();
    int stop = calls.indexOf(List.of("stop", OLD_WS));
    int rm = calls.indexOf(List.of("rm", "-f", OLD_WS));
    int run = calls.indexOf(runOf(lease(L1)));
    assertTrue(stop >= 0 && rm > stop && run > rm, "stop, rm the retired container, run: " + calls);
    List<String> argv = runOf(lease(L1));
    assertTrue(argv.contains(OLD_WS + ":/workspace"), argv::toString);
    assertTrue(argv.contains("qits.system.runner.mounts=" + mounts(OLD_WS)), argv::toString);
    assertFalse(docker.volumes().containsKey(work("ws-42")), "no work volume of its own");
    assertEquals(
        Map.of("qits.workspaces.runner", "0f0e0d0c-old"),
        docker.volumes().get(OLD_WS),
        "the adopted volume is mounted, never created, relabelled or removed");
    assertFalse(docker.containers().containsKey(OLD_WS));
  }

  @Test
  void anAdoptOfANameOutsideTheRetiredRunnersPatternsFailsTheLeaseAndTouchesNothing()
      throws Exception {
    docker.container("postgres", Map.of());
    LeaseEntry adopting =
        new LeaseEntry(
            L1,
            SlotType.WORKSPACE,
            DesiredState.RUNNING,
            spec(WS_IMAGE, env()),
            H1,
            "ws-42",
            new Adopt("postgres", "pgdata"));
    estateThenAck(adopting);
    start();

    Inventory inventory =
        awaitInventory(i -> i.leases().stream().anyMatch(r -> r.state() == LeaseState.FAILED));
    assertEquals(
        new LeaseReport(L1, LeaseState.FAILED, null, null, "adopt name not allowed"),
        report(inventory, L1));
    assertTrue(docker.containers().containsKey("postgres"));
    assertFalse(touched("stop", "postgres") || touched("rm", "postgres"), docker.calls()::toString);
    assertTrue(runsOf(lease(L1)).isEmpty());
  }

  // ---- refusals ---------------------------------------------------------------------------------

  @Test
  void anImageBuildLeaseStartsTheBuildPlaneThenRunsSandboxedOnBothNetworksWithNoNodeVolume()
      throws Exception {
    docker.answerFor("network-inspect", BUILD_NET, 1, "", "Error: No such network: " + BUILD_NET);
    docker.answerFor("inspect", BUILDER, 1, "", "Error: No such object: " + BUILDER);
    estateThenAck(imageBuild(L1, H1));
    start();

    awaitTrue(() -> !runsOf(lease(L1)).isEmpty());
    awaitCall(calls -> has(calls, List.of("network", "connect", BUILD_NET, lease(L1))));
    List<String> run = runOf(lease(L1));
    assertEquals(List.of("create", "--init", "--name", lease(L1)), run.subList(0, 4));
    assertEquals(LEASE_NET, run.get(run.indexOf("--network") + 1));
    assertTrue(run.contains("--security-opt=no-new-privileges"), run::toString);
    assertTrue(run.contains("--cap-drop=ALL"), run::toString);
    assertFalse(run.contains("--restart"), "restart: no");
    assertTrue(run.contains("BUILDKIT_HOST=tcp://" + BUILDER + ":1234"), run::toString);
    assertTrue(run.contains("qits.system.runner.slot-type=IMAGE_BUILD"), run::toString);
    assertTrue(
        run.stream().noneMatch(e -> e.contains(":/cache") || e.contains("-ci-")),
        "no cache, and no removed CI cache (qits-4010): " + run);
    for (String never : List.of(DOT_CLAUDE, M2, PNPM, "/claude-home", ":/workspace")) {
      assertTrue(run.stream().noneMatch(e -> e.contains(never)), never + " in " + run);
    }
    assertFalse(run.contains("CLAUDE_CONFIG_DIR=/claude-home/.claude"));
    for (String cache : List.of(CI_GIT, CI_DAEMON, CI_M2, CI_PNPM, CI_GOMOD)) {
      assertFalse(docker.volumes().containsKey(cache), cache + " made");
    }
    List<List<String>> calls = docker.calls();
    List<String> builder =
        calls.stream()
            .filter(c -> c.size() > 4 && c.get(0).equals("run") && c.contains(BUILDER))
            .findFirst()
            .orElseThrow(() -> new AssertionError(calls));
    assertTrue(calls.indexOf(builder) < calls.indexOf(run), "the builder first: " + calls);
    assertTrue(builder.contains("--privileged"));
    assertTrue(builder.contains(BUILD_NET));
    assertTrue(
        calls.stream().flatMap(List::stream).noneMatch(e -> e.startsWith("qits-buildkitd")),
        "never the platform builder");
    created(lease(L1));
    docker.answerFor(
        "inspect",
        lease(L1),
        0,
        "c-" + L1 + "|running|0|" + L1 + "|IMAGE_BUILD|" + H1 + "|" + noVolumeMounts() + "\n",
        "");
    host.send(new Estate(List.of(imageBuild(L1, H1)), List.of()));
    Inventory inventory =
        awaitInventory(i -> i.leases().stream().anyMatch(r -> r.state() == LeaseState.RUNNING));
    assertEquals(LeaseState.RUNNING, report(inventory, L1).state());
    awaitTrue(() -> runner.session().held().equals(List.of(L1)));
    assertEquals(1, runsOf(lease(L1)).size(), "the same spec and mounts: left alone");
  }

  /**
   * qits-3419, qits-4010: with the node mirror's artifacts option on, an image build lease mounts
   * and makes no cache, and the runner removes every volume of the removed CI slot type, keeping
   * one that a container still uses (docker refuses its rm) and asking again at a later look.
   */
  @Test
  void withTheArtifactsMirrorOnTheRemovedCiCachesAreRemovedWhenUnused()
      throws Exception {
    NodeMirror artifacts =
        new NodeMirror(
            false,
            true,
            false,
            REGISTRY + "qits-mirror-node:2026.1207.1",
            "node-mirror-client",
            "s3cr3t",
            "https://idp.qits.example.eu/idp/token",
            null,
            null,
            null,
            "https://registry.qits.example.eu",
            "https://mirror.qits.example.eu",
            null);
    SystemRunnerAck withArtifacts =
        new SystemRunnerAck(ACK.slotImages(), ACK.probeImage(), ACK.registryMirrors(), artifacts);
    for (String cache : List.of(CI_GIT, CI_M2, CI_PNPM, CI_DAEMON, CI_GOMOD)) {
      docker.volume(cache, Map.of("qits.system.runner", TARGET));
    }
    docker.answerFor(
        "volume-rm",
        CI_M2,
        1,
        "",
        "Error response from daemon: remove " + CI_M2 + ": volume is in use - [c1]");
    docker.answerFor("network-inspect", BUILD_NET, 1, "", "Error: No such network: " + BUILD_NET);
    docker.answerFor("inspect", BUILDER, 1, "", "Error: No such object: " + BUILDER);
    docker.answerFor("network-inspect", LEASE_NET, 0, "172.30.0.1 \n", "");
    host.script =
        (h, message) -> {
          if (message instanceof Hello) {
            h.send(new Ack(IDENTITY.capabilityVersion(), 2, null, withArtifacts.extensions()));
            h.send(new Estate(List.of(imageBuild(L1, H1)), List.of()));
          }
        };
    start();

    awaitTrue(() -> !runsOf(lease(L1)).isEmpty());
    List<String> run = runOf(lease(L1));
    for (String never : List.of(CI_GIT, CI_DAEMON, CI_M2, CI_PNPM, CI_GOMOD)) {
      assertTrue(run.stream().noneMatch(e -> e.contains(never)), never + " in " + run);
    }
    assertTrue(
        run.contains("qits.system.runner.mounts=" + noVolumeMounts()),
        "the mounts hash of a lease without volumes is unchanged: " + run);
    awaitTrue(
        () ->
            List.of(CI_GIT, CI_PNPM, CI_DAEMON, CI_GOMOD).stream()
                .noneMatch(docker.volumes()::containsKey));
    assertTrue(docker.volumes().containsKey(CI_M2), "in use: kept");
    assertTrue(
        docker.calls().stream()
            .noneMatch(c -> c.size() > 1 && c.get(0).equals("volume") && c.contains("-f")),
        "never forced: " + docker.calls());
    awaitTrue(
        () ->
            docker.calls().stream().filter(c -> c.equals(List.of("volume", "rm", CI_M2))).count()
                >= 2);
  }

  /**
   * qits-3463, qits-4010: with the artifacts option off, the runner removes the removed CI slot
   * type's volumes the same way — never forced, an in-use one kept and asked again.
   */
  @Test
  void withTheArtifactsMirrorOffTheRemovedCiCachesAreRemovedToo()
      throws Exception {
    for (String cache : List.of(CI_GIT, CI_M2, CI_PNPM, CI_DAEMON, CI_GOMOD)) {
      docker.volume(cache, Map.of("qits.system.runner", TARGET));
    }
    docker.answerFor(
        "volume-rm",
        CI_GOMOD,
        1,
        "",
        "Error response from daemon: remove " + CI_GOMOD + ": volume is in use - [c1]");
    docker.answerFor("network-inspect", BUILD_NET, 1, "", "Error: No such network: " + BUILD_NET);
    docker.answerFor("inspect", BUILDER, 1, "", "Error: No such object: " + BUILDER);
    estateThenAck(imageBuild(L1, H1));
    start();

    awaitTrue(() -> !runsOf(lease(L1)).isEmpty());
    List<String> run = runOf(lease(L1));
    for (String never : List.of(CI_GIT, CI_DAEMON, CI_M2, CI_PNPM, CI_GOMOD)) {
      assertTrue(run.stream().noneMatch(e -> e.contains(never)), never + " in " + run);
    }
    assertTrue(
        run.contains("qits.system.runner.mounts=" + noVolumeMounts()),
        "the mounts hash of a lease without volumes is unchanged: " + run);
    awaitTrue(
        () ->
            List.of(CI_GIT, CI_M2, CI_PNPM, CI_DAEMON).stream()
                .noneMatch(docker.volumes()::containsKey));
    assertTrue(docker.volumes().containsKey(CI_GOMOD), "in use: kept");
    assertTrue(
        docker.calls().stream()
            .noneMatch(c -> c.size() > 1 && c.get(0).equals("volume") && c.contains("-f")),
        "never forced: " + docker.calls());
    awaitTrue(
        () ->
            docker.calls().stream()
                    .filter(c -> c.equals(List.of("volume", "rm", CI_GOMOD)))
                    .count()
                >= 2);
  }

  // ---- release steps (qits-3372) ----------------------------------------------------------------

  @Test
  void aReleaseLeaseRunsItsStepOnTheRequestsVolumeAloneAndMakesNoCiCache()
      throws Exception {
    estateThenAck(release(L1, H1));
    start();

    awaitTrue(() -> !runsOf(lease(L1)).isEmpty());
    List<String> run = runOf(lease(L1));
    assertEquals(List.of("create", "--init", "--name", lease(L1)), run.subList(0, 4));
    assertEquals(LEASE_NET, run.get(run.indexOf("--network") + 1), "the lease network");
    assertEquals("1001", run.get(run.indexOf("--user") + 1));
    assertTrue(run.contains("--cap-drop=ALL"), run::toString);
    assertTrue(run.contains("--security-opt=no-new-privileges"), run::toString);
    assertFalse(run.contains("--restart"), "it runs once");
    assertEquals("4000m", run.get(run.indexOf("--memory") + 1), "the limit as qits-system wrote it");
    assertFalse(run.contains("--memory-swap"), "nothing the spec did not say");
    assertTrue(run.contains("qits.system.runner.slot-type=RELEASE"), run::toString);
    assertTrue(
        run.contains("qits.system.runner.mounts=" + releaseMounts(work(RR))), run::toString);
    List<String> volumes = new ArrayList<>();
    for (int i = 0; i + 1 < run.size(); i++) {
      if (run.get(i).equals("-v")) {
        volumes.add(run.get(i + 1));
      }
    }
    assertEquals(
        List.of(work(RR) + ":/workspace", work(RR) + ":/work/" + RR),
        volumes,
        "the work volume and nothing else, at /work/<key> too, where the preparer sees it");
    assertTrue(
        run.contains("qits.system.runner.mounts=" + releaseMounts(work(RR))),
        "the second mount leaves the mounts hash as it was: a running lease is not recreated");
    assertTrue(run.contains("QITS_RELEASE_STEP=" + STEP), run::toString);
    assertFalse(run.contains("CLAUDE_CONFIG_DIR=/claude-home/.claude"));
    assertTrue(run.stream().noneMatch(e -> e.startsWith("BUILDKIT_HOST")), run::toString);
    assertEquals(
        List.of("--entrypoint", "/bin/sh", RELEASE_IMAGE, "-c", SlotPolicy.STEP_WRAPPER),
        run.subList(run.size() - 5, run.size()),
        "the step script runs once, read from the environment by the shell");
    assertEquals(
        Map.of("qits.system.runner", TARGET, "qits.system.runner.work-key", RR),
        docker.volumes().get(work(RR)));
    // The agent volumes are the node's, made at the Ack; no removed CI cache is ever made.
    for (String never : List.of(CI_GIT, CI_M2, CI_PNPM, CI_DAEMON, CI_GOMOD)) {
      assertFalse(docker.volumes().containsKey(never), never + " was made for a release step");
    }
    assertFalse(touched("run", BUILDER), "no build plane");
    assertFalse(
        has(docker.calls(), List.of("network", "connect", BUILD_NET, lease(L1))), "no build network");
  }

  @Test
  void aFinishedReleaseStepIsReportedExitedWithItsExitCodeAndNeverRunAgain() throws Exception {
    seen(L1, "exited", 3, "RELEASE", H1, releaseMounts(work(RR)));
    estateThenAck(release(L1, H1));
    start();

    Inventory inventory =
        awaitInventory(i -> i.leases().stream().anyMatch(r -> r.state() == LeaseState.EXITED));
    assertEquals(new LeaseReport(L1, LeaseState.EXITED, H1, 3, null), report(inventory, L1));
    assertFalse(touched("start", lease(L1)), "the step ran; its owner reads the log and ends it");
    assertTrue(runsOf(lease(L1)).isEmpty());
    assertFalse(touched("rm", lease(L1)), "kept, so its log can still be read");
  }

  @Test
  void theEstatesWorkVolumesAreMadeLabelledBeforeItsLeasesAndOnlyAPurgeRemovesOne()
      throws Exception {
    docker.volume(
        work("ws-42"), Map.of("qits.system.runner", TARGET, "qits.system.runner.work-key", "ws-42"));
    host.script =
        (h, message) -> {
          if (message instanceof Hello) {
            h.send(new Ack(IDENTITY.capabilityVersion(), 2, null, ACK.extensions()));
            h.send(
                new Estate(
                    List.of(),
                    List.of(work("rel-gone")),
                    List.of(),
                    List.of("ws-41", "ws-42", "Not_A_Name", "rel-gone")));
          }
        };
    start();

    awaitTrue(() -> docker.volumes().containsKey(work("ws-41")));
    assertEquals(
        Map.of("qits.system.runner", TARGET, "qits.system.runner.work-key", "ws-41"),
        docker.volumes().get(work("ws-41")),
        "labelled as a lease's work volume");
    Inventory inventory = awaitInventory(i -> i.volumes().contains(work("ws-41")));
    assertTrue(inventory.volumes().contains(work("ws-42")));
    assertFalse(docker.volumes().containsKey(work("rel-gone")), "never one the estate purges");
    assertTrue(
        docker.calls().stream()
            .map(FakeDocker::withoutConfig)
            .filter(c -> c.size() > 1 && c.get(0).equals("volume") && c.get(1).equals("create"))
            .noneMatch(c -> c.contains(work("ws-42"))),
        "one already there is not made again: " + docker.calls());
    assertTrue(
        docker.volumes().keySet().stream().noneMatch(v -> v.contains("Not_A_Name")),
        "a work key that is no name makes nothing");

    // An estate that no longer names it keeps it: only a purge removes a work volume.
    host.send(new Estate(List.of(), List.of(), List.of(), List.of()));
    awaitTrue(() -> host.all(Inventory.class).size() >= 3);
    assertTrue(docker.volumes().containsKey(work("ws-41")));
    host.send(new Estate(List.of(), List.of(work("ws-41")), List.of(), List.of()));
    awaitTrue(() -> !docker.volumes().containsKey(work("ws-41")));
  }

  // ---- the node git mirror's objects (qits-3545) ------------------------------------------------

  private static final String MIRROR_STATE = "qits-system-runner-mirror-state-r1";
  private static final LeaseRepository REPOSITORY = new LeaseRepository("p-1", "qits-ci-service");
  private static final String OBJECTS = "/qits-node-git/p-1/qits-ci-service.git/objects";

  private static final NodeMirror GIT_MIRROR_ON =
      NodeMirror.on(
          REGISTRY + "qits-mirror-node:2026.1202.1",
          "node-mirror-client",
          "s3cr3t",
          "https://idp.qits.example.eu/idp/token",
          "https://githost.qits.example.eu/git",
          "https://events.qits.example.eu",
          "https://projects.qits.example.eu");

  private static final String MIRROR = "qits-system-runner-mirror-r1";
  private static final String HELD =
      "/var/lib/qits-mirror-node/p-1/qits-ci-service.git/objects";

  /**
   * An Ack with the node mirror's git option on, then {@code leases}; docker {@code version}. The
   * mirror runs healthy, so the runner routes git through it (qits-4030: a release container that
   * reads its objects is made only then).
   */
  private void gitMirrorOnThen(String version, LeaseEntry... leases) throws Exception {
    gitMirrorOnThen(version, "healthy", leases);
  }

  /** The same with the mirror's health status {@code health}: {@code starting} is not routed. */
  private void gitMirrorOnThen(String version, String health, LeaseEntry... leases)
      throws Exception {
    SystemRunnerAck withMirror =
        new SystemRunnerAck(
            ACK.slotImages(), ACK.probeImage(), ACK.registryMirrors(), GIT_MIRROR_ON);
    mirrorHelper = () -> Optional.of(REGISTRY + "qits-system-runner:2026.1216.1");
    docker.container(MIRROR, Map.of("qits.system.runner.mirror", mirrorStamp()));
    mirrorHealth(health);
    docker.answerFor("network-inspect", LEASE_NET, 0, "172.30.0.1 \n", "");
    docker.answerFor("volume-inspect", MIRROR_STATE, 0, MIRROR_STATE + "\n", "");
    docker.answer("version", 0, version + "\n", "");
    host.script =
        (h, message) -> {
          if (message instanceof Hello) {
            h.send(new Ack(IDENTITY.capabilityVersion(), 2, null, withMirror.extensions()));
            h.send(new Estate(List.of(leases), List.of()));
          }
        };
  }

  private void mirrorHealth(String health) throws Exception {
    docker.answerFor("inspect", MIRROR, 0, mirrorStamp() + "|running|" + health + "\n", "");
  }

  /** The stamp the domain's plane computes, so the plane keeps the mirror as it is. */
  private String mirrorStamp() {
    RunnerDocker plain = new RunnerDocker(IDENTITY, docker.binary(), Duration.ofSeconds(10));
    return new NodeMirrorPlane(
            IDENTITY,
            TARGET,
            plain,
            new LeaseNetwork(IDENTITY, TARGET, plain),
            () -> Optional.of("unused"),
            image -> Optional.empty(),
            state.resolve("stamp-only"))
        .desired(GIT_MIRROR_ON, "172.30.0.1")
        .stamp();
  }

  private static LeaseEntry releaseOf(String leaseId, LeaseRepository repository, String role) {
    Map<String, String> env = env();
    env.put(SystemRunnerProtocol.NODE_GIT_OBJECTS, "/somewhere/else");
    env.put(SystemRunnerProtocol.NODE_GIT_MIRROR, "/somewhere/else");
    return new LeaseEntry(
        leaseId,
        SlotType.RELEASE,
        DesiredState.RUNNING,
        new LeaseSpec(RELEASE_IMAGE, env, "1001", new Limits("1g", null, null, null, null)),
        H1,
        role == null ? RR : null,
        null,
        0,
        null,
        role,
        repository);
  }

  private static List<String> mountsOf(List<String> run) {
    List<String> mounts = new ArrayList<>();
    for (int i = 0; i + 1 < run.size(); i++) {
      if (run.get(i).equals("--mount")) {
        mounts.add(run.get(i + 1));
      }
    }
    return mounts;
  }

  /**
   * qits-3677: the reconcile removes an owner-labelled container the estate does not hold and
   * leaves the node mirror and its state volume alone — they carry the mirror's stamp label, never
   * the owner label, which is what lets the docker listings show them without the cleanup taking
   * them.
   */
  @Test
  void theReconcileRemovesAStrayOwnedContainerAndLeavesTheNodeMirrorAndItsVolumeAlone()
      throws Exception {
    String mirror = MIRROR;
    gitMirrorOnThen("26.1.5+dfsg1");
    docker.volume(MIRROR_STATE, Map.of("qits.system.runner.mirror", "state"));
    seen(L2, "running", 0, "WORKSPACE", H1, mounts(work("ws-42")));
    start();

    awaitTrue(() -> !docker.containers().containsKey(lease(L2)));
    awaitTrue(() -> touched("inspect", mirror)); // the plane has looked at its mirror too
    assertTrue(docker.containers().containsKey(mirror), docker.containers()::toString);
    assertTrue(docker.volumes().containsKey(MIRROR_STATE), docker.volumes()::toString);
    assertFalse(
        touched("stop", mirror) || touched("rm", mirror) || touched("volume-rm", MIRROR_STATE),
        docker.calls()::toString);
  }

  @Test
  void aReleaseLeaseNamingARepositoryTheMirrorHoldsReadsItsObjectsReadOnlyAndUnhashed()
      throws Exception {
    gitMirrorOnThen("26.1.5+dfsg1", releaseOf(L1, REPOSITORY, null));
    start();

    awaitTrue(() -> !runsOf(lease(L1)).isEmpty());
    List<String> run = runOf(lease(L1));
    assertEquals(
        List.of(
            "type=volume,source=" + MIRROR_STATE + ",target=" + OBJECTS
                + ",readonly,volume-subpath=p-1/qits-ci-service.git/objects"),
        mountsOf(run));
    assertTrue(run.contains("QITS_NODE_GIT_OBJECTS=" + OBJECTS), run::toString);
    assertFalse(run.contains("QITS_NODE_GIT_OBJECTS=/somewhere/else"), "the spec's own is dropped");
    assertTrue(run.stream().noneMatch(e -> e.startsWith("QITS_NODE_GIT_MIRROR=")), run::toString);
    assertTrue(
        run.contains("qits.system.runner.mounts=" + releaseMounts(work(RR))),
        "never in the mounts hash: a running lease is not recreated when the mirror comes or goes");
    assertTrue(
        has(
            docker.calls(),
            List.of(
                "exec",
                "qits-system-runner-mirror-r1",
                "test",
                "-d",
                "/var/lib/qits-mirror-node/p-1/qits-ci-service.git/objects")),
        docker.calls()::toString);
  }

  @Test
  void onADockerOlderThan26AReleaseLeaseRunsWithoutTheMirrorsObjects() throws Exception {
    gitMirrorOnThen("25.0.3", releaseOf(L1, REPOSITORY, null));
    start();

    awaitTrue(() -> !runsOf(lease(L1)).isEmpty());
    List<String> run = runOf(lease(L1));
    assertEquals(List.of(), mountsOf(run));
    assertTrue(run.stream().noneMatch(e -> e.startsWith("QITS_NODE_GIT_OBJECTS=")), run::toString);
  }

  @Test
  void thePreparerReadsTheWholeMirrorReadOnlyWhereARequestsObjectsAreBelowIt() throws Exception {
    gitMirrorOnThen("26.1.5", releaseOf(L1, null, SystemRunnerProtocol.ROLE_PREPARER));
    start();

    awaitTrue(() -> !runsOf(lease(L1)).isEmpty());
    List<String> run = runOf(lease(L1));
    assertEquals(
        List.of("type=volume,source=" + MIRROR_STATE + ",target=/qits-node-git,readonly"),
        mountsOf(run));
    assertTrue(run.contains("QITS_NODE_GIT_MIRROR=/qits-node-git"), run::toString);
    assertTrue(run.stream().noneMatch(e -> e.startsWith("QITS_NODE_GIT_OBJECTS=")), run::toString);
  }

  /**
   * qits-4030: on ws-proof a request's container was made while the runner had not routed git yet,
   * right after its self-update. The mirror could not say what it held, the container got no
   * objects mount, and the preparer's checkout made the store borrow them anyway: every git read
   * in that container failed for its whole life. Now the create waits until git is routed, and
   * the routing converges the estate again.
   */
  @Test
  void aRequestsLeaseWaitsUntilTheMirrorsGitIsRoutedAndIsThenMadeWithItsObjects()
      throws Exception {
    gitMirrorOnThen("26.1.5+dfsg1", "starting", releaseOf(L1, REPOSITORY, null));
    // a mirror that is not up cannot say what it holds
    docker.answerFor("exec", HELD, 1, "", "Error response from daemon: container is not running");
    start();

    Inventory waiting =
        awaitInventory(
            i -> stateOf(i, L1) == LeaseState.STARTING && report(i, L1).detail() != null);
    assertTrue(
        report(waiting, L1).detail().contains("node mirror does not serve its git yet"),
        report(waiting, L1)::detail);
    Thread.sleep(500); // a few looks: the mirror converges each time and git stays unrouted
    assertTrue(runsOf(lease(L1)).isEmpty(), () -> "made before git was routed: " + docker.calls());

    docker.answerFor("exec", HELD, 0, "", "");
    mirrorHealth("healthy");

    awaitTrue(() -> !runsOf(lease(L1)).isEmpty());
    List<String> run = runOf(lease(L1));
    assertEquals(
        List.of(
            "type=volume,source=" + MIRROR_STATE + ",target=" + OBJECTS
                + ",readonly,volume-subpath=p-1/qits-ci-service.git/objects"),
        mountsOf(run));
    assertTrue(run.contains("QITS_NODE_GIT_OBJECTS=" + OBJECTS), run::toString);
  }

  /** qits-4030: the preparer, which mounts the whole mirror, waits for git the same way. */
  @Test
  void thePreparerWaitsUntilTheMirrorsGitIsRoutedAndIsThenMadeWithTheWholeMirror()
      throws Exception {
    gitMirrorOnThen("26.1.5", "starting", releaseOf(L1, null, SystemRunnerProtocol.ROLE_PREPARER));
    start();

    awaitInventory(
        i ->
            stateOf(i, L1) == LeaseState.STARTING
                && report(i, L1).detail() != null
                && report(i, L1).detail().contains("node mirror"));
    Thread.sleep(500);
    assertTrue(runsOf(lease(L1)).isEmpty(), () -> "made before git was routed: " + docker.calls());

    mirrorHealth("healthy");

    awaitTrue(() -> !runsOf(lease(L1)).isEmpty());
    assertEquals(
        List.of("type=volume,source=" + MIRROR_STATE + ",target=/qits-node-git,readonly"),
        mountsOf(runOf(lease(L1))));
  }

  /**
   * qits-4030: a lease that names no repository never sees the mirror, and a docker older than 26
   * cannot mount a subpath: neither waits for git.
   */
  @Test
  void aRequestsLeaseThatCannotSeeTheMirrorsObjectsDoesNotWaitForIt() throws Exception {
    gitMirrorOnThen("25.0.3", "starting", releaseOf(L1, REPOSITORY, null), releaseOf(L2, null, null));
    start();

    awaitTrue(() -> !runsOf(lease(L1)).isEmpty() && !runsOf(lease(L2)).isEmpty());
    assertEquals(List.of(), mountsOf(runOf(lease(L1))));
    assertEquals(List.of(), mountsOf(runOf(lease(L2))));
  }

  @Test
  void withTheGitMirrorOffNoReleaseContainerSeesIt() throws Exception {
    estateThenAck(releaseOf(L1, REPOSITORY, null));
    docker.answer("version", 0, "29.7.2\n", "");
    start();

    awaitTrue(() -> !runsOf(lease(L1)).isEmpty());
    List<String> run = runOf(lease(L1));
    assertEquals(List.of(), mountsOf(run));
    assertTrue(run.stream().noneMatch(e -> e.startsWith("QITS_NODE_GIT_")), run::toString);
    assertTrue(docker.calls("exec").isEmpty(), docker.calls()::toString);
  }

  @Test
  void anEstateThatANewerOneOvertookWhileItWaitedIsSkipped() throws Exception {
    // qits-3601: the first convergence is slow; three estates come meanwhile, and only the newest
    // is converged after it, so a work volume it names is made at once rather than in turn
    docker.answerFor("volume-create", work("ws-slow"), 0, work("ws-slow") + "\n", "");
    docker.hang("volume-create+" + safe(work("ws-slow")), 3);
    estateThenAck();
    start();
    host.await(Inventory.class);
    host.send(new Estate(List.of(), List.of(), List.of(), List.of("ws-slow")));
    awaitTrue(() -> docker.calls("volume").stream().anyMatch(c -> c.contains(work("ws-slow"))));
    // apart, so each frame's thread has taken its estate before the next comes
    host.send(new Estate(List.of(), List.of(), List.of(), List.of("ws-x")));
    Thread.sleep(200);
    host.send(new Estate(List.of(), List.of(), List.of(), List.of("ws-y")));
    Thread.sleep(200);
    host.send(new Estate(List.of(), List.of(), List.of(), List.of("ws-z")));

    awaitTrue(() -> docker.volumes().containsKey(work("ws-z")));
    Thread.sleep(500);
    assertFalse(docker.volumes().containsKey(work("ws-x")), "overtaken while it waited");
    assertFalse(docker.volumes().containsKey(work("ws-y")), "overtaken while it waited");
  }

  // ---- commands, memory in place and the preparer (qits-3601) ---------------------------------

  private static final String RELEASE_WORK = "qits-system-runner-release-work-r1";

  private static LeaseEntry preparer(String leaseId, String hash) {
    return new LeaseEntry(
        leaseId,
        SlotType.RELEASE,
        DesiredState.RUNNING,
        new LeaseSpec(RELEASE_IMAGE, env(), "1001", new Limits("1024m", null, null, null, null)),
        hash,
        null,
        null,
        0,
        null,
        SystemRunnerProtocol.ROLE_PREPARER);
  }

  private static LeaseEntry pipeline(String leaseId, String hash, String memory) {
    return new LeaseEntry(
        leaseId,
        SlotType.RELEASE,
        DesiredState.RUNNING,
        new LeaseSpec(RELEASE_IMAGE, env(), "1001", new Limits("1g", null, null, null, null)),
        hash,
        RR,
        null,
        0,
        memory,
        null);
  }

  @Test
  void aPreparerRunsWithTheWholeReleaseWorkVolumeAndComesBackWhenItDies() throws Exception {
    estateThenAck(preparer(L1, H1));
    start();

    awaitTrue(() -> !runsOf(lease(L1)).isEmpty());
    List<String> run = runOf(lease(L1));
    assertEquals(RELEASE_WORK + ":/work", run.get(run.indexOf("-v") + 1));
    assertEquals(1, run.stream().filter("-v"::equals).count(), "the release work volume alone");
    assertEquals("unless-stopped", run.get(run.indexOf("--restart") + 1));
    assertTrue(run.contains("--cap-drop=ALL"), run::toString);
    assertEquals("1024m", run.get(run.indexOf("--memory") + 1));
    assertEquals(
        List.of("--entrypoint", "/bin/sh", RELEASE_IMAGE, "-c", SlotPolicy.PREPARER_WRAPPER),
        run.subList(run.size() - 5, run.size()));
    assertTrue(
        run.contains(
            "qits.system.runner.mounts="
                + new TargetVolumes(IDENTITY, TARGET, ExternalVolumes.NONE)
                    .mountsHash(SlotPolicy.PREPARER, RELEASE_WORK)),
        run::toString);
    assertEquals(Map.of("qits.system.runner", TARGET), docker.volumes().get(RELEASE_WORK));
    awaitTrue(() -> domain.releaseWork().active());
  }

  private static final String TOOLS_NEXT = REGISTRY + "build-images/ci-slot:2026.1222.1";

  private static LeaseEntry nextPreparer(String memory, long generation) {
    LeaseEntry p = preparer(L1, H2);
    return new LeaseEntry(
        L1,
        SlotType.RELEASE,
        DesiredState.RUNNING,
        new LeaseSpec(TOOLS_NEXT, env(), "1001", p.spec().limits()),
        H2,
        null,
        null,
        0,
        memory,
        SystemRunnerProtocol.ROLE_PREPARER,
        null,
        null,
        generation);
  }

  private void oldPreparerRuns() throws Exception {
    seen(
        L1,
        "running",
        0,
        "RELEASE",
        H1,
        new TargetVolumes(IDENTITY, TARGET, ExternalVolumes.NONE)
            .mountsHash(SlotPolicy.PREPARER, RELEASE_WORK));
  }

  private boolean stopped() throws Exception {
    return has(docker.calls(), List.of("stop", lease(L1)));
  }

  /** qits-4734: every release request of a node stood still while a new image was pulled. */
  @Test
  void anOldPreparerRunsUntilTheNewImageIsHereAndNoCommandRunsInIt() throws Exception {
    missing(TOOLS_NEXT);
    docker.answerFor("pull", TOOLS_NEXT, 0, "", "");
    docker.hang("pull+" + safe(TOOLS_NEXT), 3);
    shrinkLook("runs e1 1073741824\nneed 1048576\ndone\n");
    oldPreparerRuns();
    estateThenAck(nextPreparer("2g", 5));
    start();

    awaitTrue(() -> pullsOf(TOOLS_NEXT) == 1);
    awaitInventory(i -> stateOf(i, L1) == LeaseState.RUNNING);
    awaitCall(calls -> calls.stream().anyMatch(c -> c.contains("update") && c.contains(lease(L1))));
    assertFalse(stopped(), "it runs on while the image is pulled");

    // the image is here, a command still runs
    docker.answerFor("image-inspect", TOOLS_NEXT, 0, "sha256:next\n", "");
    awaitTrue(
        () ->
            docker.calls("exec").stream()
                .anyMatch(c -> c.contains(LeaseExecs.SHRINK) && c.contains(lease(L1))));
    host.send(new Estate(List.of(nextPreparer("2g", 5)), List.of()));
    long looks = docker.calls("exec").size();
    host.send(new Estate(List.of(nextPreparer("2g", 5)), List.of()));
    awaitTrue(() -> docker.calls("exec").size() > looks);
    assertFalse(stopped(), "never under a command");
    assertTrue(runsOf(lease(L1)).isEmpty());

    // it ended
    shrinkLook("need 1048576\ndone\n");
    host.send(new Estate(List.of(nextPreparer("2g", 5)), List.of()));
    awaitTrue(() -> !runsOf(lease(L1)).isEmpty());
    assertTrue(stopped());
    assertTrue(runOf(lease(L1)).contains(TOOLS_NEXT));
    assertEquals(1, pullsOf(TOOLS_NEXT));
    assertTrue(
        host.all(Inventory.class).stream().noneMatch(i -> stateOf(i, L1) == LeaseState.FAILED));
  }

  @Test
  void aPullThatFailsLeavesTheOldPreparerRunning() throws Exception {
    missing(TOOLS_NEXT);
    docker.answerFor("pull", TOOLS_NEXT, 1, "", "Error response from daemon: manifest unknown");
    shrinkLook("need 1048576\ndone\n");
    oldPreparerRuns();
    estateThenAck(nextPreparer(null, 0));
    try (LogCapture log = LogCapture.start(LeaseLauncher.class)) {
      start();
      awaitTrue(
          () -> log.lines().stream().anyMatch(l -> l.startsWith("WARN") && l.contains("manifest unknown")));
    }
    awaitInventory(i -> stateOf(i, L1) == LeaseState.RUNNING);
    assertFalse(stopped());
    assertTrue(
        host.all(Inventory.class).stream().noneMatch(i -> stateOf(i, L1) == LeaseState.FAILED));
  }

  /** Nothing can run in a preparer that docker cannot look into, so it is not kept for good. */
  @Test
  void aPreparerThatCannotBeLookedIntoIsReplacedAfterAWhile() throws Exception {
    docker.answerFor("exec", LeaseExecs.CGROUP, 1, "", "OCI runtime exec failed");
    oldPreparerRuns();
    estateThenAck(preparer(L1, H2));
    try (LogCapture log = LogCapture.start(LeaseLauncher.class)) {
      start();
      awaitTrue(
          () -> log.lines().stream().anyMatch(l -> l.contains("old container: what runs in it")));
    }
    awaitInventory(i -> stateOf(i, L1) == LeaseState.RUNNING);
    assertFalse(stopped());

    clock.advance(LeaseLauncher.UNREAD_MAX.plusSeconds(1));
    host.send(new Estate(List.of(preparer(L1, H2)), List.of()));
    awaitTrue(() -> !runsOf(lease(L1)).isEmpty());
    assertTrue(stopped());
  }

  @Test
  void aPreparerCommandMayNameOnlyAWorkKeyTheEstateHoldsAndDoesNotPurge() throws Exception {
    host.script =
        (h, message) -> {
          if (message instanceof Hello) {
            h.send(new Ack(IDENTITY.capabilityVersion(), 2, null, ACK.extensions()));
            h.send(
                new Estate(
                    List.of(preparer(L1, H1)),
                    List.of(work("rel-gone")),
                    List.of(),
                    List.of(RR, "rel-gone", "bad key", "rel-plain", "rel-unmade")));
          }
        };
    docker.answerFor(
        "volume-inspect", work(RR), 0, work(RR) + "|/var/lib/docker/volumes/w/_data/" + RR + "\n", "");
    docker.answerFor("volume-inspect", work("rel-plain"), 0, work("rel-plain") + "|\n", "");
    docker.answerFor(
        "volume-inspect", work("rel-unmade"), 1, "", "Error: No such volume: " + work("rel-unmade"));
    start();
    awaitTrue(() -> domain.releaseWork().active());
    awaitTrue(() -> domain.holdsReleaseWork(RR));
    assertFalse(domain.holdsReleaseWork("rel-gone"), "purged");
    assertFalse(domain.holdsReleaseWork("rel-other"), "not held");
    assertFalse(domain.holdsReleaseWork("bad key"), "no volume name");
    assertFalse(domain.holdsReleaseWork("rel-plain"), "a plain volume: no directory in /work");
    // qits-3601: held, but its directory is not made (here: no image of the runner's own to make
    // it with), so a command is refused rather than started into a directory that is not there
    assertFalse(domain.holdsReleaseWork("rel-unmade"), "held, its directory not made");
  }

  /**
   * qits-4724, live on 2026-12-22: on a node set up anew a request's volume is held before the
   * node's first preparer comes. The preparer's commands reach it once it runs; the volume was
   * plain for good before.
   */
  @Test
  void aRequestHeldBeforeTheNodesFirstPreparerIsReachedByIt() throws Exception {
    mirrorHelper = () -> Optional.of(REGISTRY + "qits-system-runner:2026.1222.1");
    docker.answerFor("volume-inspect", work(RR), 1, "", "Error: No such volume: " + work(RR));
    host.script =
        (h, message) -> {
          if (message instanceof Hello) {
            h.send(new Ack(IDENTITY.capabilityVersion(), 2, null, ACK.extensions()));
            h.send(new Estate(List.of(), List.of(), List.of(), List.of(RR, "ws-42")));
          }
        };
    docker.answerFor(
        "volume-inspect", RELEASE_WORK, 1, "", "Error: No such volume: " + RELEASE_WORK);
    start();
    awaitTrue(() -> docker.volumes().containsKey(work("ws-42")));
    assertFalse(domain.releaseWork().active(), "no preparer yet");
    assertTrue(docker.volumes().containsKey(RELEASE_WORK), "made for the volume to be bound into");
    assertTrue(
        docker.calls().stream()
            .map(FakeDocker::withoutConfig)
            .filter(c -> c.size() > 1 && c.get(0).equals("volume") && c.get(1).equals("create"))
            .noneMatch(c -> c.contains(work(RR))),
        "never made plain: " + docker.calls());

    // the fake answers one thing per volume: where it is, asked once it was made
    docker.answerFor("volume-inspect", RELEASE_WORK, 0, "/var/lib/docker/volumes/w/_data\n", "");
    host.send(new Estate(List.of(preparer(L1, H1)), List.of(), List.of(), List.of(RR, "ws-42")));
    awaitTrue(() -> domain.holdsReleaseWork(RR));
  }

  @Test
  void aRequestBesideAPreparerNeedsTheRunnersOwnImageForItsBoundVolume() throws Exception {
    docker.answerFor("volume-inspect", work(RR), 1, "", "Error: No such volume: " + work(RR));
    estateThenAck(preparer(L1, H1), pipeline(L2, H2, null));
    start();

    // a runner in a container has one: docker did not say it yet, which fails no lease (qits-4383)
    Inventory waits =
        awaitInventory(i -> leaseOf(i, L2, r -> r.detail() != null));
    assertEquals(LeaseState.STARTING, stateOf(waits, L2));
    assertTrue(
        report(waits, L2).detail().contains("no image of its own"), report(waits, L2)::detail);
    assertFalse(docker.volumes().containsKey(work(RR)), "never made plain beside a preparer");
  }

  /**
   * qits-3510: a request lease that asks for its git store read-only is never run with a writable
   * one. Without a preparer its work volume is plain, with no git directory to mount, so it fails.
   */
  @Test
  void aGitReadOnlyRequestWithoutAPreparerFailsRatherThanRunWithAWritableStore() throws Exception {
    estateThenAck(
        new LeaseEntry(
            L1,
            SlotType.RELEASE,
            DesiredState.RUNNING,
            new LeaseSpec(
                RELEASE_IMAGE, env(), "1001", new Limits("1g", null, null, null, null),
                MountPolicy.GIT_READ_ONLY),
            H1,
            RR,
            null));
    start();

    Inventory failed = awaitInventory(i -> leaseOf(i, L1, r -> r.state() == LeaseState.FAILED));
    assertTrue(
        report(failed, L1).detail().contains("runs no release preparer"),
        report(failed, L1)::detail);
    assertTrue(runsOf(lease(L1)).isEmpty(), "no container");
  }

  private static LeaseEntry builderLease(String leaseId, String hash) {
    Map<String, String> env = new LinkedHashMap<>(env());
    env.put(SystemRunnerProtocol.RELEASE_IMAGE_BUILDER, SystemRunnerProtocol.IMAGE_BUILDER_ROOTLESS);
    return new LeaseEntry(
        leaseId,
        SlotType.RELEASE,
        DesiredState.RUNNING,
        new LeaseSpec(RELEASE_IMAGE, env, "1001", new Limits("1g", null, null, null, null)),
        hash,
        RR,
        null,
        0,
        "2048m",
        null);
  }

  /**
   * qits-3959: on a host without AppArmor, a request lease that asks for its own image builder runs
   * as uid:gid without no-new-privileges, with the driver's user-namespace flags after the drop and
   * the driver's seccomp profile in the state directory; a plain one keeps RELEASE's sandbox.
   */
  @Test
  void aRequestLeaseWithItsOwnImageBuilderMayMakeUserNamespaces() throws Exception {
    Path appArmor = Files.createTempFile("apparmor", ".enabled");
    Files.delete(appArmor);
    UserNamespaceProfile.appArmorState = appArmor;
    try {
      estateThenAck(builderLease(L1, H1), pipeline(L2, H2, "1024m"));
      start();

      awaitTrue(() -> !runsOf(lease(L1)).isEmpty() && !runsOf(lease(L2)).isEmpty());
      List<String> builder = runOf(lease(L1));
      assertEquals("1001:1001", builder.get(builder.indexOf("--user") + 1));
      int drop = builder.indexOf("--cap-drop=ALL");
      assertTrue(drop > 0, builder::toString);
      assertEquals(
          List.of("--cap-add=SETGID", "--cap-add=SETUID"), builder.subList(drop + 1, drop + 3));
      String seccomp = builder.get(drop + 3);
      assertTrue(
          seccomp.startsWith("--security-opt=seccomp=/")
              && seccomp.endsWith("/" + UserNamespaceProfile.FILE),
          seccomp);
      assertEquals(
          eu.wohlben.qits.containers.driver.spec.UserNamespaces.SECCOMP_PROFILE,
          Files.readString(Path.of(seccomp.substring("--security-opt=seccomp=".length()))),
          "the file the docker CLI reads holds the driver's profile");
      assertTrue(builder.stream().noneMatch(a -> a.contains("apparmor")), builder::toString);
      assertFalse(builder.contains("--security-opt=no-new-privileges"), builder::toString);

      List<String> plain = runOf(lease(L2));
      assertTrue(plain.contains("--security-opt=no-new-privileges"), plain::toString);
      assertFalse(plain.contains("--cap-add=SETUID"), plain::toString);
      assertTrue(plain.stream().noneMatch(a -> a.startsWith("--security-opt=seccomp=")), plain::toString);
    } finally {
      UserNamespaceProfile.appArmorState = Path.of(UserNamespaceProfile.APPARMOR);
    }
  }

  /**
   * qits-3959: a request lease with its own image builder is created with the registry tables the
   * shared builder pulls with right then — the node cache first, as its toml has it — and nothing
   * else of that toml; a plain request lease beside it gets none.
   */
  @Test
  void aRequestLeasesOwnBuilderGetsTheSharedBuildersRegistryTablesWithTheNodeCache()
      throws Exception {
    Path appArmor = Files.createTempFile("apparmor", ".enabled");
    Files.delete(appArmor);
    UserNamespaceProfile.appArmorState = appArmor;
    try {
      NodeMirror images =
          new NodeMirror(
              false,
              false,
              true,
              REGISTRY + "qits-mirror-node:2026.1206.1",
              "node-mirror-client",
              "s3cr3t",
              "https://idp.qits.example.eu/idp/token",
              null,
              null,
              null,
              "https://registry.qits.example.eu",
              null,
              "https://mirror.qits.example.eu");
      SystemRunnerAck withImages =
          new SystemRunnerAck(
              ACK.slotImages(),
              ACK.probeImage(),
              Map.of("quay.io", "mirror.qits.example.eu/quay"),
              images);
      String mirror = "qits-system-runner-mirror-r1";
      docker.answerFor("inspect", mirror, 1, "", "Error: No such object: " + mirror);
      docker.answerFor("network-inspect", LEASE_NET, 0, "172.30.0.1 \n", "");
      docker.answerFor("network-inspect", BUILD_NET, 0, "172.31.0.1 \n", "");
      host.script =
          (h, message) -> {
            if (message instanceof Hello) {
              h.send(new Ack(IDENTITY.capabilityVersion(), 2, null, withImages.extensions()));
              h.send(new Estate(List.of(), List.of()));
            }
          };
      start();
      awaitTrue(() -> domain.buildPlane().toml().contains("172.31.0.1:47381/r/quay"));

      host.send(new Estate(List.of(builderLease(L1, H1), pipeline(L2, H2, "1024m")), List.of()));
      awaitTrue(() -> !runsOf(lease(L1)).isEmpty() && !runsOf(lease(L2)).isEmpty());

      String key = SystemRunnerProtocol.RELEASE_BUILDKIT_REGISTRY_CONFIG + "=";
      List<String> builder = runOf(lease(L1));
      String value =
          builder.stream().filter(a -> a.startsWith(key)).findFirst().orElseThrow()
              .substring(key.length());
      String registries =
          new String(java.util.Base64.getDecoder().decode(value), java.nio.charset.StandardCharsets.UTF_8);
      BuildPlane shared = domain.buildPlane();
      assertEquals(shared.registryToml(), registries);
      assertTrue(shared.toml().endsWith(registries), "the shared builder's own tables");
      assertTrue(
          registries.contains(
              "[registry.\"quay.io\"]\n"
                  + "  mirrors = [\"172.31.0.1:47381/r/quay\", \"mirror.qits.example.eu/quay\"]\n"),
          registries);
      assertTrue(
          registries.contains(
              "[registry.\"mirror.qits.example.eu\"]\n  mirrors = [\"172.31.0.1:47381/r\"]\n"),
          registries);
      assertTrue(registries.contains("[registry.\"172.31.0.1:47381\"]\n  http = true\n"));
      assertFalse(registries.contains("[worker"), registries);
      assertFalse(registries.contains("[dns]"), registries);

      assertTrue(
          runOf(lease(L2)).stream().noneMatch(a -> a.startsWith(key)), "a plain request lease");
    } finally {
      UserNamespaceProfile.appArmorState = Path.of(UserNamespaceProfile.APPARMOR);
    }
  }

  /**
   * qits-3959: on an AppArmor host the runner never lifts the sandbox: the lease runs as plain
   * RELEASE, without the builder variable, so its builds take the shared builder.
   */
  @Test
  void onAnAppArmorHostARequestLeasesImageBuilderRunsUnconfined() throws Exception {
    Path appArmor = Files.createTempFile("apparmor", ".enabled");
    Files.writeString(appArmor, "Y\n");
    UserNamespaceProfile.appArmorState = appArmor;
    try {
      estateThenAck(builderLease(L1, H1));
      start();

      awaitTrue(() -> !runsOf(lease(L1)).isEmpty());
      List<String> run = runOf(lease(L1));
      assertFalse(run.contains("--security-opt=no-new-privileges"), run::toString);
      assertTrue(run.contains("--cap-add=SETUID"), run::toString);
      assertTrue(run.stream().anyMatch(a -> a.startsWith("--security-opt=seccomp=")), run::toString);
      assertTrue(run.contains("--security-opt=apparmor=unconfined"), run::toString);
      assertEquals("1001:1001", run.get(run.indexOf("--user") + 1));
    } finally {
      UserNamespaceProfile.appArmorState = Path.of(UserNamespaceProfile.APPARMOR);
      Files.deleteIfExists(appArmor);
    }
  }

  @Test
  void aReleaseLeaseWithoutAStepIsHeldOpenWithTheEntrysMemory() throws Exception {
    estateThenAck(pipeline(L1, H1, "3000m"));
    start();

    awaitTrue(() -> !runsOf(lease(L1)).isEmpty());
    List<String> run = runOf(lease(L1));
    assertEquals("3000m", run.get(run.indexOf("--memory") + 1), "the entry's, not the spec's 1g");
    assertEquals(
        List.of("--entrypoint", "/bin/sh", RELEASE_IMAGE, "-c", SlotPolicy.HOLD_WRAPPER),
        run.subList(run.size() - 5, run.size()));
    assertEquals(
        Map.of("qits.system.runner", TARGET, "qits.system.runner.work-key", RR),
        docker.volumes().get(work(RR)),
        "no preparer: a plain work volume, as before");
  }

  @Test
  void aRunningReleaseLeaseGetsItsNewMemoryInPlaceAndReportsTheLimitItHas() throws Exception {
    String mounts = releaseMounts(work(RR));
    docker.container(lease(L1), Map.of("qits.system.runner", TARGET, "qits.system.runner.lease", L1));
    docker.answerFor(
        "inspect",
        lease(L1),
        0,
        "c-" + L1 + "|running|0|" + L1 + "|RELEASE|" + H1 + "|" + mounts + "|false|null|0|"
            + LEASE_NET + " |1073741824\n",
        "");
    estateThenAck(pipeline(L1, H1, "2048m"));
    start();

    awaitCall(
        calls ->
            has(
                calls,
                List.of(
                    "update", "--memory", "2147483648", "--memory-swap", "4294967296", lease(L1))));
    assertTrue(runsOf(lease(L1)).isEmpty(), "never recreated for it");
    assertFalse(touched("stop", lease(L1)));
    Inventory inventory =
        awaitInventory(i -> leaseOf(i, L1, r -> Long.valueOf(1073741824L).equals(r.memoryLimitBytes())));
    assertEquals(LeaseState.RUNNING, report(inventory, L1).state());

    // the limit it has now is the entry's: nothing more to do
    docker.answerFor(
        "inspect",
        lease(L1),
        0,
        "c-" + L1 + "|running|0|" + L1 + "|RELEASE|" + H1 + "|" + mounts + "|false|null|0|"
            + LEASE_NET + " |2147483648\n",
        "");
    long updates = docker.calls("update").size();
    host.send(new Estate(List.of(pipeline(L1, H1, "2048m")), List.of()));
    awaitInventory(i -> leaseOf(i, L1, r -> Long.valueOf(2147483648L).equals(r.memoryLimitBytes())));
    assertEquals(updates, docker.calls("update").size());

    // a failed update is logged and tried again at the next convergence
    docker.answer("update", 1, "", "Minimum memory limit allowed is 6MB");
    host.send(new Estate(List.of(pipeline(L1, H1, "1g")), List.of()));
    awaitCall(calls -> has(calls, List.of(
        "update", "--memory", "1073741824", "--memory-swap", "2147483648", lease(L1))));
  }

  // ---- the memory generation the limit is (qits-3983) -----------------------------------------

  /** A held-open RELEASE lease granted {@code memory} as the owner's {@code memoryGeneration}. */
  private static LeaseEntry granted(String leaseId, String memory, long memoryGeneration) {
    return new LeaseEntry(
        leaseId,
        SlotType.RELEASE,
        DesiredState.RUNNING,
        new LeaseSpec(RELEASE_IMAGE, env(), "1001", new Limits("1g", null, null, null, null)),
        H1,
        RR,
        null,
        0,
        memory,
        null,
        null,
        null,
        memoryGeneration);
  }

  /**
   * The lease's running RELEASE container as the inspect answers it from now on, at {@code bytes}.
   */
  private void inspectedAt(String leaseId, long bytes) throws Exception {
    docker.answerFor(
        "inspect",
        lease(leaseId),
        0,
        "c-" + leaseId + "|running|0|" + leaseId + "|RELEASE|" + H1 + "|"
            + releaseMounts(work(RR)) + "|false|null|0|" + LEASE_NET + " |" + bytes + "\n",
        "");
  }

  @Test
  void theInventoryReportsTheMemoryGenerationOnlyOfTheLimitTheRunnerApplied() throws Exception {
    long oneG = 1073741824L;
    long twoG = 2147483648L;
    docker.container(
        lease(L1), Map.of("qits.system.runner", TARGET, "qits.system.runner.lease", L1));
    inspectedAt(L1, oneG);
    estateThenAck(granted(L1, "2048m", 5));
    start();

    // generation 5's update went through; until docker says the new limit, the old one has none
    awaitCall(calls -> has(calls, List.of(
        "update", "--memory", String.valueOf(twoG), "--memory-swap", "4294967296", lease(L1))));
    awaitInventory(i -> leaseOf(i, L1, r -> Long.valueOf(oneG).equals(r.memoryLimitBytes())));
    assertTrue(
        host.all(Inventory.class).stream()
            .noneMatch(i -> leaseOf(i, L1, r -> r.memoryLimitGeneration() != null)),
        "1g is no generation the runner applied");
    inspectedAt(L1, twoG);
    awaitInventory(
        i -> leaseOf(i, L1, r -> Long.valueOf(twoG).equals(r.memoryLimitBytes())
            && Long.valueOf(5).equals(r.memoryLimitGeneration())));

    // generation 6's update fails: 6 is never reported, 5 only while docker still says 5's limit
    docker.answer("update", 1, "", "Minimum memory limit allowed is 6MB");
    int seen = host.all(Inventory.class).size();
    host.send(new Estate(List.of(granted(L1, "1g", 6)), List.of()));
    awaitCall(
        calls ->
            has(
                calls,
                List.of(
                    "update",
                    "--memory",
                    String.valueOf(oneG),
                    "--memory-swap",
                    String.valueOf(twoG),
                    lease(L1))));
    // the convergence's own inventory, sent after the update failed
    awaitTrue(() -> host.all(Inventory.class).size() > seen);
    List<Inventory> after = host.all(Inventory.class);
    for (Inventory i : after.subList(seen, after.size())) {
      LeaseReport stillFive = report(i, L1);
      assertEquals(twoG, stillFive.memoryLimitBytes());
      assertEquals(5L, stillFive.memoryLimitGeneration(), "the record before the failure stands");
    }
    // docker's limit moves to 6's after all: still no generation, as none was recorded for it
    int failedAt = host.all(Inventory.class).size();
    inspectedAt(L1, oneG);
    awaitTrue(
        () -> {
          List<Inventory> all = host.all(Inventory.class);
          return all.subList(failedAt, all.size()).stream()
              .anyMatch(i -> leaseOf(i, L1, r -> Long.valueOf(oneG).equals(r.memoryLimitBytes())));
        });
    List<Inventory> moved = host.all(Inventory.class);
    for (Inventory i : moved.subList(failedAt, moved.size())) {
      LeaseReport r = report(i, L1);
      if (Long.valueOf(oneG).equals(r.memoryLimitBytes())) {
        assertNull(r.memoryLimitGeneration(), "1g is 6's, which never applied");
      }
    }
    assertTrue(
        host.all(Inventory.class).stream()
            .noneMatch(i -> leaseOf(i, L1, r -> Long.valueOf(6).equals(r.memoryLimitGeneration()))),
        "a failed update never reports its generation");

    // generation 7 grants the limit the container already has: no update, and 7 is applied
    int updates = docker.calls("update").size();
    host.send(new Estate(List.of(granted(L1, "1g", 7)), List.of()));
    awaitInventory(
        i -> leaseOf(i, L1, r -> Long.valueOf(oneG).equals(r.memoryLimitBytes())
            && Long.valueOf(7).equals(r.memoryLimitGeneration())));
    assertEquals(updates, docker.calls("update").size());
  }

  /** What the look before a smaller memory limit ({@link LeaseExecs#SHRINK}) answers from now on. */
  private void shrinkLook(String output) throws Exception {
    docker.answerFor("exec", LeaseExecs.CGROUP, 0, output, "");
  }

  @Test
  void aSmallerMemoryWaitsForACancelledCommandsProcessesAndIsTriedAgainWithoutAnEstate()
      throws Exception {
    long oneG = 1073741824L;
    long twoG = 2147483648L;
    docker.container(
        lease(L1), Map.of("qits.system.runner", TARGET, "qits.system.runner.lease", L1));
    inspectedAt(L1, twoG);
    estateThenAck(granted(L1, "2g", 5));
    start();
    awaitInventory(i -> leaseOf(i, L1, r -> Long.valueOf(5).equals(r.memoryLimitGeneration())));

    try (LogCapture log = LogCapture.start(LeaseLauncher.class)) {
      shrinkLook("left e1 2\nneed 1048576\ndone\n");
      host.send(new Estate(List.of(granted(L1, "1g", 6)), List.of()));
      awaitTrue(() -> log.lines().stream().anyMatch(l -> l.startsWith("WARN")));
      assertTrue(docker.calls("update").isEmpty(), "the limit stays");
      List<String> kept =
          log.lines().stream().filter(l -> l.contains("cancelled exec e1 still has 2")).toList();
      assertEquals(2, kept.size(), () -> "one INFO, one WARN: " + log.lines());
      LeaseReport held = report(host.all(Inventory.class).getLast(), L1);
      assertEquals(twoG, held.memoryLimitBytes(), "reported at the size it has");
      assertEquals(6L, held.memoryLimitGeneration(), "as the answer to the current entry");
    }

    // memory in use that cannot be reclaimed holds it as well
    shrinkLook("need " + (oneG + 1) + "\ndone\n");
    long looks = docker.calls("exec").size();
    awaitTrue(() -> docker.calls("exec").size() > looks + 2);
    assertTrue(docker.calls("update").isEmpty());

    // gone: applied at the next look, with no estate sent
    shrinkLook("need " + (oneG - LeaseExecs.SHRINK_MARGIN) + "\ndone\n");
    awaitCall(calls -> has(calls, List.of(
        "update", "--memory", String.valueOf(oneG), "--memory-swap", String.valueOf(twoG),
        lease(L1))));
    inspectedAt(L1, oneG);
    awaitInventory(
        i -> leaseOf(i, L1, r -> Long.valueOf(oneG).equals(r.memoryLimitBytes())
            && Long.valueOf(6).equals(r.memoryLimitGeneration())));
  }

  /**
   * A command that needs less than the kept limit starts under it, so the shrink then waits for
   * that command too, without a warning, and a new entry's generation is answered with the limit
   * the container keeps.
   */
  @Test
  void aHeldShrinkWaitsForTheCommandThatRunsAndIsThenApplied() throws Exception {
    long oneG = 1073741824L;
    long twoG = 2147483648L;
    docker.container(
        lease(L1), Map.of("qits.system.runner", TARGET, "qits.system.runner.lease", L1));
    inspectedAt(L1, twoG);
    estateThenAck(granted(L1, "2g", 5));
    start();
    awaitInventory(i -> leaseOf(i, L1, r -> Long.valueOf(5).equals(r.memoryLimitGeneration())));

    shrinkLook("left e1 2\ndone\n");
    host.send(new Estate(List.of(granted(L1, "128m", 6)), List.of()));
    awaitInventory(i -> leaseOf(i, L1, r -> Long.valueOf(twoG).equals(r.memoryLimitBytes())
        && Long.valueOf(6).equals(r.memoryLimitGeneration())));

    try (LogCapture log = LogCapture.start(LeaseLauncher.class)) {
      shrinkLook("runs e2 " + twoG + "\nneed 1048576\ndone\n");
      host.send(new Estate(List.of(granted(L1, "1g", 7)), List.of()));
      awaitInventory(i -> leaseOf(i, L1, r -> Long.valueOf(twoG).equals(r.memoryLimitBytes())
          && Long.valueOf(7).equals(r.memoryLimitGeneration())));
      long looks = docker.calls("exec").size();
      awaitTrue(() -> docker.calls("exec").size() > looks + LeaseLauncher.SHRINK_WARN_ATTEMPT);
      assertTrue(docker.calls("update").isEmpty(), "the limit stays while e2 runs");
      assertTrue(log.lines().stream().noneMatch(l -> l.startsWith("WARN")), () -> "" + log.lines());
    }

    shrinkLook("need 1048576\ndone\n");
    awaitCall(calls -> has(calls, List.of(
        "update", "--memory", String.valueOf(oneG), "--memory-swap", String.valueOf(twoG),
        lease(L1))));
    inspectedAt(L1, oneG);
    awaitInventory(
        i -> leaseOf(i, L1, r -> Long.valueOf(oneG).equals(r.memoryLimitBytes())
            && Long.valueOf(7).equals(r.memoryLimitGeneration())));
  }

  /** A short reason is over before the next look, which here never comes. */
  @Test
  void aShrinkHeldForAMomentIsTriedAgainWithinSeconds() throws Exception {
    lookEvery = Duration.ofMinutes(10);
    docker.container(
        lease(L1), Map.of("qits.system.runner", TARGET, "qits.system.runner.lease", L1));
    inspectedAt(L1, 2147483648L);
    estateThenAck(granted(L1, "2g", 5));
    start();
    awaitInventory(i -> leaseOf(i, L1, r -> Long.valueOf(5).equals(r.memoryLimitGeneration())));

    shrinkLook("left e1 2\ndone\n");
    host.send(new Estate(List.of(granted(L1, "1g", 6)), List.of()));
    awaitInventory(i -> leaseOf(i, L1, r -> Long.valueOf(6).equals(r.memoryLimitGeneration())));
    assertTrue(docker.calls("update").isEmpty());
    shrinkLook("done\n");
    awaitCall(calls -> has(calls, List.of(
        "update", "--memory", "1073741824", "--memory-swap", "2147483648", lease(L1))));
  }

  @Test
  void aShrinkThatRunningWorkHoldsForTenMinutesIsWarnedOfOnce() throws Exception {
    docker.container(
        lease(L1), Map.of("qits.system.runner", TARGET, "qits.system.runner.lease", L1));
    inspectedAt(L1, 2147483648L);
    shrinkLook("runs e2 2147483648\ndone\n");
    try (LogCapture log = LogCapture.start(LeaseLauncher.class)) {
      estateThenAck(granted(L1, "1g", 6));
      start();
      awaitTrue(() -> docker.calls("exec").size() > LeaseLauncher.SHRINK_WARN_ATTEMPT + 1);
      assertTrue(log.lines().stream().noneMatch(l -> l.startsWith("WARN")), () -> "" + log.lines());
      clock.advance(LeaseLauncher.SHRINK_WARN_AFTER);
      awaitTrue(() -> log.lines().stream().anyMatch(l -> l.startsWith("WARN")));
      long looks = docker.calls("exec").size();
      awaitTrue(() -> docker.calls("exec").size() > looks + 2);
      List<String> warned = log.lines().stream().filter(l -> l.startsWith("WARN")).toList();
      assertEquals(1, warned.size(), warned::toString);
      assertTrue(warned.getFirst().contains("exec e2 started under a larger limit"), warned::toString);
    }
  }

  /**
   * One container that hangs: while the look into it does not answer, another lease's estate is
   * converged.
   */
  @Test
  void aLookThatHangsHoldsNoEstateUp() throws Exception {
    docker.container(
        lease(L1), Map.of("qits.system.runner", TARGET, "qits.system.runner.lease", L1));
    inspectedAt(L1, 2147483648L);
    shrinkLook("left e1 2\ndone\n");
    estateThenAck(granted(L1, "1g", 6));
    start();
    awaitInventory(i -> leaseOf(i, L1, r -> Long.valueOf(6).equals(r.memoryLimitGeneration())));

    try (LogCapture log = LogCapture.start(LeaseExecs.class)) {
      docker.hang("exec+" + safe(LeaseExecs.CGROUP), 12);
      int looks = docker.calls("exec").size();
      awaitTrue(() -> docker.calls("exec").size() > looks);
      long before = System.nanoTime();
      host.send(new Estate(List.of(granted(L1, "1g", 7), workspace(L2, H2)), List.of()));
      awaitTrue(() -> !runsOf(lease(L2)).isEmpty());
      long took = Duration.ofNanos(System.nanoTime() - before).toMillis();
      assertTrue(took < 5_000, () -> "the estate took " + took + " ms");
      assertTrue(log.lines().isEmpty(), () -> "the look still hung: " + log.lines());
      awaitTrue(() -> log.lines().stream().anyMatch(l -> l.contains("did not answer within 8s")));
    }
  }

  /** With nothing held, a shrink does not ask what runs. */
  @Test
  void anOrdinaryShrinkIsAppliedWhileACommandRuns() throws Exception {
    docker.container(
        lease(L1), Map.of("qits.system.runner", TARGET, "qits.system.runner.lease", L1));
    inspectedAt(L1, 2147483648L);
    estateThenAck(granted(L1, "2g", 5));
    start();
    awaitInventory(i -> leaseOf(i, L1, r -> Long.valueOf(5).equals(r.memoryLimitGeneration())));
    shrinkLook("runs e2 2147483648\nneed 1048576\ndone\n");
    host.send(new Estate(List.of(granted(L1, "1g", 6)), List.of()));
    awaitCall(calls -> has(calls, List.of(
        "update", "--memory", "1073741824", "--memory-swap", "2147483648", lease(L1))));
  }

  /** A restarted runner does not know whether the limit was kept, so it waits for what runs. */
  @Test
  void theFirstShrinkARestartedRunnerSeesWaitsForTheCommandThatRuns() throws Exception {
    docker.container(
        lease(L1), Map.of("qits.system.runner", TARGET, "qits.system.runner.lease", L1));
    inspectedAt(L1, 2147483648L);
    shrinkLook("runs e2 2147483648\nneed 1048576\ndone\n");
    estateThenAck(granted(L1, "1g", 6));
    start();
    awaitInventory(i -> leaseOf(i, L1, r -> Long.valueOf(6).equals(r.memoryLimitGeneration())));
    assertTrue(docker.calls("update").isEmpty());
    shrinkLook("done\n");
    awaitCall(calls -> has(calls, List.of(
        "update", "--memory", "1073741824", "--memory-swap", "2147483648", lease(L1))));
  }

  @Test
  void aNewCommandsLargerMemoryIsSetWhileAShrinkWaited() throws Exception {
    docker.container(
        lease(L1), Map.of("qits.system.runner", TARGET, "qits.system.runner.lease", L1));
    inspectedAt(L1, 2147483648L);
    shrinkLook("left e1 2\ndone\n");
    estateThenAck(granted(L1, "1g", 6));
    start();
    awaitTrue(() -> !docker.calls("exec").isEmpty());

    host.send(new Estate(List.of(granted(L1, "3g", 7)), List.of()));
    awaitCall(calls -> has(calls, List.of(
        "update", "--memory", "3221225472", "--memory-swap", "6442450944", lease(L1))));
    inspectedAt(L1, 3221225472L);
    awaitInventory(i -> leaseOf(i, L1, r -> Long.valueOf(7).equals(r.memoryLimitGeneration())));
    assertTrue(
        docker.calls("update").stream().noneMatch(c -> c.contains("1073741824")),
        "the shrink is not applied after it");
  }

  @Test
  void anExecFrameIsAnsweredOnItsSocket() throws Exception {
    estateThenAck();
    start();
    host.await(Inventory.class);

    UUID id = UUID.randomUUID();
    host.send(new Exec(id, ExecOp.STATES, L1, null, null, null, null, null));
    ExecResult answer = host.await(ExecResult.class);
    assertEquals(id, answer.requestId());
    assertEquals(DockerStatus.NOT_FOUND, answer.status());
    assertTrue(answer.detail().contains("no running RELEASE lease"), answer.detail());
    assertEquals(0, domain.execs().held());
  }

  @Test
  void aPurgedRequestVolumeIsRemovedAndItsDirectoryAskedAfter() throws Exception {
    docker.volume(work(RR), Map.of("qits.system.runner", TARGET));
    docker.answerFor("volume-inspect", RELEASE_WORK, 0, RELEASE_WORK + "\n", "");
    host.script =
        (h, message) -> {
          if (message instanceof Hello) {
            h.send(new Ack(IDENTITY.capabilityVersion(), 2, null, ACK.extensions()));
            h.send(new Estate(List.of(), List.of(work(RR))));
          }
        };
    start();

    awaitTrue(() -> !docker.volumes().containsKey(work(RR)));
    awaitCall(
        calls ->
            calls.stream()
                .map(FakeDocker::withoutConfig)
                .anyMatch(c -> c.size() > 2 && c.get(0).equals("volume") && c.contains(RELEASE_WORK)));
  }

  // ---- qits-dns on the platform host (qits-2062, qits-3261) ------------------------------------

  private static final String EDGE_NET_ID = "0a1b2c3d4e5f";
  private static final String DNS_SERVICE = "svc9dns";

  /** The platform host as the runner's own daemon answers it: the overlay, qits-dns, its VIP. */
  private void qitsDnsVisible() throws Exception {
    docker.answerFor("network-inspect", PlatformDns.NETWORK, 0, EDGE_NET_ID + "\n", "");
    docker.answerFor(
        "service",
        "label=" + PlatformDns.APP_NAME_LABEL + "=" + PlatformDns.APPLICATION,
        0,
        DNS_SERVICE + "\n",
        "");
    docker.answerFor(
        "service",
        DNS_SERVICE,
        0,
        "ingress00 10.0.0.7/24\n" + EDGE_NET_ID + " 10.231.0.2/16\n",
        "");
    Files.writeString(
        resolvConf,
        "nameserver 127.0.0.11\n# ExtServers: [host(192.168.188.1) 1.1.1.1]\n# Overrides: []\n");
  }

  @Test
  void whereQitsDnsIsVisibleAWorkspaceLeaseRunsWithItsVipFirstAndJoinsQitsPrivateAfter()
      throws Exception {
    qitsDnsVisible();
    estateThenAck(workspace(L1, H1));
    start();

    awaitCall(calls -> has(calls, List.of("start", lease(L1))));
    List<String> run = runOf(lease(L1));
    int dns = run.indexOf("--dns");
    assertEquals(
        List.of("--dns", "10.231.0.2", "--dns", "192.168.188.1", "--dns", "1.1.1.1"),
        run.subList(dns, dns + 6),
        run::toString);
    assertEquals(
        LEASE_NET, run.get(run.indexOf("--network") + 1), "the lease network stays the run's");
    List<List<String>> calls = docker.calls();
    int join = calls.indexOf(List.of("network", "connect", PlatformDns.NETWORK, lease(L1)));
    int started = calls.indexOf(List.of("start", lease(L1)));
    assertTrue(
        calls.indexOf(run) < join && join < started,
        "created, joined, then started (qits-2270): " + calls);
    assertTrue(
        calls.subList(0, join).stream().noneMatch(c -> c.contains(lease(L1)) && isStart(c)),
        "nothing starts it before the join: " + calls);
    assertTrue(
        run.contains("qits.system.runner.spec-hash=" + H1)
            && run.contains("qits.system.runner.mounts=" + mounts(work("ws-42"))),
        "the labels are the server's hash and the mounts, never the resolvers: " + run);
  }

  @Test
  void whereQitsDnsIsVisibleAnImageBuildLeaseJoinsQitsPrivateThenItsBuildNetwork() throws Exception {
    qitsDnsVisible();
    docker.answerFor("network-inspect", BUILD_NET, 1, "", "Error: No such network: " + BUILD_NET);
    docker.answerFor("inspect", BUILDER, 1, "", "Error: No such object: " + BUILDER);
    estateThenAck(imageBuild(L1, H1));
    start();

    awaitCall(calls -> has(calls, List.of("start", lease(L1))));
    List<String> run = runOf(lease(L1));
    int dns = run.indexOf("--dns");
    assertEquals(
        List.of("--dns", "10.231.0.2", "--dns", "192.168.188.1", "--dns", "1.1.1.1"),
        run.subList(dns, dns + 6),
        run::toString);
    List<List<String>> calls = docker.calls();
    int edge = calls.indexOf(List.of("network", "connect", PlatformDns.NETWORK, lease(L1)));
    int build = calls.indexOf(List.of("network", "connect", BUILD_NET, lease(L1)));
    int started = calls.indexOf(List.of("start", lease(L1)));
    assertTrue(
        calls.indexOf(run) < edge && edge < build && build < started,
        "create, qits-private, build, start (qits-2270): " + calls);
    assertTrue(
        calls.subList(0, build).stream().noneMatch(c -> c.contains(lease(L1)) && isStart(c)),
        "nothing starts it before the joins: " + calls);
  }

  @Test
  void aFailedJoinToQitsPrivateRemovesTheContainerAndFailsTheLeaseSayingSo() throws Exception {
    qitsDnsVisible();
    docker.answerFor(
        "network-connect",
        lease(L1),
        1,
        "",
        "Error response from daemon: network qits-private not found");
    estateThenAck(workspace(L1, H1));
    start();

    Inventory inventory =
        awaitInventory(i -> i.leases().stream().anyMatch(r -> r.state() == LeaseState.FAILED));
    String detail = report(inventory, L1).detail();
    assertTrue(detail.contains("and join it to qits-private"), detail);
    assertTrue(detail.contains("network qits-private not found"), detail);
    List<List<String>> calls = docker.calls();
    int join = calls.indexOf(List.of("network", "connect", PlatformDns.NETWORK, lease(L1)));
    assertTrue(
        join >= 0
            && calls.subList(join, calls.size()).stream()
                .anyMatch(c -> c.getFirst().equals("rm") && c.contains(lease(L1))),
        "the half-joined container is removed: " + calls);
    assertTrue(
        calls.stream().noneMatch(c -> c.contains(lease(L1)) && isStart(c)),
        "a container whose join failed never starts (qits-2270): " + calls);
  }

  @Test
  void aFailedJoinToTheBuildNetworkRemovesTheCreatedLeaseBeforeItEverStarts() throws Exception {
    docker.answerFor("network-inspect", BUILD_NET, 1, "", "Error: No such network: " + BUILD_NET);
    docker.answerFor("inspect", BUILDER, 1, "", "Error: No such object: " + BUILDER);
    docker.answerFor("network-connect", lease(L1), 1, "", "Error: No such network: " + BUILD_NET);
    estateThenAck(imageBuild(L1, H1));
    start();

    Inventory inventory =
        awaitInventory(i -> i.leases().stream().anyMatch(r -> r.state() == LeaseState.FAILED));
    assertTrue(report(inventory, L1).detail().contains("could not connect"), inventory::toString);
    List<List<String>> calls = docker.calls();
    int join = calls.indexOf(List.of("network", "connect", BUILD_NET, lease(L1)));
    assertTrue(join > calls.indexOf(runOf(lease(L1))), "created, then joined: " + calls);
    assertTrue(
        calls.subList(join, calls.size()).stream()
            .anyMatch(c -> c.getFirst().equals("rm") && c.contains(lease(L1))),
        "the created container is removed: " + calls);
    assertTrue(
        calls.stream().noneMatch(c -> c.contains(lease(L1)) && isStart(c)),
        "and never started: " + calls);
  }

  @Test
  void aFailedStartRemovesTheCreatedLeaseAndFailsItSayingSo() throws Exception {
    docker.answerFor("start", lease(L1), 1, "", "Error response from daemon: cannot start");
    estateThenAck(workspace(L1, H1));
    start();

    Inventory inventory =
        awaitInventory(i -> i.leases().stream().anyMatch(r -> r.state() == LeaseState.FAILED));
    String detail = report(inventory, L1).detail();
    assertTrue(detail.contains("docker could not start " + lease(L1)), detail);
    assertTrue(detail.contains("cannot start"), detail);
    List<List<String>> calls = docker.calls();
    int started = calls.indexOf(List.of("start", lease(L1)));
    assertTrue(
        started > calls.indexOf(runOf(lease(L1)))
            && calls.subList(started, calls.size()).stream()
                .anyMatch(c -> c.getFirst().equals("rm") && c.contains(lease(L1))),
        "create, start, then rm: " + calls);
  }

  /**
   * qits-3261: on the platform host without qits-dns, a lease is refused with the reason and never
   * created — not run with the node's resolvers, the tunnel's or an edge's — even where the node
   * tunnel answers.
   */
  @Test
  void anOverlayWithoutQitsDnsFailsTheLeaseAndCreatesNothing() throws Exception {
    nodeTunnelUp();
    docker.answerFor("network-inspect", PlatformDns.NETWORK, 0, EDGE_NET_ID + "\n", "");
    estateThenAck(workspace(L1, H1));
    start();

    Inventory inventory =
        awaitInventory(i -> i.leases().stream().anyMatch(r -> r.state() == LeaseState.FAILED));
    String detail = report(inventory, L1).detail();
    assertTrue(detail.contains("this node has the qits-private network"), detail);
    assertTrue(detail.contains("qits-dns"), detail);
    assertTrue(runsOf(lease(L1)).isEmpty(), docker.calls()::toString);
    assertTrue(tunnelAsked.isEmpty(), "the tunnel is no fallback, not even for the look: " + tunnelAsked);
  }

  /**
   * qits-3261: a lease created with an edge's VIP first (before this runner) is reported stale
   * against qits-dns's VIP, warned of once, and left running for its owner to refresh.
   */
  @Test
  void onThePlatformHostALeaseResolvingThroughAnEdgeIsReportedStaleAndLeftRunning()
      throws Exception {
    qitsDnsVisible();
    List<String> warnings = captureWarnings();
    estateThenAck(workspace(L1, H1));
    start();
    awaitCall(calls -> has(calls, List.of("start", lease(L1))));
    created(lease(L1));

    inspectedOn(
        L1,
        "WORKSPACE",
        mounts(work("ws-42")),
        "[\"10.231.2.106\",\"185.12.64.1\"]",
        LEASE_NET + " qits-private ");
    awaitInventory(
        i ->
            leaseOf(
                i,
                L1,
                r -> r.resolversStale() && r.resolvers().equals(List.of("10.231.2.106", "185.12.64.1"))));
    Thread.sleep(1_000);
    assertEquals(
        List.of(
            "system-runner's lease "
                + L1
                + " runs without the qits-dns resolver although 10.231.0.2 answers"),
        warnings);
    assertEquals(1, runsOf(lease(L1)).size(), "only reported: " + docker.calls());

    int sent = host.all(Inventory.class).size();
    inspectedOn(
        L1,
        "WORKSPACE",
        mounts(work("ws-42")),
        "[\"10.231.0.2\",\"192.168.188.1\",\"1.1.1.1\"]",
        LEASE_NET + " qits-private ");
    awaitTrue(
        () ->
            host.all(Inventory.class).stream()
                .skip(sent)
                .anyMatch(
                    i -> leaseOf(i, L1, r -> !r.resolvers().isEmpty() && !r.resolversStale())));
  }

  // ---- the node tunnel (qits-2068) --------------------------------------------------------------

  /** What the node tunnel's probe was asked, by name. */
  private final List<String> tunnelAsked = new java.util.concurrent.CopyOnWriteArrayList<>();

  /**
   * The threads that asked it, beside {@link #tunnelAsked}: the periodic look asks too, at its own
   * time, so a count a test means for one caller is that caller's alone.
   */
  private final List<Thread> tunnelAskers = new java.util.concurrent.CopyOnWriteArrayList<>();

  /** A node whose host runs the node tunnel: its DNS answers, the runner's upstream the LAN's. */
  private void nodeTunnelUp() throws Exception {
    tunnelProbe =
        (server, name, timeout) -> {
          tunnelAsked.add(server.getHostString() + ":" + server.getPort() + " " + name);
          tunnelAskers.add(Thread.currentThread());
          return true;
        };
    Files.writeString(resolvConf, "nameserver 192.168.188.1\n");
  }

  @Test
  void onANodeWithTheTunnelAWorkspaceLeaseRunsOnBridgeAloneWithTheTunnelsDnsFirst()
      throws Exception {
    nodeTunnelUp();
    estateThenAck(workspace(L1, H1));
    start();

    awaitTrue(() -> !runsOf(lease(L1)).isEmpty());
    List<String> run = runOf(lease(L1));
    int dns = run.indexOf("--dns");
    assertEquals(
        List.of("--dns", "100.96.0.1", "--dns", "192.168.188.1"),
        run.subList(dns, dns + 4),
        run::toString);
    assertEquals(2, run.stream().filter("--dns"::equals).count(), run::toString);
    assertEquals(LEASE_NET, run.get(run.indexOf("--network") + 1));
    assertTrue(
        docker.calls("network").stream().noneMatch(c -> c.contains("connect")),
        "no network connect: " + docker.calls());
    assertEquals(
        List.of(
            "qits.system.runner=r1",
            "qits.system.runner.lease=" + L1,
            "qits.system.runner.mounts=" + mounts(work("ws-42")),
            "qits.system.runner.slot-type=WORKSPACE",
            "qits.system.runner.spec-hash=" + H1),
        labelsOf(run),
        "the labels of the same entry without the tunnel");
    // The look asks the same probe for the node's resolver choice whenever it ticks, so the count
    // is the look's to grow: every ask is the same question.
    String asked = "100.96.0.1:53 " + java.net.URI.create(host.base()).getHost();
    assertFalse(tunnelAsked.isEmpty(), "the server URL's host, asked at the tunnel's DNS");
    assertTrue(
        tunnelAsked.stream().allMatch(asked::equals),
        () -> "the server URL's host, asked at the tunnel's DNS: " + tunnelAsked);
  }

  @Test
  void onANodeWithTheTunnelAnImageBuildLeaseKeepsItsBuildNetworkConnect() throws Exception {
    nodeTunnelUp();
    docker.answerFor("network-inspect", BUILD_NET, 1, "", "Error: No such network: " + BUILD_NET);
    docker.answerFor("inspect", BUILDER, 1, "", "Error: No such object: " + BUILDER);
    estateThenAck(imageBuild(L1, H1));
    start();

    awaitCall(calls -> has(calls, List.of("network", "connect", BUILD_NET, lease(L1))));
    List<String> run = runOf(lease(L1));
    int dns = run.indexOf("--dns");
    assertEquals(
        List.of("--dns", "100.96.0.1", "--dns", "192.168.188.1"),
        run.subList(dns, dns + 4),
        run::toString);
    assertFalse(
        has(docker.calls(), List.of("network", "connect", PlatformDns.NETWORK, lease(L1))),
        docker.calls()::toString);
    // qits-2270: the lease starts only once it is on the build network, so its process never sees
    // the tunnel's resolver next to the public one in its resolv.conf.
    awaitCall(calls -> has(calls, List.of("start", lease(L1))));
    List<List<String>> calls = docker.calls();
    int created = calls.indexOf(run);
    int joined = calls.indexOf(List.of("network", "connect", BUILD_NET, lease(L1)));
    int started = calls.indexOf(List.of("start", lease(L1)));
    assertTrue(created < joined && joined < started, "create, connect, start: " + calls);
    assertTrue(
        calls.subList(0, joined).stream().noneMatch(c -> c.contains(lease(L1)) && isStart(c)),
        "nothing starts it before the connect: " + calls);
    // qits-2090: the builder the image build started resolves through the tunnel too.
    List<String> builder = runOf(BUILDER);
    int network = builder.indexOf("--network");
    assertEquals(
        List.of("--network", BUILD_NET, "--dns", "100.96.0.1", "--dns", "192.168.188.1"),
        builder.subList(network, network + 6),
        builder::toString);
  }

  @Test
  void withoutTheTunnelTheBuilderRunsWithoutResolvers() throws Exception {
    docker.answerFor("network-inspect", BUILD_NET, 1, "", "Error: No such network: " + BUILD_NET);
    docker.answerFor("inspect", BUILDER, 1, "", "Error: No such object: " + BUILDER);
    estateThenAck(imageBuild(L1, H1));
    start();

    awaitCall(calls -> has(calls, List.of("network", "connect", BUILD_NET, lease(L1))));
    List<String> builder = runOf(BUILDER);
    assertFalse(builder.contains("--dns"), builder::toString);
  }

  @Test
  void theSuccessorStartsWithTheTunnelsResolversWhereItAnswers() throws Exception {
    nodeTunnelUp();
    start();

    assertEquals(List.of("100.96.0.1", "192.168.188.1"), domain.successorDns());
    // Counted on this thread alone: the periodic look asks the same probe from the timer's.
    long asked = askedHere();
    domain.successorDns();
    assertEquals(asked + 1, askedHere(), "asked afresh at each rollover");
  }

  /** How often this thread asked the node tunnel's probe. */
  private long askedHere() {
    Thread self = Thread.currentThread();
    return tunnelAskers.stream().filter(self::equals).count();
  }

  @Test
  void theSuccessorStartsWithoutResolversWhereTheTunnelIsSilent() throws Exception {
    Files.writeString(resolvConf, "nameserver 192.168.188.1\n");
    start();

    assertEquals(List.of(), domain.successorDns());
  }

  /**
   * qits-2775, qits-3261: on the platform host the successor joins qits-private with qits-dns's VIP
   * first and the runner's upstreams after, as a lease does, and the tunnel is never asked.
   */
  @Test
  void whereQitsDnsIsVisibleTheSuccessorJoinsQitsPrivateWithItsVipFirst()
      throws Exception {
    nodeTunnelUp();
    qitsDnsVisible();
    start();

    assertEquals(
        new SuccessorNetworking(
            List.of("10.231.0.2", "192.168.188.1", "1.1.1.1"), List.of(PlatformDns.NETWORK)),
        domain.successorNetworking());
    long asked = askedHere();
    domain.successorNetworking();
    assertEquals(asked, askedHere(), "the tunnel is never asked where qits-dns answers");
  }

  /**
   * qits-3261: on the platform host without qits-dns the successor gets no resolvers and no
   * network, never the tunnel's: the toolkit cannot refuse a rollover, and one that cannot reach
   * its server times out.
   */
  @Test
  void anOverlayWithoutQitsDnsGivesTheSuccessorNothingAndNeverTheTunnel() throws Exception {
    nodeTunnelUp();
    docker.answerFor("network-inspect", PlatformDns.NETWORK, 0, EDGE_NET_ID + "\n", "");
    start();

    long asked = askedHere();
    assertEquals(SuccessorNetworking.NONE, domain.successorNetworking());
    assertEquals(asked, askedHere(), "the tunnel is no fallback");
  }

  /** qits-2775: off the platform host the successor is the tunnel's resolvers and no network. */
  @Test
  void offThePlatformHostTheSuccessorIsTheTunnelsResolversAndNoNetwork() throws Exception {
    nodeTunnelUp();
    start();

    assertEquals(
        SuccessorNetworking.resolvers(List.of("100.96.0.1", "192.168.188.1")),
        domain.successorNetworking());
  }

  /** qits-2775: with neither, the successor is exactly as before: no resolvers, no network. */
  @Test
  void withNeitherTheSuccessorHasNoResolversAndNoNetwork() throws Exception {
    Files.writeString(resolvConf, "nameserver 192.168.188.1\n");
    start();

    assertEquals(SuccessorNetworking.NONE, domain.successorNetworking());
  }

  @Test
  void whereQitsDnsIsVisibleTheTunnelIsNeverAskedAndTheLeaseJoinsQitsPrivate()
      throws Exception {
    nodeTunnelUp();
    qitsDnsVisible();
    estateThenAck(workspace(L1, H1));
    start();

    awaitCall(calls -> has(calls, List.of("network", "connect", PlatformDns.NETWORK, lease(L1))));
    List<String> run = runOf(lease(L1));
    int dns = run.indexOf("--dns");
    assertEquals(
        List.of("--dns", "10.231.0.2", "--dns", "192.168.188.1", "--dns", "1.1.1.1"),
        run.subList(dns, dns + 6),
        run::toString);
    assertFalse(run.contains("100.96.0.1"), run::toString);
    assertTrue(tunnelAsked.isEmpty(), "never probed: " + tunnelAsked);
  }

  // ---- the lease network (qits-2269) -----------------------------------------------------------

  @Test
  void onANodeWithTheTunnelAWorkspaceLeaseIsCreatedOnTheLeaseNetworkMadeBeforeItsCreate()
      throws Exception {
    nodeTunnelUp();
    docker.answerFor("network-inspect", LEASE_NET, 1, "", "Error: No such network: " + LEASE_NET);
    estateThenAck(workspace(L1, H1));
    start();

    awaitTrue(() -> !runsOf(lease(L1)).isEmpty());
    List<String> run = runOf(lease(L1));
    assertEquals(LEASE_NET, run.get(run.indexOf("--network") + 1), run::toString);
    int dns = run.indexOf("--dns");
    assertEquals(
        List.of("--dns", "100.96.0.1", "--dns", "192.168.188.1"),
        run.subList(dns, dns + 4),
        "the tunnel's resolvers, asked in order by docker's embedded DNS: " + run);
    List<String> create =
        List.of(
            "network",
            "create",
            "--driver",
            "bridge",
            "--label",
            "qits.system.runner=r1",
            "--opt",
            "com.docker.network.bridge.enable_icc=false",
            LEASE_NET);
    List<List<String>> calls = docker.calls().stream().map(FakeDocker::withoutConfig).toList();
    assertTrue(calls.contains(create), calls::toString);
    assertTrue(
        calls.indexOf(create) < calls.indexOf(FakeDocker.withoutConfig(run)),
        "made before the docker create: " + calls);
  }

  @Test
  void aLeaseNetworkThatCannotBeMadeFailsTheLeaseWithDockersWordsAndNeverFallsBackToBridge()
      throws Exception {
    docker.answerFor("network-inspect", LEASE_NET, 1, "", "Error: No such network: " + LEASE_NET);
    docker.answerFor(
        "network-create", LEASE_NET, 1, "", "Error response from daemon: all pools are in use");
    estateThenAck(workspace(L1, H1));
    start();

    Inventory inventory =
        awaitInventory(i -> i.leases().stream().anyMatch(r -> r.state() == LeaseState.FAILED));
    String detail = report(inventory, L1).detail();
    assertTrue(detail.contains("could not create the lease network " + LEASE_NET), detail);
    assertTrue(detail.contains("all pools are in use"), detail);
    assertTrue(runsOf(lease(L1)).isEmpty(), docker.calls()::toString);
  }

  @Test
  void aLeaseNetworkDockerCannotSayAboutKeepsTheLeaseWaitingWithDockersWords() throws Exception {
    docker.answerFor(
        "network-inspect", LEASE_NET, 1, "", "Cannot connect to the Docker daemon at unix:///x");
    estateThenAck(desk(L2, H1));
    start();

    Inventory inventory =
        awaitInventory(i -> i.leases().stream().anyMatch(r -> r.state() == LeaseState.STARTING && r.detail() != null));
    String detail = report(inventory, L2).detail();
    assertTrue(detail.contains("docker could not say whether " + LEASE_NET + " exists"), detail);
    assertTrue(detail.contains("Cannot connect to the Docker daemon"), detail);
    assertTrue(runsOf(lease(L2)).isEmpty(), docker.calls()::toString);
    assertTrue(
        docker.calls("network").stream().noneMatch(c -> c.contains("create")),
        docker.calls()::toString);
  }

  @Test
  void aWorkspaceLeaseStillOnBridgeIsStaleWhateverItsResolversAndClearsOnTheLeaseNetwork()
      throws Exception {
    nodeTunnelUp();
    List<String> warnings = captureWarnings(" not on the lease network ");
    estateThenAck(workspace(L1, H1));
    start();
    awaitTrue(() -> !runsOf(lease(L1)).isEmpty());
    created(lease(L1));
    String tunnel = "[\"100.96.0.1\",\"192.168.188.1\"]";

    // No resolvers at all on the lease network: stale for the resolvers — the choice is in.
    inspectedOn(L1, "WORKSPACE", mounts(work("ws-42")), "null", LEASE_NET + " ");
    awaitInventory(i -> leaseOf(i, L1, LeaseReport::resolversStale));
    // The tunnel's resolvers on the lease network: nothing stale.
    int sent = host.all(Inventory.class).size();
    inspectedOn(L1, "WORKSPACE", mounts(work("ws-42")), tunnel, LEASE_NET + " ");
    awaitTrue(
        () ->
            host.all(Inventory.class).stream()
                .skip(sent)
                .anyMatch(
                    i -> leaseOf(i, L1, r -> !r.resolvers().isEmpty() && !r.resolversStale())));
    // The same resolvers on bridge, as a lease from before qits-2269: stale, warned once.
    int fresh = host.all(Inventory.class).size();
    inspectedOn(L1, "WORKSPACE", mounts(work("ws-42")), tunnel, "bridge ");
    awaitTrue(
        () ->
            host.all(Inventory.class).stream()
                .skip(fresh)
                .anyMatch(i -> leaseOf(i, L1, LeaseReport::resolversStale)));
    Thread.sleep(1_000);
    assertEquals(
        List.of(
            "system-runner's lease "
                + L1
                + " runs on [bridge], not on the lease network "
                + LEASE_NET
                + ": stale until its owner refreshes it"),
        warnings);
    assertEquals(1, runsOf(lease(L1)).size(), "only reported: " + docker.calls());
  }

  @Test
  void anImageBuildLeaseOnTheLeaseAndBuildNetworksIsNotStaleForItsNetwork() throws Exception {
    nodeTunnelUp();
    docker.answerFor("network-inspect", BUILD_NET, 1, "", "Error: No such network: " + BUILD_NET);
    docker.answerFor("inspect", BUILDER, 1, "", "Error: No such object: " + BUILDER);
    estateThenAck(imageBuild(L1, H1));
    start();
    awaitCall(calls -> has(calls, List.of("network", "connect", BUILD_NET, lease(L1))));
    created(lease(L1));

    inspectedOn(L1, "IMAGE_BUILD", noVolumeMounts(), "null", LEASE_NET + " " + BUILD_NET + " ");
    awaitInventory(i -> leaseOf(i, L1, LeaseReport::resolversStale));
    int sent = host.all(Inventory.class).size();
    inspectedOn(
        L1,
        "IMAGE_BUILD",
        noVolumeMounts(),
        "[\"100.96.0.1\",\"192.168.188.1\"]",
        LEASE_NET + " " + BUILD_NET + " ");
    awaitTrue(
        () ->
            host.all(Inventory.class).stream()
                .skip(sent)
                .anyMatch(
                    i -> leaseOf(i, L1, r -> !r.resolvers().isEmpty() && !r.resolversStale())));
  }

  /** qits-4390: the tunnel step runs on a decommission, and it first asks who else is here. */
  @Test
  void aDecommissionReachesTheNodesTunnel() throws Exception {
    estateThenAck();
    start();

    domain.onDecommission(runner.session());

    String label = "label=" + SystemRunnerIdentity.IDENTITY.processLabel();
    assertTrue(
        docker.calls().stream().anyMatch(c -> c.contains("ps") && c.contains(label)),
        docker.calls()::toString);
  }

  @Test
  void theLeaseNetworkIsTornDownAfterEveryContainerNamed() throws Exception {
    estateThenAck();
    start();

    List<TeardownItem> items = domain.teardown();
    int leaseNet = items.indexOf(new TeardownItem(TeardownItem.Type.NETWORK, LEASE_NET));
    assertEquals(
        List.of(
            new TeardownItem(TeardownItem.Type.CONTAINER, BUILDER),
            new TeardownItem(TeardownItem.Type.NETWORK, BUILD_NET),
            new TeardownItem(TeardownItem.Type.VOLUME, "qits-system-runner-buildkitd-state-r1")),
        items.subList(0, 3),
        "the build plane's, as before");
    assertTrue(
        items.subList(3, leaseNet).stream().allMatch(i -> i.type() == TeardownItem.Type.CONTAINER),
        items::toString);
    assertTrue(
        items.contains(
            new TeardownItem(TeardownItem.Type.CONTAINER, "qits-system-runner-mirror-r1")),
        "the node mirror (qits-3003): " + items);
    // qits-3003: the mirror's state and the git routing volume go last, after every container
    assertEquals(
        List.of(
            new TeardownItem(TeardownItem.Type.VOLUME, "qits-system-runner-mirror-state-r1"),
            new TeardownItem(TeardownItem.Type.VOLUME, "qits-system-runner-mirror-artifacts-r1"),
            new TeardownItem(TeardownItem.Type.VOLUME, "qits-system-runner-mirror-images-r1"),
            new TeardownItem(TeardownItem.Type.VOLUME, NODE_GIT)),
        items.subList(leaseNet + 1, items.size()));
  }

  /**
   * qits-3003: the Ack's nodeMirror starts the node mirror on the running runner, and a later Ack
   * that turns it off removes it — no reinstall, no new argv.
   */
  @Test
  void anAckThatTurnsTheNodeMirrorOnStartsItAndOneThatTurnsItOffRemovesIt() throws Exception {
    String mirror = "qits-system-runner-mirror-r1";
    NodeMirror on =
        NodeMirror.on(
            REGISTRY + "qits-mirror-node:2026.1202.1",
            "node-mirror-client",
            "s3cr3t",
            "https://idp.qits.example.eu/idp/token",
            "https://githost.qits.example.eu/git",
            "https://events.qits.example.eu",
            "https://projects.qits.example.eu");
    SystemRunnerAck withMirror =
        new SystemRunnerAck(ACK.slotImages(), ACK.probeImage(), ACK.registryMirrors(), on);
    docker.answerFor("inspect", mirror, 1, "", "Error: No such object: " + mirror);
    docker.answerFor("network-inspect", LEASE_NET, 0, "172.30.0.1 \n", "");
    host.script =
        (h, message) -> {
          if (message instanceof Hello) {
            h.send(new Ack(IDENTITY.capabilityVersion(), 2, null, withMirror.extensions()));
            h.send(new Estate(List.of(), List.of()));
          }
        };
    start();

    awaitTrue(() -> docker.calls("create").stream().anyMatch(c -> c.contains(mirror)));
    List<String> create =
        docker.calls("create").stream().filter(c -> c.contains(mirror)).findFirst().orElseThrow();
    assertEquals("host", create.get(create.indexOf("--network") + 1));
    assertTrue(create.contains("QITS_MIRROR_NODE_BIND_ADDRESS=172.30.0.1"), create::toString);

    docker.answerFor("inspect", mirror, 0, "stamp|running|starting\n", "");
    host.send(
        new Ack(
            IDENTITY.capabilityVersion(),
            2,
            null,
            new SystemRunnerAck(
                    ACK.slotImages(), ACK.probeImage(), ACK.registryMirrors(), NodeMirror.OFF)
                .extensions()));
    awaitTrue(() -> has(docker.calls(), List.of("rm", "-f", mirror)));
  }

  /**
   * qits-3005: an {@code Ack} that turns the image option on starts the mirror bound to the build
   * network's gateway, and once that gateway is read the builder's toml lists the node cache before
   * the platform mirror — no forced builder restart, only a moved stamp. An {@code Ack} that turns
   * it off drops the cache from the toml at once.
   */
  @Test
  void anAckThatTurnsImagesOnPutsTheNodeCacheFirstInTheBuildersTomlAndOffDropsIt()
      throws Exception {
    String mirror = "qits-system-runner-mirror-r1";
    NodeMirror images =
        new NodeMirror(
            false,
            false,
            true,
            REGISTRY + "qits-mirror-node:2026.1206.1",
            "node-mirror-client",
            "s3cr3t",
            "https://idp.qits.example.eu/idp/token",
            null,
            null,
            null,
            "https://registry.qits.example.eu",
            null,
            "https://mirror.qits.example.eu");
    Map<String, String> mirrors = Map.of("docker.io", "mirror.qits.example.eu/hub");
    SystemRunnerAck withImages =
        new SystemRunnerAck(ACK.slotImages(), ACK.probeImage(), mirrors, images);
    docker.answerFor("inspect", mirror, 1, "", "Error: No such object: " + mirror);
    docker.answerFor("network-inspect", LEASE_NET, 0, "172.30.0.1 \n", "");
    docker.answerFor("network-inspect", BUILD_NET, 0, "172.31.0.1 \n", "");
    host.script =
        (h, message) -> {
          if (message instanceof Hello) {
            h.send(new Ack(IDENTITY.capabilityVersion(), 2, null, withImages.extensions()));
            h.send(new Estate(List.of(), List.of()));
          }
        };
    start();

    awaitTrue(() -> docker.calls("create").stream().anyMatch(c -> c.contains(mirror)));
    List<String> create =
        docker.calls("create").stream().filter(c -> c.contains(mirror)).findFirst().orElseThrow();
    assertTrue(create.contains("QITS_MIRROR_NODE_IMAGES_BIND_ADDRESS=172.31.0.1"), create::toString);
    awaitTrue(
        () ->
            domain
                .buildPlane()
                .toml()
                .contains(
                    "mirrors = [\"172.31.0.1:47381/r/hub\", \"mirror.qits.example.eu/hub\"]"));
    assertTrue(domain.buildPlane().toml().contains("[registry.\"172.31.0.1:47381\"]\n  http = true"));
    assertTrue(
        docker.calls().stream().noneMatch(c -> c.contains(BUILDER)),
        "no builder is started or restarted for it: " + docker.calls());

    host.send(
        new Ack(
            IDENTITY.capabilityVersion(),
            2,
            null,
            new SystemRunnerAck(ACK.slotImages(), ACK.probeImage(), mirrors, NodeMirror.OFF)
                .extensions()));
    awaitTrue(() -> !domain.buildPlane().toml().contains("47381"));
    assertTrue(domain.buildPlane().toml().contains("mirrors = [\"mirror.qits.example.eu/hub\"]"));
  }

  /**
   * qits-3957: the builder follows the node's release memory the {@code Ack} names. 40000 MB runs it
   * under 40000 MB with a gate of four 8 GiB builds, and the inventory reports both, so
   * qits-system's {@code builderFits} reads the same figure; a lower figure narrows both, and an
   * {@code Ack} without one (no release memory, a host before it) is one 8 GiB build again.
   */
  @Test
  void theBuilderFollowsTheReleaseMemoryTheAckNames() throws Exception {
    host.script =
        (h, message) -> {
          if (message instanceof Hello) {
            h.send(new Ack(IDENTITY.capabilityVersion(), 2, null, budget(40000).extensions()));
            h.send(new Estate(List.of(), List.of()));
          }
        };
    start();

    awaitTrue(() -> domain.buildPlane().concurrentBuilds() == 4);
    assertEquals(40000L << 20, domain.buildPlane().memoryCapBytes());
    awaitInventory(
        i ->
            i.node() != null
                && Long.valueOf(40000L << 20).equals(i.node().builderMemoryBytes())
                && Integer.valueOf(4).equals(i.node().builderConcurrentBuilds()));

    host.send(new Ack(IDENTITY.capabilityVersion(), 2, null, budget(20000).extensions()));
    awaitTrue(() -> domain.buildPlane().concurrentBuilds() == 2);
    assertEquals(20000L << 20, domain.buildPlane().memoryCapBytes());
    awaitInventory(
        i ->
            i.node() != null
                && Long.valueOf(20000L << 20).equals(i.node().builderMemoryBytes())
                && Integer.valueOf(2).equals(i.node().builderConcurrentBuilds()));

    host.send(new Ack(IDENTITY.capabilityVersion(), 2, null, ACK.extensions()));
    awaitTrue(() -> domain.buildPlane().memoryCapBytes() == 8L << 30);
    assertEquals(1, domain.buildPlane().concurrentBuilds());
    assertTrue(
        docker.calls().stream().noneMatch(c -> c.contains(BUILDER)),
        "no builder is started or restarted for it: " + docker.calls());
  }

  private static SystemRunnerAck budget(int mb) {
    return new SystemRunnerAck(
        ACK.slotImages(), ACK.probeImage(), ACK.registryMirrors(), null, null, mb);
  }

  /**
   * qits-3021: an {@code Ack} whose {@code nodeMirrorResets} names a newer generation resets the
   * node mirror — off here, so the state volume goes and nothing comes back — and a re-ack of the
   * same generation does not reset again.
   */
  @Test
  void anAckCarryingANewerResetGenerationRemovesTheMirrorStateVolume() throws Exception {
    String mirror = "qits-system-runner-mirror-r1";
    String state = "qits-system-runner-mirror-state-r1";
    docker.volume(state, Map.of("qits.system.runner.mirror", "state"));
    docker.answerFor("inspect", mirror, 1, "", "Error: No such object: " + mirror);
    SystemRunnerAck reset =
        new SystemRunnerAck(
            ACK.slotImages(),
            ACK.probeImage(),
            ACK.registryMirrors(),
            NodeMirror.OFF,
            new NodeMirrorResets(2));
    host.script =
        (h, message) -> {
          if (message instanceof Hello) {
            h.send(new Ack(IDENTITY.capabilityVersion(), 2, null, reset.extensions()));
            h.send(new Estate(List.of(), List.of()));
          }
        };
    start();

    awaitTrue(() -> !docker.volumes().containsKey(state));
    awaitTrue(() -> new NodeMirrorResets(2).equals(domain.nodeMirror().applied()));
  }

  @Test
  void offTheLeaseNetworkIsOnlyAWorkspaceOrDeskOnOtherNetworksDockerNamed() {
    for (String type : List.of("WORKSPACE", "DESK")) {
      assertTrue(SystemRunnerDomain.offLeaseNetwork(on(type, "bridge"), LEASE_NET), type);
      assertTrue(
          SystemRunnerDomain.offLeaseNetwork(on(type, "bridge", "qits-private"), LEASE_NET), type);
      assertFalse(SystemRunnerDomain.offLeaseNetwork(on(type, LEASE_NET), LEASE_NET), type);
      assertFalse(
          SystemRunnerDomain.offLeaseNetwork(on(type, LEASE_NET, "qits-private"), LEASE_NET), type);
      assertFalse(SystemRunnerDomain.offLeaseNetwork(on(type), LEASE_NET), "none said: " + type);
    }
    assertFalse(
        SystemRunnerDomain.offLeaseNetwork(on("CI", "bridge", BUILD_NET), LEASE_NET),
        "a container of the removed CI slot type (qits-4010) is never counted");
    assertFalse(SystemRunnerDomain.offLeaseNetwork(on(null, "bridge"), LEASE_NET));
  }

  private static LeaseContainers.Seen on(String slotType, String... networks) {
    return new LeaseContainers.Seen(
        "c1", L1, "running", 0, slotType, H1, "m", false, List.of(), 0, List.of(networks));
  }

  /** The lease's container as the inspect answers it from now on, its dns and networks said. */
  private void inspectedOn(
      String leaseId, String slotType, String mounts, String dnsJson, String networks)
      throws Exception {
    docker.answerFor(
        "inspect",
        lease(leaseId),
        0,
        "c-" + leaseId + "|running|0|" + leaseId + "|" + slotType + "|" + H1 + "|" + mounts
            + "|false|" + dnsJson + "|<no value>|" + networks + "\n",
        "");
  }

  // ---- stale resolvers, refreshed by the generation (qits-2091) --------------------------------

  @Test
  void aLeaseCreatedWhileTheTunnelWasSilentIsReportedStaleOnceAndRecreatedOnlyByItsGeneration()
      throws Exception {
    AtomicBoolean tunnelAnswers = new AtomicBoolean(false);
    tunnelProbe = (server, name, timeout) -> tunnelAnswers.get();
    Files.writeString(resolvConf, "nameserver 192.168.188.1\n");
    List<String> warnings = captureWarnings();
    estateThenAck(workspace(L1, H1));
    start();

    // Created while the tunnel did not answer: the node's own resolvers, and nothing stale.
    awaitTrue(() -> !runsOf(lease(L1)).isEmpty());
    assertFalse(runOf(lease(L1)).contains("--dns"), runOf(lease(L1))::toString);
    created(lease(L1));
    inspected(L1, H1, "null", "<no value>");
    Inventory before =
        awaitInventory(i -> leaseOf(i, L1, r -> r.state() == LeaseState.RUNNING));
    assertEquals(List.of(), report(before, L1).resolvers());
    assertFalse(report(before, L1).resolversStale());

    // The tunnel answers now; once the cached choice runs out, the next look reports it stale.
    tunnelAnswers.set(true);
    clock.advance(NodeResolvers.CACHE_FOR.plusSeconds(1));
    Inventory stale = awaitInventory(i -> leaseOf(i, L1, LeaseReport::resolversStale));
    assertEquals(List.of(), report(stale, L1).resolvers());
    // Many looks later, still one WARN, and the lease untouched: stale is only reported.
    Thread.sleep(1_000);
    assertEquals(
        List.of(
            "system-runner's lease "
                + L1
                + " runs without the node tunnel resolver although 100.96.0.1 answers"),
        warnings);
    assertEquals(1, runsOf(lease(L1)).size(), docker.calls()::toString);
    assertFalse(touched("stop", lease(L1)), docker.calls()::toString);
    assertFalse(touched("rm", lease(L1)), docker.calls()::toString);

    // The owner raises the generation: the container goes, its volume stays, the run asks again.
    host.send(new Estate(List.of(workspace(L1, H1, 1)), List.of()));
    awaitTrue(() -> runsOf(lease(L1)).size() == 2);
    List<List<String>> calls = docker.calls().stream().map(FakeDocker::withoutConfig).toList();
    int removed = calls.lastIndexOf(List.of("rm", "-f", lease(L1)));
    assertTrue(
        calls.indexOf(List.of("stop", lease(L1))) >= 0 && removed > 0, "stopped and removed");
    List<String> again = runsOf(lease(L1)).get(1);
    assertTrue(calls.indexOf(FakeDocker.withoutConfig(again)) > removed, "created after the rm");
    int dns = again.indexOf("--dns");
    assertEquals(
        List.of("--dns", "100.96.0.1", "--dns", "192.168.188.1"),
        again.subList(dns, dns + 4),
        again::toString);
    assertTrue(labelsOf(again).contains("qits.system.runner.generation=1"), again::toString);
    assertTrue(docker.volumes().containsKey(work("ws-42")), "the work volume stays");
    assertTrue(
        docker.calls("volume").stream()
            .noneMatch(c -> c.contains("rm") && c.contains(work("ws-42"))),
        calls::toString);

    created(lease(L1));
    inspected(L1, H1, "[\"100.96.0.1\",\"192.168.188.1\"]", "1");
    Inventory refreshed =
        awaitInventory(
            i -> leaseOf(i, L1, r -> !r.resolvers().isEmpty() && !r.resolversStale()));
    assertEquals(List.of("100.96.0.1", "192.168.188.1"), report(refreshed, L1).resolvers());
    assertEquals(LeaseState.RUNNING, report(refreshed, L1).state());
    assertEquals(1, warnings.size(), warnings::toString);
  }

  @Test
  void aContainerWithoutAGenerationLabelIsNotRecreatedForAnEntryOfGenerationZero()
      throws Exception {
    seen(L1, "running", 0, "WORKSPACE", H1, mounts(work("ws-42")));
    // The line this runner's inspect reads off a container from before qits-2091.
    inspected(L1, H1, "null", "<no value>");
    estateThenAck(workspace(L1, H1));
    try (LogCapture log = LogCapture.start(SystemRunnerDomain.class)) {
      start();

      Inventory inventory = awaitInventory(i -> leaseOf(i, L1, r -> true));
      assertEquals(new LeaseReport(L1, LeaseState.RUNNING, H1, null, null), report(inventory, L1));
      awaitTrue(() -> runner.session().held().equals(List.of(L1)));
      // The first estate's own convergence, before the second comes: the inventory above can be
      // the Ack's, and only the newest estate to arrive is converged (qits-3601, qits-3678).
      awaitTrue(() -> convergences(log) >= 1);
      // A second estate converges the lease again: still nothing to do.
      host.send(new Estate(List.of(workspace(L1, H1)), List.of()));
      awaitTrue(() -> convergences(log) >= 2 && domain.quiescent());
      for (String verb : List.of("run", "start", "stop", "rm")) {
        assertFalse(touched(verb, lease(L1)), docker.calls()::toString);
      }
    }
  }

  /** How many estates the domain has converged: one INFO line each. */
  private static long convergences(LogCapture log) {
    return log.lines().stream().filter(l -> l.startsWith("INFO system-runner's estate:")).count();
  }

  /** The lease's container as the inspect answers it from now on, its dns and generation said. */
  private void inspected(String leaseId, String hash, String dnsJson, String generation)
      throws Exception {
    docker.answerFor(
        "inspect",
        lease(leaseId),
        0,
        "c-" + leaseId + "|running|0|" + leaseId + "|WORKSPACE|" + hash + "|"
            + mounts(work("ws-42")) + "|false|" + dnsJson + "|" + generation + "\n",
        "");
  }

  /**
   * Every WARN {@link SystemRunnerDomain} logs from now on, formatted; the handler goes with the
   * test.
   */
  private List<String> captureWarnings() {
    return captureWarnings(" runs without the ");
  }

  /** The WARNs {@link SystemRunnerDomain} logs from now on that contain {@code part}. */
  private List<String> captureWarnings(String part) {
    List<String> warnings = new java.util.concurrent.CopyOnWriteArrayList<>();
    java.util.logging.Logger logger =
        java.util.logging.Logger.getLogger(SystemRunnerDomain.class.getName());
    java.util.logging.Handler handler =
        new java.util.logging.Handler() {
          @Override
          public void publish(java.util.logging.LogRecord record) {
            if (record.getLevel().intValue() == java.util.logging.Level.WARNING.intValue()) {
              String text = formatted(record);
              if (text.contains(part)) {
                warnings.add(text);
              }
            }
          }

          @Override
          public void flush() {}

          @Override
          public void close() {}
        };
    logger.addHandler(handler);
    cleanups.add(() -> logger.removeHandler(handler));
    return warnings;
  }

  /** A record's text: jboss-logging's {@code warnf} hands the printf pattern and its arguments. */
  private static String formatted(java.util.logging.LogRecord record) {
    Object[] params = record.getParameters();
    String message = record.getMessage();
    return params == null || params.length == 0 ? message : String.format(message, params);
  }

  private static List<String> labelsOf(List<String> run) {
    List<String> labels = new ArrayList<>();
    for (int i = 0; i < run.size() - 1; i++) {
      if (run.get(i).equals("--label")) {
        labels.add(run.get(i + 1));
      }
    }
    return labels;
  }

  @Test
  void anImageBuildLeaseWhoseBuildPlaneCannotStartFailsAndRunsNothing() throws Exception {
    docker.answerFor("network-inspect", BUILD_NET, 0, "bridge\n", "");
    docker.answerFor("inspect", BUILDER, 0, "<no value>|running\n", "");
    estateThenAck(imageBuild(L1, H1));
    start();

    Inventory inventory =
        awaitInventory(i -> i.leases().stream().anyMatch(r -> r.state() == LeaseState.FAILED));
    assertTrue(report(inventory, L1).detail().contains("not this runner's builder"));
    assertTrue(runsOf(lease(L1)).isEmpty());
  }

  // ---- pulls off the converge lock (qits-1543) ---------------------------------------------------

  @Test
  void aLeaseWhoseImageIsMissingIsStartingWhileItPullsAndAnEndBesideItIsProcessedAtOnce()
      throws Exception {
    missing(WS_NEXT);
    docker.answerFor("pull", WS_NEXT, 0, "", "");
    docker.hang("pull+" + safe(WS_NEXT), 6);
    seen(L2, "running", 0, "IMAGE_BUILD", H1, noVolumeMounts());
    LeaseEntry ended =
        new LeaseEntry(L2, SlotType.IMAGE_BUILD, DesiredState.ENDED, null, H1, null, null);
    estateThenAck(workspace(L1, H1, "ws-42", WS_NEXT), ended);
    start();

    // The end comes after the pulling lease in the estate, and is done while the pull still hangs.
    awaitCall(calls -> has(calls, List.of("rm", "-f", lease(L2))));
    Inventory inventory =
        awaitInventory(
            i -> stateOf(i, L1) == LeaseState.STARTING && stateOf(i, L2) == LeaseState.ENDED);
    LeaseReport starting = report(inventory, L1);
    assertEquals(LeaseState.STARTING, starting.state());
    assertTrue(
        starting.detail().matches("pulling " + Pattern.quote(WS_NEXT) + " since \\S+Z"),
        starting.detail());
    // The Ack's own inventory goes out before the estate is handed over (qits-2513), so it reports
    // the node alone — L2's container — and L1 is reported from the estate's first inventory on.
    assertEquals(null, stateOf(host.all(Inventory.class).getFirst(), L1), "the Ack's inventory");
    assertEquals(
        List.of(starting.detail()),
        host.all(Inventory.class).stream()
            .filter(i -> stateOf(i, L1) != null)
            .map(i -> report(i, L1).detail())
            .filter(d -> d != null && d.startsWith("pulling "))
            .distinct()
            .toList(),
        "the same words in every inventory while the pull runs");
    awaitTrue(() -> docker.calls("pull").stream().anyMatch(c -> c.contains(WS_NEXT)));
    assertTrue(runsOf(lease(L1)).isEmpty(), "the convergence did not wait for the pull");

    // The pull lands: its end converges the estate again, with no new estate from the host.
    docker.answerFor("image-inspect", WS_NEXT, 0, "sha256:next\n", "");
    awaitTrue(() -> !runsOf(lease(L1)).isEmpty());
    assertEquals(WS_NEXT, runOf(lease(L1)).getLast());
  }

  @Test
  void twoLeasesOfOneMissingImageShareOnePullAndBothStartWhenItLands() throws Exception {
    missing(WS_NEXT);
    docker.answerFor("pull", WS_NEXT, 0, "", "");
    docker.hang("pull+" + safe(WS_NEXT), 2);
    estateThenAck(workspace(L1, H1, "ws-42", WS_NEXT), workspace(L2, H1, "ws-43", WS_NEXT));
    start();

    awaitTrue(() -> docker.calls("pull").stream().anyMatch(c -> c.contains(WS_NEXT)));
    awaitInventory(
        i -> stateOf(i, L1) == LeaseState.STARTING && stateOf(i, L2) == LeaseState.STARTING);
    assertTrue(runsOf(lease(L1)).isEmpty() && runsOf(lease(L2)).isEmpty(), "both wait");
    docker.answerFor("image-inspect", WS_NEXT, 0, "sha256:next\n", "");
    awaitTrue(() -> !runsOf(lease(L1)).isEmpty() && !runsOf(lease(L2)).isEmpty());
    assertEquals(
        1,
        docker.calls("pull").stream().filter(c -> c.contains(WS_NEXT)).count(),
        docker.calls()::toString);
  }

  @Test
  void aFailedPullFailsTheLeaseWithDockersWords() throws Exception {
    missing(WS_NEXT);
    docker.answerFor("pull", WS_NEXT, 1, "", "Error response from daemon: manifest unknown");
    estateThenAck(workspace(L1, H1, "ws-42", WS_NEXT));
    start();

    Inventory inventory = awaitInventory(i -> stateOf(i, L1) == LeaseState.FAILED);
    String detail = report(inventory, L1).detail();
    assertTrue(detail.startsWith("could not pull " + WS_NEXT + ": "), detail);
    assertTrue(detail.contains("manifest unknown"), detail);
    assertTrue(runsOf(lease(L1)).isEmpty());
  }

  @Test
  void aPullThatDoesNotAnswerWithinItsDeadlineFailsTheLeaseSayingSo() throws Exception {
    extraEnv.put(IDENTITY.env(RunnerSettings.PULL_TIMEOUT), "1");
    missing(WS_NEXT);
    docker.answerFor("pull", WS_NEXT, 0, "", "");
    docker.hang("pull+" + safe(WS_NEXT), 4);
    estateThenAck(workspace(L1, H1, "ws-42", WS_NEXT));
    start();

    Inventory inventory = awaitInventory(i -> stateOf(i, L1) == LeaseState.FAILED);
    String detail = report(inventory, L1).detail();
    assertTrue(detail.startsWith("could not pull " + WS_NEXT + ": "), detail);
    assertTrue(detail.contains("did not answer within 1s"), detail);
    assertTrue(runsOf(lease(L1)).isEmpty());
  }

  // ---- warm images (qits-1692) ------------------------------------------------------------------

  @Test
  void aMissingWarmImageStartsExactlyOnePullAndTheNextEstateIsConvergedWhileItRuns()
      throws Exception {
    missing(WARM);
    docker.answerFor("pull", WARM, 0, "", "");
    docker.hang("pull+" + safe(WARM), 6);
    seen(L1, "running", 0, "WORKSPACE", H1, mounts(work("ws-42")));
    seen(L2, "running", 0, "WORKSPACE", H1, mounts(work("ws-43")));
    estateThenAck(List.of(WARM), workspace(L1, H1), workspace(L2, H1, "ws-43", WS_IMAGE));
    start();

    awaitTrue(() -> pullsOf(WARM) == 1);
    awaitInventory(i -> stateOf(i, L1) == LeaseState.RUNNING);
    // The estate's convergence returned at once: the next one ends a lease while the pull hangs.
    LeaseEntry ended =
        new LeaseEntry(L2, SlotType.WORKSPACE, DesiredState.ENDED, null, H1, "ws-43", null);
    host.send(new Estate(List.of(workspace(L1, H1), ended), List.of(), List.of(WARM)));
    awaitCall(calls -> has(calls, List.of("rm", "-f", lease(L2))));
    Thread.sleep(300);
    assertEquals(1, pullsOf(WARM), "one pull per reference: " + docker.calls());
    assertTrue(runsOf(lease(L1)).isEmpty(), "a running lease is left alone");
  }

  @Test
  void aLeaseNeverWaitsBehindAWarmPullAndSharesTheOneOfItsOwnImage() throws Exception {
    for (String image : List.of(WARM, WARM2, WS_NEXT)) {
      missing(image);
      docker.answerFor("pull", image, 0, "", "");
      docker.hang("pull+" + safe(image), 8);
    }
    estateThenAck(List.of(WARM, WARM2));
    start();

    // The warm pool pulls one image at a time: WARM hangs, WARM2 waits its turn.
    awaitTrue(() -> pullsOf(WARM) == 1);
    Thread.sleep(300);
    assertEquals(0, pullsOf(WARM2), "warm pulls run one at a time: " + docker.calls());

    // Leases of a fresh image, of the queued warm image and of the in-flight one.
    String l3 = "0b7c1d2e-3f40-4a5b-8c6d-7e8f90a1b2c3";
    host.send(
        new Estate(
            List.of(
                workspace(L1, H1, "ws-42", WS_NEXT),
                workspace(L2, H1, "ws-43", WARM2),
                workspace(l3, H1, "ws-44", WARM)),
            List.of(),
            List.of(WARM, WARM2)));
    long sent = System.nanoTime();
    awaitTrue(() -> pullsOf(WS_NEXT) == 1 && pullsOf(WARM2) == 1);
    assertTrue(
        System.nanoTime() - sent < TimeUnit.SECONDS.toNanos(5),
        "the lease pulls started while the warm pull still hangs");
    awaitInventory(
        i ->
            stateOf(i, L1) == LeaseState.STARTING
                && stateOf(i, L2) == LeaseState.STARTING
                && stateOf(i, l3) == LeaseState.STARTING);
    assertEquals(1, pullsOf(WARM), "the lease shares the in-flight warm pull: " + docker.calls());
    assertEquals(1, pullsOf(WARM2), "a queued warm pull is the lease's now: " + docker.calls());
  }

  @Test
  void theKeptEstatesWarmImagesArePulledAgainAtTheAckOfANewConnection() throws Exception {
    missing(WARM);
    docker.answerFor("pull", WARM, 1, "", "Error response from daemon: connection refused");
    AtomicInteger hellos = new AtomicInteger();
    host.script =
        (h, message) -> {
          if (message instanceof Hello) {
            h.send(new Ack(IDENTITY.capabilityVersion(), 2, null, ACK.extensions()));
            if (hellos.incrementAndGet() == 1) {
              h.send(new Estate(List.of(), List.of(), List.of(WARM)));
            }
          }
        };
    start();
    awaitTrue(() -> pullsOf(WARM) >= 1);
    // Settled, its failure kept until the next estate: the first connection's own Ack, which runs
    // concurrently with its estate, tries again only a warm pull an earlier connection failed.
    awaitTrue(() -> domain.pullingSince(WARM).isEmpty());
    Thread.sleep(300);
    assertEquals(1, pullsOf(WARM), "one pull on the first connection: " + docker.calls());

    // The reconnect's Ack warms the kept estate's images, before any estate on the new socket —
    // once the failure's pause is over (qits-3604).
    docker.answerFor("pull", WARM, 0, "", "");
    clock.advance(ImagePulls.FIRST_PULL_RETRY);
    host.closeSocket(1001, "going away");
    awaitTrue(() -> hellos.get() == 2);
    awaitTrue(() -> pullsOf(WARM) == 2);
  }

  @Test
  void aWarmPullTheFirstEstateFailedIsNotPulledAgainByThatConnectionsLateAck() throws Exception {
    missing(WARM);
    docker.answerFor("pull", WARM, 1, "", "Error response from daemon: connection refused");
    // The Ack's node volumes take a second each, so the estate's warm pull fails before the Ack
    // reaches its pre-pulls: the order the runtime's concurrent dispatch may always take.
    docker.hang("volume-create", 1);
    host.script =
        (h, message) -> {
          if (message instanceof Hello) {
            h.send(new Ack(IDENTITY.capabilityVersion(), 2, null, ACK.extensions()));
            h.send(new Estate(List.of(), List.of(), List.of(WARM)));
          }
        };
    start();

    awaitTrue(() -> pullsOf(WARM) >= 1);
    awaitTrue(() -> domain.pullingSince(WARM).isEmpty());
    // The Ack has made its node volumes and reached its pre-pulls: its warm of the kept estate
    // asks whether the image is on the node — the estate's own warm asked first.
    awaitTrue(
        () ->
            docker.calls("image").stream()
                    .filter(c -> c.contains("inspect") && c.contains(WARM))
                    .count()
                >= 2);
    Thread.sleep(500);
    assertEquals(1, pullsOf(WARM), "one pull on one connection: " + docker.calls());
  }

  /**
   * qits-4266: a warm pull that would leave the disk less than its reserve is not started, and is
   * started from the first estate after the disk has room again.
   */
  @Test
  void aWarmPullThatWouldCutIntoTheDiskReserveIsNotStartedUntilTheDiskHasRoom() throws Exception {
    java.util.concurrent.atomic.AtomicLong free =
        new java.util.concurrent.atomic.AtomicLong(21 * PullRoom.GIB);
    pullRoom =
        new PullRoom(
            new PullRoom.Disk() {
              @Override
              public java.util.OptionalLong free() {
                return java.util.OptionalLong.of(free.get());
              }

              @Override
              public java.util.OptionalLong total() {
                return java.util.OptionalLong.of(100 * PullRoom.GIB);
              }
            },
            image -> java.util.OptionalLong.of(4 * PullRoom.GIB),
            PullRoom.DEFAULT_RESERVE);
    missing(WARM);
    docker.answerFor("pull", WARM, 0, "", "");
    estateThenAck(List.of(WARM));
    start();

    awaitTrue(() -> docker.calls("image").stream().anyMatch(c -> c.contains(WARM)));
    Thread.sleep(300);
    assertEquals(0, pullsOf(WARM), "21 - 4 GiB is below the 20 GiB reserve: " + docker.calls());

    free.set(30 * PullRoom.GIB);
    host.send(new Estate(List.of(), List.of(), List.of(WARM)));
    awaitTrue(() -> pullsOf(WARM) == 1);
  }

  @Test
  void aWarmImageAlreadyOnTheNodeStartsNoPull() throws Exception {
    docker.answerFor("image-inspect", WARM, 0, "sha256:warm\n", "");
    estateThenAck(List.of(WARM));
    start();

    awaitTrue(() -> docker.calls("image").stream().anyMatch(c -> c.contains(WARM)));
    Thread.sleep(300);
    assertEquals(0, pullsOf(WARM), docker.calls()::toString);
  }

  @Test
  void aFailedWarmPullFailsNoLeaseAndIsTriedAgainOnlyFromTheNextEstate() throws Exception {
    missing(WARM);
    docker.answerFor("pull", WARM, 1, "", "Error response from daemon: manifest unknown");
    seen(L1, "running", 0, "WORKSPACE", H1, mounts(work("ws-42")));
    estateThenAck(List.of(WARM), workspace(L1, H1));
    start();

    awaitTrue(() -> pullsOf(WARM) == 1);
    // Settled before the clock moves: docker is called before the failure is kept, and a failure
    // kept after the advance would start its pause there, so the next estate would fall inside it.
    awaitTrue(() -> domain.pullingSince(WARM).isEmpty());
    Thread.sleep(500);
    assertEquals(1, pullsOf(WARM), "no retry loop without an estate");
    // The next estate after the failure's pause (qits-3604) tries it again.
    clock.advance(ImagePulls.FIRST_PULL_RETRY);
    host.send(new Estate(List.of(workspace(L1, H1)), List.of(), List.of(WARM)));
    awaitTrue(() -> pullsOf(WARM) == 2);
    awaitInventory(i -> stateOf(i, L1) == LeaseState.RUNNING);
    assertTrue(
        host.all(Inventory.class).stream()
            .flatMap(i -> i.leases().stream())
            .noneMatch(r -> r.state() == LeaseState.FAILED),
        "a warm pull fails no lease");
  }

  @Test
  void theOldLeaseImagesPassKeepsTheEstatesWarmImages() throws Exception {
    String old = REGISTRY + "workspace:2026.1001.1";
    docker.answerFor("image-inspect", WS_IMAGE, 0, "sha256:aaaa\n", "");
    docker.answerFor("image-inspect", WARM, 0, "sha256:bbbb\n", "");
    docker.answer(
        "image-ls",
        0,
        WS_IMAGE + "|sha256:aaaa\n" + WARM + "|sha256:bbbb\n" + old + "|sha256:cccc\n",
        "");
    estateThenAck(List.of(WARM));
    start();

    awaitTrue(() -> domain.currentImages().contains(WARM));
    // The runtime starts its housekeeping — this pass among it — at the first Ack, in the same
    // instant it hands the estate over (qits-2513), so its own first pass runs beside this one.
    // Its last call is the removal of the old tag: wait for it, and judge only this pass's calls.
    awaitCall(calls -> has(calls, List.of("image", "rm", old)));
    int before = docker.calls().size();
    new LeaseImagesPass(
            new RunnerDocker(IDENTITY, docker.binary(), Duration.ofSeconds(10)),
            domain::currentImages)
        .run(
            new HousekeepingContext(
                IDENTITY,
                TARGET,
                null,
                null,
                Duration.ofSeconds(10),
                state,
                Clock.systemUTC(),
                Logger.getLogger(EstateReconcileTest.class)));
    List<List<String>> removed =
        docker.calls().stream()
            .skip(before)
            .map(FakeDocker::withoutConfig)
            .filter(c -> c.size() > 1 && c.get(0).equals("image") && c.get(1).equals("rm"))
            .toList();
    assertEquals(List.of(List.of("image", "rm", old)), removed, docker.calls()::toString);
  }

  @Test
  void anImageBuildLeaseIsStartingWhileTheBuilderImagePullsThenRunsOnceItLands() throws Exception {
    docker.answerFor("network-inspect", BUILD_NET, 1, "", "Error: No such network: " + BUILD_NET);
    docker.answerFor("inspect", BUILDER, 1, "", "Error: No such object: " + BUILDER);
    missing(BuildkitSettings.DEFAULT_IMAGE);
    docker.answerFor("pull", BuildkitSettings.DEFAULT_IMAGE, 0, "", "");
    docker.hang("pull+" + safe(BuildkitSettings.DEFAULT_IMAGE), 3);
    estateThenAck(imageBuild(L1, H1));
    start();

    awaitInventory(i -> stateOf(i, L1) == LeaseState.STARTING);
    awaitCall(calls -> has(calls, List.of("pull", BuildkitSettings.DEFAULT_IMAGE)));
    assertTrue(runsOf(lease(L1)).isEmpty(), "no image build runs before its builder");
    assertTrue(runsOf(BUILDER).isEmpty(), "the builder waits for its image");

    docker.answerFor("image-inspect", BuildkitSettings.DEFAULT_IMAGE, 0, "sha256:bk\n", "");
    awaitTrue(() -> !runsOf(lease(L1)).isEmpty());
    assertFalse(runsOf(BUILDER).isEmpty());
    assertEquals(
        1,
        docker.calls("pull").stream().filter(c -> c.contains(BuildkitSettings.DEFAULT_IMAGE)).count(),
        "one pull of the builder: " + docker.calls());
  }

  @Test
  void anEndedImageBuildLeaseIsRemovedAndTheBuilderStays() throws Exception {
    seen(L1, "running", 0, "IMAGE_BUILD", H1, noVolumeMounts());
    LeaseEntry ended =
        new LeaseEntry(L1, SlotType.IMAGE_BUILD, DesiredState.ENDED, null, H1, null, null);
    estateThenAck(ended);
    start();

    awaitCall(calls -> has(calls, List.of("rm", "-f", lease(L1))));
    assertFalse(touched("rm", BUILDER));
    assertFalse(touched("stop", BUILDER));
  }

  @Test
  void aSpecEnvCollidingWithAPolicyKeyFailsTheLeaseNamingTheKey() throws Exception {
    Map<String, String> env = env();
    env.put("HOME", "/root");
    estateThenAck(
        new LeaseEntry(
            L1, SlotType.DESK, DesiredState.RUNNING, spec(DESK_IMAGE, env), H1, "desk-" + DESK_ID, null));
    start();

    Inventory inventory =
        awaitInventory(i -> i.leases().stream().anyMatch(r -> r.state() == LeaseState.FAILED));
    LeaseReport failed = report(inventory, L1);
    assertEquals(LeaseState.FAILED, failed.state());
    assertTrue(failed.detail().contains("HOME"), failed.detail());
    assertTrue(runsOf(lease(L1)).isEmpty());
  }

  // ---- purges -----------------------------------------------------------------------------------

  @Test
  void aPurgeRemovesAnOwnWorkVolumeOrARetiredOneAndNothingElse() throws Exception {
    docker.volume(work("ws-9"), Map.of("qits.system.runner", TARGET));
    docker.volume(OLD_WS, Map.of());
    docker.volume("qits_shared_dot_claude", Map.of());
    docker.volume("qits-system-runner-work-ws-9-ffffffff", Map.of());
    host.script =
        (h, message) -> {
          if (message instanceof Hello) {
            h.send(new Ack(IDENTITY.capabilityVersion(), 2, null, ACK.extensions()));
            h.send(
                new Estate(
                    List.of(),
                    List.of(
                        work("ws-9"),
                        OLD_WS,
                        "qits_shared_dot_claude",
                        "qits-system-runner-work-ws-9-ffffffff")));
          }
        };
    start();

    awaitTrue(() -> !docker.volumes().containsKey(work("ws-9")));
    awaitTrue(() -> !docker.volumes().containsKey(OLD_WS));
    assertTrue(docker.volumes().containsKey("qits_shared_dot_claude"));
    assertTrue(docker.volumes().containsKey("qits-system-runner-work-ws-9-ffffffff"), "another target's");
  }

  // ---- login and health -------------------------------------------------------------------------

  @Test
  void theLoginIsProbedAtTheAckWithTheProbeImageAndTheHealthCheckReportsIt() throws Exception {
    estateThenAck();
    start();

    LoginState login = host.await(LoginState.class);
    assertEquals(LoginPresence.PRESENT, login.claude());
    assertEquals(LoginPresence.PRESENT, login.kimi());
    assertEquals(DOT_CLAUDE, login.volume());
    assertTrue(
        docker.calls("run").stream().anyMatch(c -> c.contains(WS_IMAGE) && c.contains("claude")));

    host.send(new HealthCheck("req-1"));
    HealthChecked checked = host.await(HealthChecked.class);
    assertEquals("req-1", checked.requestId());
    assertEquals(
        List.of(
            "docker",
            "nodeInventory",
            "login",
            "session",
            "buildkit",
            "network",
            "resolvers",
            "nodeMirror"),
        checked.checks().stream().map(c -> c.name()).toList());
    assertTrue(checked.checks().get(2).ok(), "login reports, never fails");
    assertEquals(DOT_CLAUDE, checked.checks().get(2).data().get("volume"));
  }

  @Test
  void aDockerFrameIsAnsweredWithExactlyOneDockerResultOffTheSocketsThread() throws Exception {
    estateThenAck();
    start();
    host.await(LoginState.class);

    UUID id = UUID.randomUUID();
    host.send(new Docker(id, DockerOp.INSPECT_CONTAINER, "postgres", null, null, null, null));
    DockerResult result = host.await(DockerResult.class);
    assertEquals(
        DockerResult.of(id, DockerStatus.NOT_FOUND, "no container postgres of this target"),
        result);
    assertTrue(
        docker.calls().stream().noneMatch(c -> c.contains("postgres")), "never asked docker");
  }

  /**
   * qits-1593 end to end: a {@code signIn} forks the login through the real process seam — the
   * fake docker prints kimi's measured transcript and exits 0 — and the host reads its progress,
   * then a fresh {@code loginState}.
   */
  @Test
  void aSignInRunsTheLoginOnTheTargetAndRelaysItsProgressThenTheLoginState() throws Exception {
    docker.answerFor(
        "run",
        "login",
        0,
        "Opening browser for Kimi device login:"
            + " https://www.kimi.com/code/authorize_device?user_code=ABCD-1234\n"
            + "If the browser did not open, paste the URL above and enter code: ABCD-1234\n"
            + "Code expires in 1800s.\nWaiting for authorization to complete...\n",
        "");
    estateThenAck();
    start();
    host.await(LoginState.class);

    host.send(new SignIn("s-1", "kimi"));

    SignInProgress done = host.await(SignInProgress.class, 3);
    assertEquals(
        List.of(SignInState.STARTING, SignInState.AWAITING_BROWSER, SignInState.SUCCEEDED),
        host.all(SignInProgress.class).stream().map(SignInProgress::state).toList());
    SignInProgress awaiting = host.all(SignInProgress.class).get(1);
    assertEquals(
        "https://www.kimi.com/code/authorize_device?user_code=ABCD-1234", awaiting.url());
    assertEquals("ABCD-1234", awaiting.userCode());
    assertEquals("s-1", done.signInId());
    host.await(LoginState.class, 2);
    List<String> login = runOf("qits-system-runner-sign-in-kimi-r1");
    assertEquals(
        List.of("run", "--rm", "--name", "qits-system-runner-sign-in-kimi-r1", "-i"),
        login.subList(0, 5));
    assertFalse(login.contains("--label"), "the reconcile must never take a sign-in");
  }

  /**
   * qits-1576: a host whose user namespace maps fewer uids/gids than the full 32-bit space is
   * healthy. There is no {@code idRange} check to fail it, and the hello carries no {@code idRange}
   * capability to feed one.
   */
  @Test
  void aNarrowUserNamespaceNeverFailsTheHealthCheckBecauseThereIsNoIdRangeCheck() throws Exception {
    estateThenAck();
    start();

    Hello hello = host.await(Hello.class);
    @SuppressWarnings("unchecked")
    Map<String, Object> capabilities =
        (Map<String, Object>) CODEC.encode(hello).get("capabilities");
    assertFalse(capabilities.containsKey("idRange"), capabilities.toString());

    host.send(new HealthCheck("req-1576"));
    HealthChecked checked = host.await(HealthChecked.class);
    assertEquals("req-1576", checked.requestId());
    assertTrue(
        checked.checks().stream().noneMatch(c -> c.name().equals("idRange")),
        checked.checks().toString());
    // docker and nodeInventory are the toolkit's and read a docker the fake does not script; every
    // check this runner registers itself is ok, so nothing the domain adds can fail a narrow host.
    assertTrue(
        checked.checks().stream()
            .filter(c -> List.of("login", "session", "buildkit", "network").contains(c.name()))
            .allMatch(c -> c.ok()),
        checked.checks().toString());
  }

  @Test
  void beforeAnyEstateNothingIsRemoved() throws Exception {
    seen(L1, "running", 0, "WORKSPACE", H1, mounts(work("ws-42")));
    host.script =
        (h, message) -> {
          if (message instanceof Hello) {
            h.send(new Ack(IDENTITY.capabilityVersion(), 2, null, ACK.extensions()));
          }
        };
    start();

    awaitInventory(i -> i.leases().stream().anyMatch(r -> r.leaseId().equals(L1)));
    assertFalse(touched("rm", lease(L1)));
    assertFalse(touched("stop", lease(L1)));
  }

  // ---- the first-run keys before an agent lease (qits-2088) ------------------------------------

  /** The probe reads claude UNKNOWN, so it merges nothing: every first-run run is the launcher's. */
  private void probeMergesNothing() throws Exception {
    docker.answerFor("run", "status", 125, "", "docker: Error response from daemon: no space left");
  }

  @Test
  void aWorkspaceAndADeskLeaseHaveTheFirstRunKeysMadeSureOfBeforeTheyRun() throws Exception {
    probeMergesNothing();
    estateThenAck(workspace(L1, H1), desk(L2, H1));
    start();

    awaitTrue(() -> !runsOf(lease(L1)).isEmpty() && !runsOf(lease(L2)).isEmpty());
    List<List<String>> calls = docker.calls();
    List<List<String>> checks =
        calls.stream().filter(c -> c.contains("run") && c.getLast().equals("check")).toList();
    assertEquals(2, checks.size(), "one check per agent lease: " + calls);
    for (List<String> check : checks) {
      assertTrue(check.contains(DOT_CLAUDE + ":/claude-home"), check::toString);
      assertTrue(check.contains(WS_IMAGE), "the probe image, on the node: " + check);
    }
    assertTrue(calls.indexOf(checks.get(0)) < calls.indexOf(runOf(lease(L1))), calls::toString);
    assertTrue(calls.indexOf(checks.get(1)) < calls.indexOf(runOf(lease(L2))), calls::toString);
  }

  @Test
  void aFirstRunMergeThatFailsNeverFailsTheLease() throws Exception {
    probeMergesNothing();
    docker.answerFor("run", "check", 1, "", "");
    docker.answerFor("run", "apply", 1, "", "qits-first-run: the first-run keys are still missing");
    estateThenAck(workspace(L1, H1));
    start();

    awaitTrue(() -> !runsOf(lease(L1)).isEmpty());
    List<List<String>> calls = docker.calls();
    List<String> apply =
        calls.stream()
            .filter(c -> c.contains("run") && c.getLast().equals("apply"))
            .findFirst()
            .orElseThrow(() -> new AssertionError(calls));
    assertTrue(calls.indexOf(apply) < calls.indexOf(runOf(lease(L1))), "merged, failed, run anyway");
    assertTrue(
        host.all(Inventory.class).stream()
            .noneMatch(i -> leaseOf(i, L1, r -> r.state() == LeaseState.FAILED)),
        host.all(Inventory.class)::toString);
  }

  @Test
  void anImageBuildLeaseNeverRunsTheFirstRunKeys() throws Exception {
    probeMergesNothing();
    docker.answerFor("network-inspect", BUILD_NET, 1, "", "Error: No such network: " + BUILD_NET);
    docker.answerFor("inspect", BUILDER, 1, "", "Error: No such object: " + BUILDER);
    estateThenAck(imageBuild(L1, H1));
    start();

    awaitTrue(() -> !runsOf(lease(L1)).isEmpty());
    assertTrue(
        docker.calls("run").stream().noneMatch(c -> c.contains(ClaudeFirstRun.SCRIPT)),
        docker.calls()::toString);
  }

  // ---- a reinstall keeps the node volumes (qits-2088) -------------------------------------------

  /**
   * qits-2088: a target installed with {@code …_CREDENTIAL_VOLUME} and reinstalled from a
   * rotate-token line, which names no volume. The second runner, on the same state volume, mounts
   * what the first recorded: no derived credential volume is made, the hello names the external
   * one, the running lease is not recreated onto an empty {@code /claude-home}, and the login reads
   * PRESENT off the external volume.
   */
  @Test
  void aReinstallWithoutTheVolumeVariablesKeepsTheRecordedCredentialVolumeAndItsLease()
      throws Exception {
    String ext = "ext-dot-claude";
    docker.volume(ext, Map.of());
    docker.answerFor("volume-inspect", ext, 0, ext + "\n", "");
    String extMounts =
        new TargetVolumes(
                IDENTITY,
                TARGET,
                new ExternalVolumes(Optional.of(ext), Optional.empty(), Optional.empty()))
            .mountsHash(work("ws-42"));
    seen(L1, "running", 0, "WORKSPACE", H1, extMounts);
    estateThenAck(workspace(L1, H1));
    extraEnv.put(IDENTITY.env(ExternalVolumes.CREDENTIAL_VOLUME), ext);
    start();
    assertEquals(
        ext,
        SystemRunnerCapabilities.of(host.await(Hello.class).capabilities()).credentialVolume());
    awaitTrue(() -> runner.session().held().equals(List.of(L1)));
    assertEquals(ext, host.await(LoginState.class).volume());

    // The reinstall: the old runner goes, the new one starts on the same state dir, no variable.
    runner.stop(RunnerExit.OK);
    exit.get(30, TimeUnit.SECONDS);
    runner = null;
    domain.close();
    domain = null;
    extraEnv.clear();
    int hellos = host.all(Hello.class).size();
    int logins = host.all(LoginState.class).size();
    int inventories = host.all(Inventory.class).size();
    start();

    Hello again = host.await(Hello.class, hellos + 1);
    assertEquals(ext, SystemRunnerCapabilities.of(again.capabilities()).credentialVolume());
    LoginState login = host.await(LoginState.class, logins + 1);
    assertEquals(ext, login.volume());
    assertEquals(LoginPresence.PRESENT, login.claude());
    Predicate<Inventory> running = i -> leaseOf(i, L1, r -> r.state() == LeaseState.RUNNING);
    awaitTrue(() -> host.all(Inventory.class).stream().skip(inventories).anyMatch(running));
    Inventory inventory =
        host.all(Inventory.class).stream().skip(inventories).filter(running).findFirst().get();
    assertEquals(new LeaseReport(L1, LeaseState.RUNNING, H1, null, null), report(inventory, L1));
    awaitTrue(() -> runner.session().held().equals(List.of(L1)));
    for (String verb : List.of("run", "start", "stop", "rm")) {
      assertFalse(touched(verb, lease(L1)), docker.calls()::toString);
    }
    assertFalse(docker.volumes().containsKey(DOT_CLAUDE), "no derived credential volume");
    assertTrue(
        docker.calls().stream().noneMatch(c -> c.contains(DOT_CLAUDE + ":/claude-home")),
        "nothing mounted the derived one: " + docker.calls());
    assertTrue(docker.volumes().containsKey(M2), "the caches stay the runner's own");
    assertEquals(
        "{\n  \"credential\" : \"ext-dot-claude\",\n  \"m2\" : null,\n  \"pnpm\" : null\n}\n",
        Files.readString(state.resolve(NodeVolumeRecord.FILE)));
  }

  // ---- the runner, the host's scripts and the node -------------------------------------------------

  private void start() throws Exception {
    Map<String, String> env = new HashMap<>();
    env.put(IDENTITY.env(RunnerSettings.URL), host.base());
    env.put(IDENTITY.env(RunnerSettings.ID), TARGET);
    env.put(IDENTITY.env(RunnerSettings.REGISTRATION_TOKEN), "token-1");
    env.put(IDENTITY.env(RunnerSettings.STATE_DIR), state.toString());
    env.put(IDENTITY.env(RunnerSettings.SLOTS), "2");
    env.put(IDENTITY.env(RunnerSettings.DOCKER_BINARY), docker.binary());
    env.put(IDENTITY.env(RunnerSettings.DOCKER_TIMEOUT), "10");
    env.putAll(extraEnv);
    RunnerSettings settings =
        RunnerSettings.parse(IDENTITY, env::get)
            .withTiming(new RunnerSettings.Timing(10_000, 50, 200, 5_000, 300_000, 5));
    domain =
        new SystemRunnerDomain(
            settings,
            // Main's own resolution: the variables, else the record in the state volume (qits-2088).
            NodeVolumeRecord.resolve(IDENTITY, settings, env::get),
            BuildkitSettings.DEFAULTS,
            cgroups,
            new SystemRunnerDomain.Timing(
                lookEvery, Duration.ofSeconds(60), Duration.ofSeconds(60)),
            clock,
            SignInProcesses.FORKED,
            resolvConf,
            tunnelProbe);
    domain.beforeAck(beforeAck);
    domain.kvmProbe(kvm);
    if (pullRoom != null) {
      domain.pullRoom(pullRoom);
    }
    if (mirrorHelper != null) {
      domain.mirrorHelperImage(mirrorHelper);
    }
    runner =
        new RunnerRuntime<>(
            vertx,
            IDENTITY,
            settings,
            domain,
            new HostFacts(true, "amd64", "linux"),
            telemetry,
            new RunnerRuntime.NodeOptions(
                Optional.of(SELF),
                new SelfUpdate.Settings(100, 400, 3_000, 400, 50),
                new Decommission.Settings(200, 20, 2),
                new Housekeeping.Settings(TimeUnit.HOURS.toMillis(6)),
                Clock.systemUTC()));
    exit = CompletableFuture.supplyAsync(runner::run);
  }

  /** Ack every Hello with the slot and probe images, then the estate right after it. */
  private void estateThenAck(LeaseEntry... leases) {
    host.script =
        (h, message) -> {
          if (message instanceof Hello) {
            h.send(new Ack(IDENTITY.capabilityVersion(), 2, null, ACK.extensions()));
            h.send(new Estate(List.of(leases), List.of()));
          }
        };
  }

  /** {@link #estateThenAck(LeaseEntry...)}, the estate naming these images to keep warm. */
  private void estateThenAck(List<String> warm, LeaseEntry... leases) {
    host.script =
        (h, message) -> {
          if (message instanceof Hello) {
            h.send(new Ack(IDENTITY.capabilityVersion(), 2, null, ACK.extensions()));
            h.send(new Estate(List.of(leases), List.of(), warm));
          }
        };
  }

  private long pullsOf(String image) {
    return docker.calls("pull").stream().filter(c -> c.contains(image)).count();
  }

  private static Map<String, String> env() {
    Map<String, String> env = new LinkedHashMap<>();
    env.put("TZ", "UTC");
    env.put("QITS_TOKEN", "qits_tok_LEASE");
    return env;
  }

  private static LeaseSpec spec(String image, Map<String, String> env) {
    return new LeaseSpec(image, env, "1000", new Limits("4g", "4g", 512L, "2", 800));
  }

  private static LeaseEntry workspace(String leaseId, String hash) {
    return new LeaseEntry(
        leaseId, SlotType.WORKSPACE, DesiredState.RUNNING, spec(WS_IMAGE, env()), hash, "ws-42", null);
  }

  private static LeaseEntry workspace(String leaseId, String hash, long generation) {
    return new LeaseEntry(
        leaseId,
        SlotType.WORKSPACE,
        DesiredState.RUNNING,
        spec(WS_IMAGE, env()),
        hash,
        "ws-42",
        null,
        generation);
  }

  private static LeaseEntry workspace(String leaseId, String hash, String workKey, String image) {
    return new LeaseEntry(
        leaseId, SlotType.WORKSPACE, DesiredState.RUNNING, spec(image, env()), hash, workKey, null);
  }

  private static LeaseEntry desk(String leaseId, String hash) {
    return new LeaseEntry(
        leaseId,
        SlotType.DESK,
        DesiredState.RUNNING,
        spec(DESK_IMAGE, env()),
        hash,
        "desk-" + DESK_ID,
        null);
  }

  /** An image build from the git host (qits-3952): the build plane's lease, with no volume. */
  private static LeaseEntry imageBuild(String leaseId, String hash) {
    Map<String, String> env = env();
    env.put(SystemRunnerProtocol.IMAGE_BUILD_GIT_URL, "https://githost.example/git/p/qits-x-service");
    env.put(SystemRunnerProtocol.IMAGE_BUILD_GIT_SHA, "0123456789abcdef0123456789abcdef01234567");
    env.put(SystemRunnerProtocol.IMAGE_BUILD_GIT_TOKEN, "tok");
    return new LeaseEntry(
        leaseId,
        SlotType.IMAGE_BUILD,
        DesiredState.RUNNING,
        new LeaseSpec(RELEASE_IMAGE, env, "1001", new Limits("4g", "4g", 512L, "2", 800)),
        hash,
        null,
        null,
        0,
        null,
        null,
        new LeaseRepository("p", "qits-x-service"),
        new ImageBuild(
            null, ".", "docker", "Dockerfile", null, "registry.example:5000/qits/x:1", true, null,
            Map.of()));
  }

  private static LeaseEntry release(String leaseId, String hash) {
    Map<String, String> env = env();
    env.put("QITS_RELEASE_STEP", STEP);
    return new LeaseEntry(
        leaseId,
        SlotType.RELEASE,
        DesiredState.RUNNING,
        new LeaseSpec(RELEASE_IMAGE, env, "1001", new Limits("4000m", null, null, null, null)),
        hash,
        RR,
        null);
  }

  private static String releaseMounts(String workVolume) {
    return new TargetVolumes(IDENTITY, TARGET, ExternalVolumes.NONE)
        .mountsHash(SlotPolicy.RELEASE, workVolume);
  }

  private static String noVolumeMounts() {
    return new TargetVolumes(IDENTITY, TARGET, ExternalVolumes.NONE)
        .mountsHash(SlotPolicy.IMAGE_BUILD_GIT, null);
  }

  private static String lease(String leaseId) {
    return "qits-system-runner-lease-" + leaseId + "-r1";
  }

  private static String work(String key) {
    return "qits-system-runner-work-" + key + "-r1";
  }

  private static String mounts(String workVolume) {
    return new TargetVolumes(IDENTITY, TARGET, ExternalVolumes.NONE).mountsHash(workVolume);
  }

  /** The lease's container on the node, as docker's inspect answers it from now on. */
  /**
   * FakeDocker models {@code run}, not {@code create}: put the container a lease's create made into
   * its state, with the create's labels, so a later {@code ps} lists it.
   */
  private void created(String name) throws Exception {
    awaitCall(calls -> has(calls, List.of("start", name)));
    List<String> create = runsOf(name).getLast();
    Map<String, String> labels = new HashMap<>();
    for (int i = 0; i + 1 < create.size(); i++) {
      if (create.get(i).equals("--label")) {
        String[] kv = create.get(i + 1).split("=", 2);
        labels.put(kv[0], kv.length > 1 ? kv[1] : "");
      }
    }
    docker.container(name, labels);
  }

  private void seen(
      String leaseId, String status, int exitCode, String slotType, String specHash, String mounts)
      throws Exception {
    Map<String, String> labels = new HashMap<>();
    labels.put("qits.system.runner", TARGET);
    labels.put("qits.system.runner.lease", leaseId);
    labels.put("qits.system.runner.slot-type", slotType);
    labels.put("qits.system.runner.spec-hash", specHash);
    labels.put("qits.system.runner.mounts", mounts);
    docker.container(lease(leaseId), labels);
    docker.answerFor(
        "inspect",
        lease(leaseId),
        0,
        "c-" + leaseId + "|" + status + "|" + exitCode + "|" + leaseId + "|" + slotType + "|"
            + specHash + "|" + mounts + "\n",
        "");
  }

  private Inventory awaitInventory(Predicate<Inventory> condition) throws InterruptedException {
    awaitTrue(() -> host.all(Inventory.class).stream().anyMatch(condition));
    List<Inventory> all = new ArrayList<>(host.all(Inventory.class));
    return all.stream().filter(condition).reduce((a, b) -> b).orElseThrow();
  }

  private static boolean leaseOf(
      Inventory inventory, String leaseId, Predicate<LeaseReport> condition) {
    return inventory.leases().stream()
        .anyMatch(r -> r.leaseId().equals(leaseId) && condition.test(r));
  }

  private static LeaseState stateOf(Inventory inventory, String leaseId) {
    return inventory.leases().stream()
        .filter(r -> r.leaseId().equals(leaseId))
        .map(LeaseReport::state)
        .findFirst()
        .orElse(null);
  }

  /** {@code image} is not on the node: docker's inspect of it says so. */
  private void missing(String image) throws Exception {
    docker.answerFor("image-inspect", image, 1, "", "Error: No such image: " + image);
  }

  /** FakeDocker's spelling of an object in an answer key. */
  private static String safe(String object) {
    return object.replaceAll("[^A-Za-z0-9._-]", "_");
  }

  private static LeaseReport report(Inventory inventory, String leaseId) {
    return inventory.leases().stream()
        .filter(r -> r.leaseId().equals(leaseId))
        .findFirst()
        .orElseThrow(() -> new AssertionError("no " + leaseId + " in " + inventory));
  }

  /** The calls that make {@code name}: a lease's {@code create} (qits-2270), else a {@code run}. */
  private List<List<String>> runsOf(String name) {
    return docker.calls().stream()
        .map(FakeDocker::withoutConfig)
        .filter(c -> !c.isEmpty() && (c.getFirst().equals("create") || c.getFirst().equals("run")))
        .filter(c -> c.contains(name))
        .toList();
  }

  private List<String> runOf(String name) {
    List<List<String>> runs = runsOf(name);
    assertFalse(runs.isEmpty(), () -> "no run of " + name + ": " + docker.calls());
    return runs.getFirst();
  }

  /** A call that starts a container: {@code start}, or {@code run} without {@code --rm}. */
  private static boolean isStart(List<String> call) {
    List<String> c = FakeDocker.withoutConfig(call);
    return !c.isEmpty()
        && (c.getFirst().equals("start") || (c.getFirst().equals("run") && !c.contains("--rm")));
  }

  private boolean touched(String verb, String name) {
    return docker.calls(verb).stream().anyMatch(c -> c.contains(name));
  }

  private void awaitCall(Predicate<List<List<String>>> condition) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
    while (!condition.test(docker.calls()) && System.nanoTime() < deadline) {
      Thread.sleep(20);
    }
    assertTrue(condition.test(docker.calls()), () -> "docker calls: " + docker.calls());
  }

  private static boolean has(List<List<String>> calls, List<String> call) {
    return calls.stream().map(FakeDocker::withoutConfig).anyMatch(call::equals);
  }

  private static void awaitTrue(BooleanSupplier condition) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
    while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
      Thread.sleep(20);
    }
    assertTrue(condition.getAsBoolean(), "the condition never held");
  }

  /** The system clock, plus an offset a test moves forward. */
  static final class ShiftedClock extends Clock {

    private final java.util.concurrent.atomic.AtomicReference<Duration> offset =
        new java.util.concurrent.atomic.AtomicReference<>(Duration.ZERO);

    void advance(Duration by) {
      offset.updateAndGet(o -> o.plus(by));
    }

    @Override
    public java.time.ZoneId getZone() {
      return java.time.ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(java.time.ZoneId zone) {
      return this;
    }

    @Override
    public java.time.Instant instant() {
      return java.time.Instant.now().plus(offset.get());
    }
  }
}
