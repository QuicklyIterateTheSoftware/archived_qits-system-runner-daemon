package eu.wohlben.qits.systemrunner.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.runner.protocol.Ack;
import eu.wohlben.qits.runner.protocol.Hello;
import eu.wohlben.qits.runner.protocol.RunnerCodec;
import eu.wohlben.qits.runner.protocol.RunnerDecodeException;
import eu.wohlben.qits.runner.protocol.RunnerMessage;
import eu.wohlben.qits.runner.protocol.UpgradeReady;
import eu.wohlben.qits.runner.protocol.health.CheckResult;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * The target frames' contract, framework-free: every frame survives {@code encode → decode} through
 * the base codec and this delegate unchanged; each frame's JSON spelling is pinned, key order
 * included; the {@code Hello} and {@code Ack} extensions round-trip through the base; unknown
 * fields are ignored and an unknown type is the base's typed error; and the lists that are desired
 * or observed state refuse to be read as empty when they are absent.
 *
 * <p>The lifecycle frames' byte identity is qits-runner-protocol's and is not repeated here.
 */
class SystemRunnerCodecTest {

  private static final RunnerCodec<SystemRunnerMessage> CODEC =
      new RunnerCodec<>(SystemRunnerProtocol.VOCABULARY, new SystemRunnerCodec());

  private static final String WS_IMAGE = "registry.qits.example.eu/qits/workspace:2026.1023.1";
  private static final String DESK_IMAGE = "registry.qits.example.eu/qits/project-agent:2026.1023.1";

  private static final String L1 = "8273c743-e0bb-4d93-90d4-391aa10d9151";
  private static final String L2 = "5ca0e7e9-7dd8-4128-bbdd-58aa40d9b397";
  private static final String OLD_WS = "qits-workspaces-runner-ws-42-1a2b3c4d";

  private static final String S1 = "0b9c7a3e-5d1f-4e2a-9b8c-7d6e5f4a3b2c";
  private static final String CLAUDE_URL =
      "https://claude.com/cai/oauth/authorize?code=true&client_id=x&state=y";
  private static final String KIMI_URL =
      "https://www.kimi.com/code/authorize_device?user_code=ABCD-1234";

  private static final UUID R1 = UUID.fromString("6f1e2d3c-4b5a-4968-8776-655443322110");
  private static final String LEASE_CONTAINER = "qits-system-runner-lease-" + L1 + "-1a2b3c4d";

  private static LeaseSpec fullSpec() {
    Map<String, String> env = new LinkedHashMap<>();
    env.put("QITS_TOKEN", "qits_tok_X");
    env.put("TZ", "Europe/Berlin");
    return new LeaseSpec(WS_IMAGE, env, "1000", new Limits("4g", "8g", 4096L, "2", 600));
  }

  private static LeaseSpec bareSpec() {
    return new LeaseSpec(DESK_IMAGE, Map.of(), null, null);
  }

  private static LeaseEntry workspace() {
    return new LeaseEntry(
        L1,
        SlotType.WORKSPACE,
        DesiredState.RUNNING,
        fullSpec(),
        "sha256:aaa",
        "ws-42",
        new Adopt(OLD_WS, OLD_WS));
  }

  private static final String WARM_TAG = "registry.qits.example/qits/workspace:2026.1027.193351";
  private static final String WARM_DIGEST =
      "registry.qits.example/qits/ci-slot@sha256:"
          + "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

  private static LeaseEntry endedDesk() {
    return new LeaseEntry(L2, SlotType.DESK, DesiredState.ENDED, null, null, "desk-7", null);
  }

  /** One of every frame, and a second shape where a field is nullable or a list can be empty. */
  private static List<SystemRunnerMessage> everyFrame() {
    return List.of(
        new Estate(
            List.of(
                workspace(),
                endedDesk(),
                new LeaseEntry(
                    "l4", SlotType.WORKSPACE, DesiredState.RUNNING, bareSpec(), "h", "ws-9", null, 3)),
            List.of("qits-system-runner-work-ws-9-1a2b3c4d"),
            List.of(WARM_TAG, WARM_DIGEST)),
        new Estate(List.of(), List.of()),
        new Estate(
            List.of(
                new LeaseEntry(
                    "l5",
                    SlotType.RELEASE,
                    DesiredState.RUNNING,
                    new LeaseSpec(
                        "registry.qits.example/qits/build-images/ci-slot:1",
                        Map.of("QITS_RELEASE_STEP", "./mvnw -B verify"),
                        "1001",
                        new Limits("4000m", null, null, null, null)),
                    "h",
                    "rel-qrels-rr-1",
                    null)),
            List.of(),
            List.of(),
            List.of("rel-qrels-rr-1", "ws-9")),
        new ProbeLogin(),
        new HealthCheck("req-1"),
        new HealthCheck(null),
        new Inventory(
            List.of(
                new LeaseReport(L1, LeaseState.RUNNING, "sha256:aaa", null, null),
                new LeaseReport(L2, LeaseState.EXITED, "sha256:bbb", 137, null),
                new LeaseReport("l3", LeaseState.FAILED, null, null, "no space left on device"),
                new LeaseReport("l4", LeaseState.STARTING, null, null, null),
                new LeaseReport("l5", LeaseState.ENDED, null, null, null)),
            List.of("qits-system-runner-work-ws-42-1a2b3c4d")),
        new Inventory(List.of(), List.of()),
        new Inventory(
            List.of(
                new LeaseReport(
                    L1, LeaseState.RUNNING, "sha256:aaa", null, null, 2L, 1L, 3L << 30, null),
                new LeaseReport(
                    L2, LeaseState.EXITED, "sha256:bbb", 137, null, 1L, 1L, 4L << 30, true),
                new LeaseReport("l3", LeaseState.EXITED, "h", 0, null, 0L, 0L, null, false)),
            List.of(),
            new NodeMemory(292L, 297L, 32L << 30, 64L << 30, null)),
        new Inventory(List.of(), List.of(), new NodeMemory(null, 297L, null, null, null)),
        new Inventory(List.of(), List.of(), new NodeMemory(292L, 297L, null, 64L << 30, 6L << 30)),
        new Inventory(List.of(), List.of(), new NodeMemory(null, null, null, null, 12L << 30)),
        new Inventory(List.of(), List.of(), new NodeMemory(null, null, null, null, 8L << 30, 1)),
        new Inventory(
            List.of(),
            List.of(),
            new NodeMemory(
                292L,
                297L,
                32L << 30,
                64L << 30,
                8L << 30,
                1,
                16L << 30,
                4L << 30,
                1L << 30,
                12.5)),
        new Inventory(
            List.of(),
            List.of(),
            new NodeMemory(null, null, null, null, null, null, null, null, null, 0.0)),
        new Inventory(
            List.of(),
            List.of(),
            new NodeMemory(
                292L, 297L, null, 64L << 30, 8L << 30, 1, 16L << 30, 0L, 0L, 0.5, 24, 3.4)),
        new Inventory(
            List.of(),
            List.of(),
            new NodeMemory(
                null, null, null, null, null, null, null, null, null, null, 4, null)),
        new Inventory(
            List.of(
                new LeaseReport(
                    L1,
                    LeaseState.RUNNING,
                    "h",
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    List.of("100.96.0.1", "192.168.188.1"),
                    false),
                new LeaseReport(
                    L2, LeaseState.RUNNING, "h", null, null, 0L, null, null, null, List.of(), true)),
            List.of()),
        new LoginState(
            LoginPresence.PRESENT,
            LoginPresence.ABSENT,
            "2026-10-23T07:00:00Z",
            "qits_shared_dot_claude"),
        new LoginState(LoginPresence.UNKNOWN, LoginPresence.UNKNOWN, null, null),
        new NodeUsage(37.5, 16, 32L << 30, 20L << 30, 512L << 30, 200L << 30),
        new NodeUsage(null, null, null, null, null, null),
        new HealthChecked(
            true,
            "every check passed",
            "req-1",
            List.of(new CheckResult("docker", true, "29.0.0", Map.of("serverVersion", "29.0.0")))),
        new HealthChecked(false, "it never ran", null, List.of()),
        new SignIn(S1, "claude"),
        new SignInCode(S1, "abc#def"),
        new SignInCancel(S1),
        new SignInProgress(S1, "claude", SignInState.AWAITING_CODE, CLAUDE_URL, null, null),
        new SignInProgress(
            S1, "kimi", SignInState.AWAITING_BROWSER, KIMI_URL, "ABCD-1234", null),
        new SignInProgress(S1, null, SignInState.FAILED, null, null, "Login failed"),
        new Docker(R1, DockerOp.LIST_CONTAINERS, null, null, null, null, null),
        new Docker(R1, DockerOp.DISK_USAGE, null, null, null, null, null),
        new Docker(R1, DockerOp.VOLUME_SIZES, null, null, null, null, null),
        new Docker(R1, DockerOp.LOGS, LEASE_CONTAINER, 500, "10m", null, null),
        new Docker(
            R1, DockerOp.LOG_PAGE, LEASE_CONTAINER, null, "2026-12-07T16:00:00.1Z", null, null),
        new Docker(R1, DockerOp.EXEC, LEASE_CONTAINER, null, null, List.of("ls", "-la", "/"), 60),
        new Docker(R1, DockerOp.GC_IMAGES, null, null, null, null, null, GC_IMAGES_BODY),
        new Docker(R1, DockerOp.GC_VOLUMES, null, null, null, null, null, null),
        new Docker(R1, DockerOp.GC_BUILD_CACHE, null, null, null, null, null, "{\"dryRun\":true}"),
        new Estate(List.of(), List.of(), List.of(), List.of(), "NODE"),
        new DockerResult(R1, DockerStatus.OK, "[]", false, null, null),
        new DockerResult(R1, DockerStatus.OK, "total 0\n", true, 2, "ls: oops"),
        DockerResult.of(R1, DockerStatus.NOT_FOUND, "no container x of this target"),
        new Exec(
            R1,
            ExecOp.START,
            L1,
            "e1",
            List.of("make", "build"),
            Map.of("QITS_TOKEN", "t"),
            "/workspace/repo",
            null),
        new Exec(R1, ExecOp.STATES, L1, null, null, null, null, null),
        new Exec(R1, ExecOp.LOG_PAGE, L1, "e1", null, Map.of(), null, 4096L),
        new ExecResult(
            R1,
            DockerStatus.OK,
            null,
            "",
            null,
            false,
            List.of(
                new ExecReport("e1", ExecState.RUNNING, null, null, null),
                new ExecReport("e2", ExecState.EXITED, 137, true, "killed"))),
        new ExecResult(R1, DockerStatus.OK, null, "line\n", 5L, true, List.of()),
        ExecResult.of(R1, DockerStatus.NOT_FOUND, "no exec e9 in lease " + L1),
        new ExecExited(L1, new ExecReport("e2", ExecState.EXITED, 0, false, null)));
  }

  // --- commands in a lease, a lease's memory and the preparer (qits-3601) -----------------------

  @Test
  void anExecStartIsSpelledInRecordOrderAndNeverPrintsItsEnvironment() {
    Exec start =
        new Exec(
            R1, ExecOp.START, L1, "e1", List.of("make"), Map.of("QITS_TOKEN", "s3cr3t"), "/w", null);
    assertJson(
        "{\"type\":\"exec\",\"requestId\":\""
            + R1
            + "\",\"op\":\"START\",\"leaseId\":\""
            + L1
            + "\",\"execId\":\"e1\",\"argv\":[\"make\"],\"env\":{\"QITS_TOKEN\":\"s3cr3t\"},"
            + "\"workdir\":\"/w\",\"offset\":null,\"workVolume\":null,\"secretEnv\":null,\"execIds\":null}",
        start);
    assertFalse(start.toString().contains("s3cr3t"), start::toString);
    assertTrue(start.toString().contains("QITS_TOKEN"), start::toString);
    Exec forRequest =
        new Exec(R1, ExecOp.LOG_PAGE, L1, "e1", null, null, null, 4L, "rel-a", false);
    assertEquals(forRequest, CODEC.decode(CODEC.encode(forRequest)));
    assertTrue(forRequest.toString().contains("workKey=rel-a"), forRequest::toString);
    Exec states =
        new Exec(R1, ExecOp.STATES, L1, null, null, null, null, null, null, null, List.of("a", "b"));
    assertEquals(states, CODEC.decode(CODEC.encode(states)));
    assertEquals(List.of(), new Exec(R1, ExecOp.STATES, L1, null, null, null, null, null).execIds());
    assertEquals(
        null,
        new Exec(R1, ExecOp.START, L1, "e1", List.of("x"), null, null, null, " ", null).workKey(),
        "a blank work key is none");
  }

  @Test
  void anExecResultIsSpelledInRecordOrderAndAbsentExecsAreNone() {
    assertJson(
        "{\"type\":\"exec-result\",\"requestId\":\""
            + R1
            + "\",\"status\":\"OK\",\"detail\":null,\"text\":\"\",\"offset\":null,"
            + "\"more\":false,\"execs\":[{\"execId\":\"e1\",\"state\":\"EXITED\","
            + "\"exitCode\":0,\"oomKilled\":false,\"detail\":null}]}",
        new ExecResult(
            R1,
            DockerStatus.OK,
            null,
            null,
            null,
            false,
            List.of(new ExecReport("e1", ExecState.EXITED, 0, false, null))));
    ExecResult bare =
        (ExecResult)
            CODEC.decode(Map.of("type", "exec-result", "requestId", R1.toString(), "status", "OK"));
    assertEquals(List.of(), bare.execs());
    assertEquals("", bare.text());
  }

  @Test
  void anExecFrameWithoutItsKeysIsMalformed() {
    String r = R1.toString();
    assertMalformed(Map.of("type", "exec", "requestId", r, "op", "START", "execId", "e1"));
    assertMalformed(Map.of("type", "exec", "requestId", r, "op", "START", "leaseId", L1));
    assertMalformed(
        Map.of("type", "exec", "requestId", r, "op", "START", "leaseId", L1, "execId", "e1"));
    assertMalformed(Map.of("type", "exec", "requestId", r, "op", "LOG_PAGE", "leaseId", L1));
    assertMalformed(Map.of("type", "exec", "requestId", r, "op", "EXPLODE", "leaseId", L1));
    assertMalformed(Map.of("type", "exec", "requestId", "nope", "op", "STATES", "leaseId", L1));
    assertMalformed(
        Map.of(
            "type", "exec", "requestId", r, "op", "LOG_PAGE", "leaseId", L1, "execId", "e1",
            "offset", -1));
    assertMalformed(Map.of("type", "exec-result", "requestId", r));
    assertMalformed(
        Map.of(
            "type", "exec-result", "requestId", r, "status", "OK", "execs",
            List.of(Map.of("execId", "e1", "state", "LOST"))));
    assertMalformed(
        Map.of(
            "type", "exec-result", "requestId", r, "status", "OK", "execs",
            List.of(Map.of("state", "RUNNING"))));
    assertThrows(
        IllegalArgumentException.class,
        () -> new ExecResult(null, DockerStatus.OK, null, null, null, false, null));
    assertThrows(
        IllegalArgumentException.class,
        () -> new ExecResult(R1, null, null, null, null, false, null));
    assertThrows(
        IllegalArgumentException.class,
        () -> new Exec(null, ExecOp.STATES, L1, null, null, null, null, null));
    assertThrows(
        IllegalArgumentException.class,
        () -> new Exec(R1, null, L1, null, null, null, null, null));
    assertThrows(
        IllegalArgumentException.class,
        () -> new Exec(R1, ExecOp.STATES, " ", null, null, null, null, null));
    assertThrows(
        IllegalArgumentException.class,
        () -> new Exec(R1, ExecOp.START, L1, "e1", List.of(), null, null, null));
    assertThrows(
        IllegalArgumentException.class,
        () -> new ExecReport("e1", null, null, null, null));
  }

  @Test
  void aLeaseEntrysMemoryAndRoleAreSpelledLastAndLeftOutWhenNull() {
    LeaseEntry preparer =
        new LeaseEntry(
            L1,
            SlotType.RELEASE,
            DesiredState.RUNNING,
            new LeaseSpec(DESK_IMAGE, Map.of(), "1001", new Limits("1024m", null, null, null, null)),
            "h",
            null,
            null,
            0,
            "2048m",
            SystemRunnerProtocol.ROLE_PREPARER);
    Estate estate = new Estate(List.of(preparer), List.of());
    assertEquals(estate, CODEC.decode(CODEC.encode(estate)));
    Map<?, ?> wire = (Map<?, ?>) ((List<?>) CODEC.encode(estate).get("leases")).getFirst();
    assertEquals(
        List.of(
            "leaseId", "slotType", "desired", "spec", "specHash", "workVolume", "adopt", "memory",
            "role"),
        List.copyOf(wire.keySet()));
    assertTrue(preparer.preparer());
    LeaseEntry plain =
        new LeaseEntry(L2, SlotType.RELEASE, DesiredState.ENDED, null, null, null, null, 0, " ", "");
    assertNull(plain.memory());
    assertNull(plain.role());
    assertFalse(plain.preparer());
    Map<?, ?> plainWire =
        (Map<?, ?>)
            ((List<?>) CODEC.encode(new Estate(List.of(plain), List.of())).get("leases")).getFirst();
    assertFalse(plainWire.containsKey("memory"));
    assertFalse(plainWire.containsKey("role"));
  }

  @Test
  void aLeaseEntrysRepositoryIsSpelledAfterTheRoleAndLeftOutWhenNull() {
    LeaseRepository repository = new LeaseRepository("p-1", "qits-ci-service");
    LeaseEntry entry =
        new LeaseEntry(
            L1,
            SlotType.RELEASE,
            DesiredState.RUNNING,
            new LeaseSpec(DESK_IMAGE, Map.of(), "1001", Limits.NONE),
            "h",
            "rel-r1",
            null,
            0,
            null,
            null,
            repository);
    Estate estate = new Estate(List.of(entry), List.of());
    assertEquals(estate, CODEC.decode(CODEC.encode(estate)));
    Map<?, ?> wire = (Map<?, ?>) ((List<?>) CODEC.encode(estate).get("leases")).getFirst();
    assertEquals(
        List.of(
            "leaseId", "slotType", "desired", "spec", "specHash", "workVolume", "adopt",
            "repository"),
        List.copyOf(wire.keySet()));
    assertEquals(Map.of("projectId", "p-1", "name", "qits-ci-service"), wire.get("repository"));
    assertEquals("p-1/qits-ci-service.git/objects", repository.objectsSubpath());
    assertEquals("/qits-node-git/p-1/qits-ci-service.git/objects", repository.objectsPath());

    LeaseEntry plain =
        new LeaseEntry(L2, SlotType.RELEASE, DesiredState.ENDED, null, null, null, null, 0, null, null);
    assertNull(plain.repository());
    Map<?, ?> plainWire =
        (Map<?, ?>)
            ((List<?>) CODEC.encode(new Estate(List.of(plain), List.of())).get("leases")).getFirst();
    assertFalse(plainWire.containsKey("repository"));
  }

  @Test
  void aRepositoryThisVersionCannotReadIsReadAsNoneAndTheEstateStands() {
    for (Object unreadable :
        List.of(
            "p-1/qits",
            Map.of("projectId", "..", "name", "qits"),
            Map.of("projectId", "p-1", "name", "qits.git"),
            Map.of("projectId", "p-1", "name", "a/b"),
            Map.of("projectId", "p-1"),
            Map.of("projectId", 7, "name", "qits"))) {
      Map<String, Object> wire = new java.util.LinkedHashMap<>(CODEC.encode(
          new Estate(
              List.of(
                  new LeaseEntry(
                      L1, SlotType.RELEASE, DesiredState.ENDED, null, null, null, null, 0, null,
                      null)),
              List.of())));
      @SuppressWarnings("unchecked")
      Map<String, Object> lease =
          new java.util.LinkedHashMap<>((Map<String, Object>) ((List<?>) wire.get("leases")).getFirst());
      lease.put("repository", unreadable);
      wire.put("leases", List.of(lease));
      Estate decoded = (Estate) CODEC.decode(wire);
      assertNull(decoded.leases().getFirst().repository(), unreadable::toString);
    }
  }

  @Test
  void aRepositoryIsRefusedUnlessBothSegmentsArePlain() {
    for (String bad : java.util.Arrays.asList(null, "", ".", "..", ".hidden", "a/b", "a b")) {
      assertThrows(IllegalArgumentException.class, () -> new LeaseRepository(bad, "qits"), bad);
      assertThrows(IllegalArgumentException.class, () -> new LeaseRepository("p-1", bad), bad);
    }
    assertThrows(IllegalArgumentException.class, () -> new LeaseRepository("p-1", "qits.git"));
    assertEquals("qits.v2", new LeaseRepository("p-1", "qits.v2").name());
  }

  @Test
  void aLeaseReportsMemoryLimitIsSpelledLastAndLeftOutWhenNull() {
    LeaseReport report =
        new LeaseReport(
            L1, LeaseState.RUNNING, "h", null, null, null, null, null, null, List.of(), false,
            1073741824L);
    Inventory inventory = new Inventory(List.of(report), List.of());
    assertEquals(inventory, CODEC.decode(CODEC.encode(inventory)));
    Map<?, ?> wire = (Map<?, ?>) ((List<?>) CODEC.encode(inventory).get("leases")).getFirst();
    assertEquals(1073741824L, ((Number) wire.get("memoryLimitBytes")).longValue());
    Map<?, ?> without =
        (Map<?, ?>)
            ((List<?>)
                    CODEC
                        .encode(
                            new Inventory(
                                List.of(new LeaseReport(L1, LeaseState.RUNNING, "h", null, null)),
                                List.of()))
                        .get("leases"))
                .getFirst();
    assertFalse(without.containsKey("memoryLimitBytes"));
  }

  // --- the memory generation (qits-3983) ----------------------------------------------------

  @Test
  void aLeaseEntrysMemoryGenerationIsSpelledLastAndLeftOutWhenZero() {
    LeaseEntry entry =
        new LeaseEntry(
            L1,
            SlotType.RELEASE,
            DesiredState.RUNNING,
            new LeaseSpec(DESK_IMAGE, Map.of(), "1001", Limits.NONE),
            "h",
            "rel-r1",
            null,
            0,
            "6000m",
            null,
            null,
            null,
            7);
    Estate estate = new Estate(List.of(entry), List.of());
    assertEquals(estate, CODEC.decode(CODEC.encode(estate)));
    Map<?, ?> wire = (Map<?, ?>) ((List<?>) CODEC.encode(estate).get("leases")).getFirst();
    assertEquals(
        List.of(
            "leaseId", "slotType", "desired", "spec", "specHash", "workVolume", "adopt", "memory",
            "memoryGeneration"),
        List.copyOf(wire.keySet()));
    assertEquals(7L, ((Number) wire.get("memoryGeneration")).longValue());

    LeaseEntry none =
        new LeaseEntry(
            L2, SlotType.RELEASE, DesiredState.ENDED, null, null, null, null, 0, "128m", null);
    assertEquals(0, none.memoryGeneration());
    Map<?, ?> noneWire =
        (Map<?, ?>)
            ((List<?>) CODEC.encode(new Estate(List.of(none), List.of())).get("leases")).getFirst();
    assertFalse(noneWire.containsKey("memoryGeneration"));
    Estate decoded = (Estate) CODEC.decode(CODEC.encode(new Estate(List.of(none), List.of())));
    assertEquals(none, decoded.leases().getFirst(), "absent reads as 0");
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new LeaseEntry(
                L1, SlotType.RELEASE, DesiredState.ENDED, null, null, null, null, 0, null, null,
                null, null, -1));
  }

  @Test
  void aLeaseReportsMemoryLimitGenerationIsSpelledLastAndLeftOutWhenNull() {
    LeaseReport report =
        new LeaseReport(
            L1, LeaseState.RUNNING, "h", null, null, null, null, null, null, List.of(), false,
            6291456000L, null, 7L);
    Inventory inventory = new Inventory(List.of(report), List.of());
    assertEquals(inventory, CODEC.decode(CODEC.encode(inventory)));
    Map<?, ?> wire = (Map<?, ?>) ((List<?>) CODEC.encode(inventory).get("leases")).getFirst();
    assertEquals(
        List.of(
            "leaseId", "state", "specHash", "exitCode", "detail", "memoryLimitBytes",
            "memoryLimitGeneration"),
        List.copyOf(wire.keySet()));
    assertEquals(7L, ((Number) wire.get("memoryLimitGeneration")).longValue());

    LeaseReport without =
        new LeaseReport(
            L1, LeaseState.RUNNING, "h", null, null, null, null, null, null, List.of(), false,
            6291456000L);
    assertNull(without.memoryLimitGeneration());
    Inventory old = new Inventory(List.of(without), List.of());
    Map<?, ?> withoutWire = (Map<?, ?>) ((List<?>) CODEC.encode(old).get("leases")).getFirst();
    assertFalse(withoutWire.containsKey("memoryLimitGeneration"));
    assertNull(
        ((Inventory) CODEC.decode(CODEC.encode(old))).leases().getFirst().memoryLimitGeneration(),
        "absent reads as null");
  }

  @Test
  void everyFrameRoundTripsThroughTheBaseCodecAndTheDelegate() {
    for (SystemRunnerMessage frame : everyFrame()) {
      RunnerMessage back = CODEC.decode(CODEC.encode(frame));
      assertEquals(frame, back, () -> "round trip of " + frame);
    }
  }

  @Test
  void theRoundTripCoversEveryPermittedFrame() {
    Set<String> permitted =
        Arrays.stream(SystemRunnerMessage.class.getPermittedSubclasses())
            .map(Class::getSimpleName)
            .collect(Collectors.toSet());
    Set<String> covered =
        everyFrame().stream().map(f -> f.getClass().getSimpleName()).collect(Collectors.toSet());
    assertEquals(permitted, covered, "a frame was added without a round trip");
    assertEquals(
        SystemRunnerProtocol.Type.ALL,
        everyFrame().stream()
            .map(f -> (String) CODEC.encode(f).get("type"))
            .collect(Collectors.toSet()),
        "every wire type is spoken by a frame, and no frame by an undeclared type");
  }

  @Test
  void upgradeReadyRoundTripsThroughTheBaseCodec() {
    UpgradeReady ready = new UpgradeReady("2026.1222.203357");
    Map<String, Object> wire = CODEC.encode(ready);
    assertEquals(
        "{\"type\":\"upgradeReady\",\"version\":\"2026.1222.203357\"}", Json.write(wire));
    assertEquals(ready, CODEC.decode(wire));
  }

  @Test
  void theHelloCapabilitiesAndTheAckExtensionsRoundTripThroughTheBaseCodec() {
    SystemRunnerCapabilities caps =
        new SystemRunnerCapabilities(
            true, "amd64", "linux", 4, "ENGINE:ID", "node-1", "qits_shared_dot_claude", false);
    Hello hello =
        new Hello(
            SystemRunnerBinary.VERSION,
            SystemRunnerProtocol.CAPABILITY_VERSION,
            4,
            caps.toWire(),
            List.of(L1),
            Map.of());
    Map<String, Object> wire = CODEC.encode(hello);
    assertEquals(List.of(L1), wire.get("heldLeases"));
    Hello back = (Hello) CODEC.decode(wire);
    assertEquals(caps, SystemRunnerCapabilities.of(back.capabilities()));
    @SuppressWarnings("unchecked")
    Map<String, Object> capabilities = (Map<String, Object>) wire.get("capabilities");
    assertEquals(
        List.of(
            "docker",
            "arch",
            "os",
            "labels",
            "slots",
            "engineId",
            "hostname",
            "credentialVolume",
            "buildkit",
            "releaseIsolation",
            "kvm",
            "pullsBeforeDrain"),
        List.copyOf(capabilities.keySet()));
    assertEquals(false, capabilities.get("pullsBeforeDrain"), "always written, false included");
    SystemRunnerCapabilities kvm =
        new SystemRunnerCapabilities(
            true, "amd64", "linux", 4, "ENGINE:ID", "node-1", "qits_shared_dot_claude", true, true,
            true);
    assertEquals(true, kvm.toWire().extensions().get("kvm"));
    assertEquals(kvm, SystemRunnerCapabilities.of(kvm.toWire()));
    Map<String, Object> beforeKvm = new LinkedHashMap<>(kvm.toWire().extensions());
    beforeKvm.remove("kvm");
    assertFalse(
        SystemRunnerCapabilities.of(
                new eu.wohlben.qits.runner.protocol.RunnerCapabilities(
                    true, "amd64", "linux", Map.of(), beforeKvm))
            .kvm(),
        "a runner before qits-4172 has no kvm");
    assertFalse(kvm.pullsBeforeDrain(), "the ten-argument constructor is a runner before qits-4786");
    SystemRunnerCapabilities pulling =
        new SystemRunnerCapabilities(
            true, "amd64", "linux", 4, "ENGINE:ID", "node-1", "qits_shared_dot_claude", true, true,
            true, true);
    assertEquals(true, pulling.toWire().extensions().get("pullsBeforeDrain"));
    assertEquals(pulling, SystemRunnerCapabilities.of(pulling.toWire()));
    Hello pullingHello =
        (Hello)
            CODEC.decode(
                CODEC.encode(
                    new Hello(
                        SystemRunnerBinary.VERSION,
                        SystemRunnerProtocol.CAPABILITY_VERSION,
                        4,
                        pulling.toWire(),
                        List.of(),
                        Map.of())));
    assertTrue(SystemRunnerCapabilities.of(pullingHello.capabilities()).pullsBeforeDrain());
    Map<String, Object> beforePull = new LinkedHashMap<>(pulling.toWire().extensions());
    beforePull.remove("pullsBeforeDrain");
    assertFalse(
        SystemRunnerCapabilities.of(
                new eu.wohlben.qits.runner.protocol.RunnerCapabilities(
                    true, "amd64", "linux", Map.of(), beforePull))
            .pullsBeforeDrain(),
        "a runner before qits-4786 drains before it pulls");
    SystemRunnerCapabilities isolating =
        new SystemRunnerCapabilities(
            true, "amd64", "linux", 4, "ENGINE:ID", "node-1", "qits_shared_dot_claude", true, true);
    assertEquals(isolating, SystemRunnerCapabilities.of(isolating.toWire()));
    Map<String, Object> before = new LinkedHashMap<>(caps.toWire().extensions());
    before.remove("releaseIsolation");
    assertFalse(
        SystemRunnerCapabilities.of(
                new eu.wohlben.qits.runner.protocol.RunnerCapabilities(
                    true, "amd64", "linux", Map.of(), before))
            .releaseIsolation(),
        "a runner before qits-3510 does not isolate");

    SystemRunnerAck ext =
        new SystemRunnerAck(
            new SlotImages(
                "registry.qits.example.eu/qits/workspace",
                "registry.qits.example.eu/qits/project-agent",
                null),
            WS_IMAGE,
            Map.of("docker.io", "mirror.qits.example.eu/docker"));
    Ack ack = new Ack(1, 4, List.of(L1), ext.extensions());
    Map<String, Object> ackWire = CODEC.encode(ack);
    assertEquals(List.of(L1), ackWire.get("adoptedLeases"));
    Ack ackBack = (Ack) CODEC.decode(ackWire);
    assertEquals(ext, SystemRunnerAck.of(ackBack));
    assertEquals(
        "{\"type\":\"ack\",\"capabilityVersion\":1,\"slots\":4,\"slotImages\":{\"workspace\":"
            + "\"registry.qits.example.eu/qits/workspace\",\"desk\":"
            + "\"registry.qits.example.eu/qits/project-agent\"},\"probeImage\":\""
            + WS_IMAGE
            + "\",\"registryMirrors\":{\"docker.io\":\"mirror.qits.example.eu/docker\"},"
            + "\"adoptedLeases\":[\""
            + L1
            + "\"]}",
        Json.write(ackWire));

    SystemRunnerAck none = SystemRunnerAck.of(new Ack(1, 4));
    assertEquals(SlotImages.NONE, none.slotImages());
    assertNull(none.probeImage());
    assertNull(none.registryMirrors(), "not sent is not empty");
  }

  @Test
  void removedCiAndAgentPrefixesInSlotImagesAreIgnored() {
    // A server from before qits-4010 / qits-4213 sends slotImages{ci, workspace, desk, agent}.
    Map<String, Object> images = new LinkedHashMap<>();
    images.put("ci", "registry.qits.example.eu/qits/ci-");
    images.put("workspace", "registry.qits.example.eu/qits/workspace");
    images.put("desk", "registry.qits.example.eu/qits/project-agent");
    images.put("agent", "registry.qits.example.eu/qits/agent");
    Map<String, Object> old = new LinkedHashMap<>();
    old.put("slotImages", images);
    SlotImages decoded = SystemRunnerAck.of(old).slotImages();
    assertEquals(
        new SlotImages(
            "registry.qits.example.eu/qits/workspace",
            "registry.qits.example.eu/qits/project-agent",
            null),
        decoded);
  }

  // --- the node mirror (qits-3003) ---------------------------------------------------------------

  private static final NodeMirror MIRROR_ON =
      NodeMirror.on(
          "registry.qits.example.eu/qits/qits-mirror-node:2026.1202.1",
          "node-mirror-client",
          "s3cr3t-value",
          "https://idp.qits.example.eu/idp/token",
          "https://githost.qits.example.eu/git",
          "https://events.qits.example.eu",
          "https://projects.qits.example.eu");

  @Test
  void anOnNodeMirrorRoundTripsThroughTheAckAndIsSpelledLastWithEveryKey() {
    SystemRunnerAck ext = new SystemRunnerAck(SlotImages.NONE, null, null, MIRROR_ON);
    Map<String, Object> ackWire = CODEC.encode(new Ack(1, 4, List.of(), ext.extensions()));

    assertEquals(ext, SystemRunnerAck.of((Ack) CODEC.decode(ackWire)));
    assertEquals(
        "{\"type\":\"ack\",\"capabilityVersion\":1,\"slots\":4,\"slotImages\":{"
            + "\"workspace\":null,\"desk\":null},\"probeImage\":null,\"registryMirrors\":null,"
            + "\"nodeMirror\":{\"git\":true,"
            + "\"image\":\"registry.qits.example.eu/qits/qits-mirror-node:2026.1202.1\","
            + "\"clientId\":\"node-mirror-client\",\"clientSecret\":\"s3cr3t-value\","
            + "\"tokenUrl\":\"https://idp.qits.example.eu/idp/token\","
            + "\"githostUrl\":\"https://githost.qits.example.eu/git\","
            + "\"eventsUrl\":\"https://events.qits.example.eu\","
            + "\"projectsUrl\":\"https://projects.qits.example.eu\"},\"adoptedLeases\":[]}",
        Json.write(ackWire));
  }

  @Test
  void anOffNodeMirrorIsGitFalseAloneAndAnAckWithoutTheKeyReadsAsOff() {
    SystemRunnerAck off = new SystemRunnerAck(SlotImages.NONE, null, null, NodeMirror.OFF);
    Map<String, Object> ackWire = CODEC.encode(new Ack(1, 4, List.of(), off.extensions()));
    assertEquals(Map.of("git", false), ackWire.get("nodeMirror"));
    assertEquals(NodeMirror.OFF, SystemRunnerAck.of((Ack) CODEC.decode(ackWire)).nodeMirror());

    // A host before qits-3003: no key at all, so null, which the runner reads as off.
    SystemRunnerAck old = SystemRunnerAck.of(new Ack(1, 4));
    assertNull(old.nodeMirror());
    assertEquals(NodeMirror.OFF, old.nodeMirrorOrOff());
    assertFalse(
        new SystemRunnerAck(SlotImages.NONE, null, null).extensions().containsKey("nodeMirror"),
        "the three-argument Ack is spelled as before");

    // git false wins over whatever else the object holds; git absent is off too.
    Map<String, Object> stray = new LinkedHashMap<>(MIRROR_ON.toWire());
    stray.put("git", false);
    assertEquals(NodeMirror.OFF, NodeMirror.of(stray));
    assertEquals(NodeMirror.OFF, NodeMirror.of(Map.of("image", "x")));
    assertThrows(IllegalArgumentException.class, () -> NodeMirror.of(Map.of("git", "true")));
  }

  // --- the node mirror's artifacts option (qits-3004) ---------------------------------------------

  private static final NodeMirror BOTH_ON =
      new NodeMirror(
          true,
          true,
          false,
          MIRROR_ON.image(),
          MIRROR_ON.clientId(),
          MIRROR_ON.clientSecret(),
          MIRROR_ON.tokenUrl(),
          MIRROR_ON.githostUrl(),
          MIRROR_ON.eventsUrl(),
          MIRROR_ON.projectsUrl(),
          "https://registry.qits.example.eu",
          "https://mirror.qits.example.eu",
          null);

  @Test
  void bothOptionsOnRoundTripWithTheNewKeysInTheirPlace() {
    SystemRunnerAck ext = new SystemRunnerAck(SlotImages.NONE, null, null, BOTH_ON);
    Map<String, Object> ackWire = CODEC.encode(new Ack(1, 4, List.of(), ext.extensions()));

    assertEquals(ext, SystemRunnerAck.of((Ack) CODEC.decode(ackWire)));
    assertTrue(
        Json.write(ackWire)
            .contains(
                "\"nodeMirror\":{\"git\":true,\"artifacts\":true,"
                    + "\"image\":\"registry.qits.example.eu/qits/qits-mirror-node:2026.1202.1\","
                    + "\"clientId\":\"node-mirror-client\",\"clientSecret\":\"s3cr3t-value\","
                    + "\"tokenUrl\":\"https://idp.qits.example.eu/idp/token\","
                    + "\"githostUrl\":\"https://githost.qits.example.eu/git\","
                    + "\"eventsUrl\":\"https://events.qits.example.eu\","
                    + "\"projectsUrl\":\"https://projects.qits.example.eu\","
                    + "\"registryUrl\":\"https://registry.qits.example.eu\","
                    + "\"mirrorUrl\":\"https://mirror.qits.example.eu\"}"),
        Json.write(ackWire));
  }

  @Test
  void anArtifactsOnlyMirrorIsSentWholeWithGitFalseAndReadsBackAsIs() {
    NodeMirror artifactsOnly =
        new NodeMirror(
            false,
            true,
            false,
            BOTH_ON.image(),
            BOTH_ON.clientId(),
            BOTH_ON.clientSecret(),
            BOTH_ON.tokenUrl(),
            null,
            null,
            null,
            BOTH_ON.registryUrl(),
            BOTH_ON.mirrorUrl(),
            null);
    Map<String, Object> wire = artifactsOnly.toWire();
    assertEquals(false, wire.get("git"));
    assertEquals(true, wire.get("artifacts"));
    assertEquals("https://registry.qits.example.eu", wire.get("registryUrl"));
    SystemRunnerAck ext = new SystemRunnerAck(SlotImages.NONE, null, null, artifactsOnly);
    SystemRunnerAck decoded =
        SystemRunnerAck.of(
            (Ack) CODEC.decode(CODEC.encode(new Ack(1, 4, List.of(), ext.extensions()))));
    assertEquals(artifactsOnly, decoded.nodeMirror());
    assertTrue(decoded.nodeMirror().any());
    assertFalse(decoded.nodeMirror().git());
  }

  @Test
  void aGitOnlyMirrorKeepsItsSpellingAndAMissingArtifactsKeyReadsAsFalse() {
    assertFalse(MIRROR_ON.toWire().containsKey("artifacts"), "false is left out");
    assertFalse(MIRROR_ON.toWire().containsKey("registryUrl"), "null is left out");
    assertFalse(MIRROR_ON.toWire().containsKey("mirrorUrl"));
    NodeMirror decoded = NodeMirror.of(MIRROR_ON.toWire());
    assertFalse(decoded.artifacts());
    assertEquals(MIRROR_ON, decoded);
    // both off is {"git": false} alone, whatever else the object held
    Map<String, Object> stray = new LinkedHashMap<>(BOTH_ON.toWire());
    stray.put("git", false);
    stray.put("artifacts", false);
    assertEquals(NodeMirror.OFF, NodeMirror.of(stray));
    assertEquals(Map.of("git", false), NodeMirror.OFF.toWire());
    assertThrows(
        IllegalArgumentException.class, () -> NodeMirror.of(Map.of("artifacts", "true")));
  }

  // --- the node mirror's resets (qits-3021) -------------------------------------------------------

  @Test
  void aResetGenerationRoundTripsThroughTheAckWhetherTheMirrorIsOnOrOff() {
    SystemRunnerAck off =
        new SystemRunnerAck(
            SlotImages.NONE, null, null, NodeMirror.OFF, new NodeMirrorResets(3));
    Map<String, Object> ackWire = CODEC.encode(new Ack(1, 4, List.of(), off.extensions()));
    assertEquals(Map.of("git", 3L), ackWire.get("nodeMirrorResets"));
    SystemRunnerAck decoded = SystemRunnerAck.of((Ack) CODEC.decode(ackWire));
    assertEquals(new NodeMirrorResets(3), decoded.nodeMirrorResets());
    assertEquals(NodeMirror.OFF, decoded.nodeMirrorOrOff());
    assertTrue(
        Json.write(ackWire).contains("\"nodeMirror\":{\"git\":false},\"nodeMirrorResets\":{\"git\":3}"),
        Json.write(ackWire));

    SystemRunnerAck on =
        new SystemRunnerAck(SlotImages.NONE, null, null, MIRROR_ON, new NodeMirrorResets(7));
    assertEquals(
        new NodeMirrorResets(7),
        SystemRunnerAck.of((Ack) CODEC.decode(CODEC.encode(new Ack(1, 4, List.of(), on.extensions()))))
            .nodeMirrorResets());
  }

  @Test
  void anAckWithoutResetsReadsAsNoneAndIsSpelledAsBefore() {
    SystemRunnerAck old = SystemRunnerAck.of(new Ack(1, 4));
    assertNull(old.nodeMirrorResets());
    assertEquals(NodeMirrorResets.NONE, old.nodeMirrorResetsOrNone());
    assertFalse(
        new SystemRunnerAck(SlotImages.NONE, null, null, MIRROR_ON)
            .extensions()
            .containsKey("nodeMirrorResets"),
        "the four-argument Ack is spelled as before");
    assertFalse(
        new SystemRunnerAck(SlotImages.NONE, null, null, MIRROR_ON, null)
            .extensions()
            .containsKey("nodeMirrorResets"));
  }

  // --- the builder's budget (qits-3957) ---------------------------------------------------------

  @Test
  void theBuilderMemoryRoundTripsThroughTheAckAndIsLeftOutWhileNone() {
    SystemRunnerAck with = new SystemRunnerAck(SlotImages.NONE, null, null, null, null, 40000);
    Map<String, Object> ackWire = CODEC.encode(new Ack(1, 4, List.of(), with.extensions()));
    assertTrue(Json.write(ackWire).contains("\"builderMemory\":40000"), Json.write(ackWire));
    assertEquals(
        Integer.valueOf(40000), SystemRunnerAck.of((Ack) CODEC.decode(ackWire)).builderMemory());

    assertNull(SystemRunnerAck.of(new Ack(1, 4)).builderMemory(), "a host before it");
    assertFalse(
        new SystemRunnerAck(SlotImages.NONE, null, null, MIRROR_ON, null)
            .extensions()
            .containsKey("builderMemory"),
        "the five-argument Ack is spelled as before");
    assertFalse(
        new SystemRunnerAck(SlotImages.NONE, null, null, null, null, 0)
            .extensions()
            .containsKey("builderMemory"),
        "none offered is left out");
    assertEquals(
        Integer.valueOf(6000), SystemRunnerAck.of(Map.of("builderMemory", 6000.0d)).builderMemory());
    assertThrows(
        IllegalArgumentException.class, () -> SystemRunnerAck.of(Map.of("builderMemory", 1.5d)));
    assertThrows(
        IllegalArgumentException.class, () -> SystemRunnerAck.of(Map.of("builderMemory", -1)));
  }

  @Test
  void aResetGenerationIsAWholeNonNegativeNumberAndAnAbsentOptionIsZero() {
    assertEquals(NodeMirrorResets.NONE, NodeMirrorResets.of(Map.of()));
    assertEquals(new NodeMirrorResets(2), NodeMirrorResets.of(Map.of("git", 2)));
    assertEquals(new NodeMirrorResets(2), NodeMirrorResets.of(Map.of("git", 2.0d)));
    assertThrows(IllegalArgumentException.class, () -> NodeMirrorResets.of(Map.of("git", "2")));
    assertThrows(IllegalArgumentException.class, () -> NodeMirrorResets.of(Map.of("git", 2.5d)));
    assertThrows(IllegalArgumentException.class, () -> NodeMirrorResets.of(Map.of("git", -1)));
  }

  @Test
  void anArtifactsResetGenerationRoundTripsAndIsLeftOutAtZero() {
    assertEquals(Map.of("git", 3L), new NodeMirrorResets(3, 0).toWire());
    assertEquals(new NodeMirrorResets(3), new NodeMirrorResets(3, 0));
    SystemRunnerAck both =
        new SystemRunnerAck(SlotImages.NONE, null, null, BOTH_ON, new NodeMirrorResets(3, 5));
    Map<String, Object> ackWire = CODEC.encode(new Ack(1, 4, List.of(), both.extensions()));
    assertTrue(
        Json.write(ackWire).contains("\"nodeMirrorResets\":{\"git\":3,\"artifacts\":5}"),
        Json.write(ackWire));
    assertEquals(
        new NodeMirrorResets(3, 5),
        SystemRunnerAck.of((Ack) CODEC.decode(ackWire)).nodeMirrorResets());
    assertEquals(new NodeMirrorResets(0, 2), NodeMirrorResets.of(Map.of("artifacts", 2)));
    assertThrows(
        IllegalArgumentException.class, () -> NodeMirrorResets.of(Map.of("artifacts", -1)));
    assertThrows(
        IllegalArgumentException.class, () -> NodeMirrorResets.of(Map.of("artifacts", 1.5d)));
  }

  @Test
  void aNodeMirrorNeverPrintsItsClientSecret() {
    String printed = MIRROR_ON.toString() + new SystemRunnerAck(null, null, null, MIRROR_ON);
    assertFalse(printed.contains("s3cr3t-value"), printed);
    assertTrue(printed.contains("clientSecret=***"), printed);
    assertTrue(printed.contains("node-mirror-client"), printed);
    assertTrue(NodeMirror.OFF.toString().contains("clientSecret=null"));
    String both = BOTH_ON.toString();
    assertFalse(both.contains("s3cr3t-value"), both);
    assertTrue(both.contains("artifacts=true"), both);
  }

  // --- the image option (qits-3005) -------------------------------------------------------------

  private static final NodeMirror ALL_ON =
      new NodeMirror(
          true,
          true,
          true,
          "registry.qits.example.eu/qits/qits-mirror-node:2026.1206.1",
          "node-mirror-client",
          "s3cr3t-value",
          "https://idp.qits.example.eu/idp/token",
          "https://githost.qits.example.eu/git",
          "https://events.qits.example.eu",
          "https://projects.qits.example.eu",
          "https://registry.qits.example.eu",
          "https://mirror.qits.example.eu",
          "https://mirror.qits.example.eu");

  private static final NodeMirror IMAGES_ONLY =
      new NodeMirror(
          false,
          false,
          true,
          "registry.qits.example.eu/qits/qits-mirror-node:2026.1206.1",
          "node-mirror-client",
          "s3cr3t-value",
          "https://idp.qits.example.eu/idp/token",
          null,
          null,
          null,
          "https://registry.qits.example.eu",
          null,
          "https://mirror.qits.example.eu");

  @Test
  void everyOptionRoundTripsThroughTheAckWithTheImageKeysInTheirPlace() {
    SystemRunnerAck ext = new SystemRunnerAck(SlotImages.NONE, null, null, ALL_ON);
    Map<String, Object> ackWire = CODEC.encode(new Ack(1, 4, List.of(), ext.extensions()));

    SystemRunnerAck decoded = SystemRunnerAck.of((Ack) CODEC.decode(ackWire));
    assertEquals(ext, decoded);
    assertTrue(decoded.nodeMirrorOrOff().any());
    assertTrue(
        Json.write(ackWire)
            .contains(
                "\"nodeMirror\":{\"git\":true,\"artifacts\":true,\"images\":true,"
                    + "\"image\":\"registry.qits.example.eu/qits/qits-mirror-node:2026.1206.1\","
                    + "\"clientId\":\"node-mirror-client\",\"clientSecret\":\"s3cr3t-value\","
                    + "\"tokenUrl\":\"https://idp.qits.example.eu/idp/token\","
                    + "\"githostUrl\":\"https://githost.qits.example.eu/git\","
                    + "\"eventsUrl\":\"https://events.qits.example.eu\","
                    + "\"projectsUrl\":\"https://projects.qits.example.eu\","
                    + "\"registryUrl\":\"https://registry.qits.example.eu\","
                    + "\"mirrorUrl\":\"https://mirror.qits.example.eu\","
                    + "\"imageMirrorUrl\":\"https://mirror.qits.example.eu\"}"),
        Json.write(ackWire));
  }

  @Test
  void anImagesOnlyMirrorIsGitFalseImagesTrueWithTheSharedRegistryUrlAndIsOn() {
    Map<String, Object> wire = IMAGES_ONLY.toWire();
    assertEquals(false, wire.get("git"));
    assertEquals(true, wire.get("images"));
    assertFalse(wire.containsKey("artifacts"), "false is left out");
    assertFalse(wire.containsKey("mirrorUrl"), "artifacts' url is null, so left out");
    assertEquals("https://registry.qits.example.eu", wire.get("registryUrl"));
    assertEquals("https://mirror.qits.example.eu", wire.get("imageMirrorUrl"));

    SystemRunnerAck ext = new SystemRunnerAck(SlotImages.NONE, null, null, IMAGES_ONLY);
    NodeMirror decoded =
        SystemRunnerAck.of(
                (Ack) CODEC.decode(CODEC.encode(new Ack(1, 4, List.of(), ext.extensions()))))
            .nodeMirrorOrOff();
    assertEquals(IMAGES_ONLY, decoded);
    assertTrue(decoded.any());
    assertFalse(decoded.git());
    assertFalse(decoded.artifacts());
    assertTrue(decoded.images());
  }

  @Test
  void aMissingImagesKeyReadsAsFalseAndAllOffIsOff() {
    assertFalse(MIRROR_ON.toWire().containsKey("images"), "false is left out");
    assertFalse(MIRROR_ON.toWire().containsKey("imageMirrorUrl"), "null is left out");
    assertFalse(BOTH_ON.toWire().containsKey("images"), "an artifacts host's object is as it was");
    NodeMirror old = NodeMirror.of(BOTH_ON.toWire());
    assertFalse(old.images());
    assertEquals(BOTH_ON, old);

    Map<String, Object> stray = new LinkedHashMap<>(ALL_ON.toWire());
    stray.put("git", false);
    stray.put("artifacts", false);
    stray.put("images", false);
    assertEquals(NodeMirror.OFF, NodeMirror.of(stray));
    assertFalse(NodeMirror.OFF.any());
    assertThrows(
        IllegalArgumentException.class, () -> NodeMirror.of(Map.of("git", false, "images", "true")));
  }

  @Test
  void anImagesResetRoundTripsBesideTheOthersAndAnAbsentImagesKeyIsZero() {
    SystemRunnerAck ack =
        new SystemRunnerAck(SlotImages.NONE, null, null, ALL_ON, new NodeMirrorResets(2, 3, 5));
    Map<String, Object> ackWire = CODEC.encode(new Ack(1, 4, List.of(), ack.extensions()));
    assertEquals(
        new NodeMirrorResets(2, 3, 5),
        SystemRunnerAck.of((Ack) CODEC.decode(ackWire)).nodeMirrorResets());
    assertTrue(
        Json.write(ackWire)
            .contains("\"nodeMirrorResets\":{\"git\":2,\"artifacts\":3,\"images\":5}"),
        Json.write(ackWire));
    assertEquals(Map.of("git", 2L, "images", 5L), new NodeMirrorResets(2, 0, 5).toWire());

    // No images reset asked: the object is spelled as before qits-3005.
    assertEquals(Map.of("git", 3L, "artifacts", 1L), new NodeMirrorResets(3, 1).toWire());
    assertEquals(new NodeMirrorResets(3, 1, 0), new NodeMirrorResets(3, 1));
    // An old host's (or an old record's) object reads images as 0.
    assertEquals(new NodeMirrorResets(4, 0, 0), NodeMirrorResets.of(Map.of("git", 4)));
    assertEquals(new NodeMirrorResets(0, 0, 6), NodeMirrorResets.of(Map.of("images", 6)));
    assertThrows(IllegalArgumentException.class, () -> NodeMirrorResets.of(Map.of("images", -1)));
    assertThrows(IllegalArgumentException.class, () -> NodeMirrorResets.of(Map.of("images", "1")));
  }

  @Test
  void anImageMirrorNeverPrintsItsClientSecret() {
    String printed = ALL_ON.toString() + IMAGES_ONLY;
    assertFalse(printed.contains("s3cr3t-value"), printed);
    assertTrue(printed.contains("images=true"), printed);
    assertTrue(printed.contains("imageMirrorUrl=https://mirror.qits.example.eu"), printed);
  }

  // --- release steps (qits-3372) ----------------------------------------------------------------

  @Test
  void aReleaseLeaseAndTheEstatesWorkVolumesAreSpelledLastAndRoundTrip() {
    LeaseEntry release =
        new LeaseEntry(
            L1,
            SlotType.RELEASE,
            DesiredState.RUNNING,
            new LeaseSpec(
                DESK_IMAGE,
                Map.of(SystemRunnerProtocol.RELEASE_STEP, "make"),
                "1001",
                new Limits("1g", null, null, null, null)),
            "h",
            "rel-qrels-rr-1",
            null);
    Estate estate = new Estate(List.of(release), List.of(), List.of(), List.of("rel-qrels-rr-1"));
    assertEquals(estate, CODEC.decode(CODEC.encode(estate)));
    assertJson(
        "{\"type\":\"estate\",\"leases\":[{\"leaseId\":\""
            + L1
            + "\",\"slotType\":\"RELEASE\",\"desired\":\"RUNNING\",\"spec\":{\"image\":\""
            + DESK_IMAGE
            + "\",\"env\":{\"QITS_RELEASE_STEP\":\"make\"},\"user\":\"1001\",\"limits\":"
            + "{\"memory\":\"1g\",\"memorySwap\":null,\"pidsLimit\":null,\"cpus\":null,"
            + "\"oomScoreAdj\":null}},\"specHash\":\"h\",\"workVolume\":\"rel-qrels-rr-1\","
            + "\"adopt\":null}],\"purges\":[],\"warmImages\":[],"
            + "\"workVolumes\":[\"rel-qrels-rr-1\"]}",
        estate);
  }

  // --- release isolation (qits-3510) -------------------------------------------------------------

  private static LeaseEntry releaseWith(MountPolicy policy) {
    return new LeaseEntry(
        L1,
        SlotType.RELEASE,
        DesiredState.RUNNING,
        new LeaseSpec(DESK_IMAGE, Map.of(), "1001", new Limits("1g", null, null, null, null), policy),
        "h",
        "rel-qrels-rr-1",
        null);
  }

  @Test
  void aMountPolicyIsSpelledAfterTheLimitsRoundTripsAndIsLeftOutWhenNull() {
    Estate estate = new Estate(List.of(releaseWith(MountPolicy.GIT_READ_ONLY)), List.of());
    assertEquals(estate, CODEC.decode(CODEC.encode(estate)));
    String limits =
        "\"limits\":{\"memory\":\"1g\",\"memorySwap\":null,\"pidsLimit\":null,\"cpus\":null,"
            + "\"oomScoreAdj\":null}";
    assertJson(
        "{\"type\":\"estate\",\"leases\":[{\"leaseId\":\""
            + L1
            + "\",\"slotType\":\"RELEASE\",\"desired\":\"RUNNING\",\"spec\":{\"image\":\""
            + DESK_IMAGE
            + "\",\"env\":{},\"user\":\"1001\","
            + limits
            + ",\"mountPolicy\":\"GIT_READ_ONLY\"},\"specHash\":\"h\",\"workVolume\":"
            + "\"rel-qrels-rr-1\",\"adopt\":null}],\"purges\":[],\"warmImages\":[],"
            + "\"workVolumes\":[]}",
        estate);
    Estate none = new Estate(List.of(releaseWith(null)), List.of());
    assertEquals(none, CODEC.decode(CODEC.encode(none)));
    assertTrue(
        Json.write(CODEC.encode(none)).contains(limits + "}"),
        "a spec without a policy is the document it always was");
    assertNull(new LeaseSpec(DESK_IMAGE, Map.of(), "1001", null).mountPolicy());
  }

  @Test
  void aSpecsRequiresIsSpelledAfterTheMountPolicyRoundTripsAndIsLeftOutWhenEmpty() {
    LeaseSpec plain = new LeaseSpec(DESK_IMAGE, Map.of(), "1001", new Limits("1g", null, null, null, null));
    LeaseSpec kvm =
        new LeaseSpec(
            plain.image(), plain.env(), plain.user(), plain.limits(), MountPolicy.GIT_READ_ONLY,
            List.of("kvm"));
    Estate estate =
        new Estate(
            List.of(
                new LeaseEntry(
                    L1, SlotType.RELEASE, DesiredState.RUNNING, kvm, "h", "rel-qrels-rr-1", null)),
            List.of());
    assertEquals(estate, CODEC.decode(CODEC.encode(estate)));
    String wire = Json.write(CODEC.encode(estate));
    assertTrue(
        wire.contains("\"mountPolicy\":\"GIT_READ_ONLY\",\"requires\":[\"kvm\"]}"), wire);
    assertEquals(List.of(), plain.requires());
    assertFalse(
        Json.write(CODEC.encode(new Estate(List.of(releaseWith(null)), List.of())))
            .contains("requires"),
        "a spec that requires nothing is the document it always was");
  }

  @Test
  void aMountPolicyThisVersionDoesNotKnowIsMalformedNeverIgnored() {
    for (Object unknown : List.of("GIT_READ_WRITE", "git_read_only", "")) {
      Map<String, Object> spec = new LinkedHashMap<>();
      spec.put("image", DESK_IMAGE);
      spec.put("user", "1001");
      spec.put("mountPolicy", unknown);
      assertMalformed(
          estateOf(
              Map.of(
                  "leaseId", L1, "slotType", "RELEASE", "desired", "RUNNING", "spec", spec,
                  "specHash", "h", "workVolume", "rel-a")));
    }
  }

  @Test
  void anExecsSecretFilesIsSpelledLastWhenTrueRoundTripsAndIsLeftOutWhenFalse() {
    Exec files =
        new Exec(
            R1, ExecOp.START, L1, "e1", List.of("make"), Map.of("QITS_TOKEN", "s3cr3t"), "/w",
            null, null, null, null, true);
    assertJson(
        "{\"type\":\"exec\",\"requestId\":\""
            + R1
            + "\",\"op\":\"START\",\"leaseId\":\""
            + L1
            + "\",\"execId\":\"e1\",\"argv\":[\"make\"],\"env\":{\"QITS_TOKEN\":\"s3cr3t\"},"
            + "\"workdir\":\"/w\",\"offset\":null,\"workVolume\":null,\"secretEnv\":null,"
            + "\"execIds\":null,\"secretFiles\":true}",
        files);
    assertEquals(files, CODEC.decode(CODEC.encode(files)));
    assertTrue(files.toString().contains("secretFiles=true"), files::toString);
    assertFalse(files.toString().contains("s3cr3t"), files::toString);
    Exec plain =
        new Exec(R1, ExecOp.START, L1, "e1", List.of("make"), Map.of(), "/w", null);
    assertFalse(CODEC.encode(plain).containsKey("secretFiles"));
    assertFalse(((Exec) CODEC.decode(CODEC.encode(plain))).secretFiles());
    Map<String, Object> explicitFalse = new LinkedHashMap<>(CODEC.encode(plain));
    explicitFalse.put("secretFiles", false);
    assertFalse(((Exec) CODEC.decode(explicitFalse)).secretFiles());
  }

  @Test
  void aSecretFilesThatIsNoBooleanIsMalformed() {
    for (Object unreadable : List.of("true", 1, "yes")) {
      Map<String, Object> wire =
          new LinkedHashMap<>(
              CODEC.encode(new Exec(R1, ExecOp.START, L1, "e1", List.of("x"), Map.of(), null, null)));
      wire.put("secretFiles", unreadable);
      assertMalformed(wire);
    }
  }

  private static final String GC_IMAGES_BODY =
      "{\"dryRun\":false,\"minAge\":\"PT2H\",\"keep\":[\"a:1\"],\"keepPrefixes\":[\"qits/\"]}";

  @Test
  void theHostCleanupOpsAreUnnamedDockerOpsWhoseBodyIsSpelledLastAsAString() {
    assertJson(
        "{\"type\":\"docker\",\"requestId\":\""
            + R1
            + "\",\"op\":\"GC_IMAGES\",\"name\":null,\"tail\":null,\"since\":null,"
            + "\"argv\":null,\"timeoutSeconds\":null,\"gc\":"
            + "\"{\\\"dryRun\\\":false,\\\"minAge\\\":\\\"PT2H\\\",\\\"keep\\\":[\\\"a:1\\\"],"
            + "\\\"keepPrefixes\\\":[\\\"qits/\\\"]}\"}",
        new Docker(R1, DockerOp.GC_IMAGES, null, null, null, null, null, GC_IMAGES_BODY));
    for (DockerOp op : List.of(DockerOp.GC_IMAGES, DockerOp.GC_VOLUMES, DockerOp.GC_BUILD_CACHE)) {
      assertFalse(op.named(), op::name);
    }
    Docker decoded =
        (Docker)
            CODEC.decode(
                CODEC.encode(
                    new Docker(R1, DockerOp.GC_IMAGES, null, null, null, null, null, GC_IMAGES_BODY)));
    assertEquals(GC_IMAGES_BODY, decoded.gc());
  }

  @Test
  void aDockerFrameWithoutABodyLeavesTheKeyOutAndReadsAsNone() {
    Map<String, Object> wire =
        CODEC.encode(new Docker(R1, DockerOp.GC_VOLUMES, null, null, null, null, null));
    assertFalse(wire.containsKey("gc"));
    assertNull(((Docker) CODEC.decode(wire)).gc());
  }

  @Test
  void anEstatesHostCleanupIsSpelledLastRoundTripsAndIsLeftOutWhileNull() {
    assertJson(
        "{\"type\":\"estate\",\"leases\":[],\"purges\":[],\"warmImages\":[],"
            + "\"workVolumes\":[],\"hostCleanup\":\"NODE\"}",
        new Estate(List.of(), List.of(), List.of(), List.of(), "NODE"));
    Estate decoded =
        (Estate) CODEC.decode(CODEC.encode(new Estate(List.of(), List.of(), List.of(), List.of(), "OWN")));
    assertEquals("OWN", decoded.hostCleanup());
    Map<String, Object> old = CODEC.encode(new Estate(List.of(), List.of()));
    assertFalse(old.containsKey("hostCleanup"));
    assertNull(((Estate) CODEC.decode(old)).hostCleanup());
  }

  @Test
  void anEstateWithoutWorkVolumesNamesNoneAsEveryServerBeforeItSends() {
    Map<String, Object> old = new LinkedHashMap<>();
    old.put("type", "estate");
    old.put("leases", List.of());
    old.put("purges", List.of());
    old.put("warmImages", List.of());
    assertEquals(List.of(), ((Estate) CODEC.decode(old)).workVolumes());
    old.put("workVolumes", null);
    assertEquals(List.of(), ((Estate) CODEC.decode(old)).workVolumes());
    old.put("workVolumes", List.of("rel-qrels-rr-1"));
    assertEquals(List.of("rel-qrels-rr-1"), ((Estate) CODEC.decode(old)).workVolumes());
    assertMalformed(Map.of("type", "estate", "leases", List.of(), "workVolumes", "not-a-list"));
    assertEquals(List.of(), new Estate(List.of(), List.of(), List.of()).workVolumes());
  }

  @Test
  void theReleaseImagePrefixIsSpelledLastInSlotImagesAndAnAckWithoutItReadsAsNone() {
    SystemRunnerAck ext =
        new SystemRunnerAck(
            new SlotImages(
                "registry.qits.example.eu/qits/workspace",
                "registry.qits.example.eu/qits/project-agent",
                "registry.qits.example.eu/qits/build-images"),
            null,
            null);
    Map<String, Object> ackWire = CODEC.encode(new Ack(1, 4, List.of(), ext.extensions()));
    assertEquals(ext, SystemRunnerAck.of((Ack) CODEC.decode(ackWire)));
    assertEquals(
        "{\"type\":\"ack\",\"capabilityVersion\":1,\"slots\":4,\"slotImages\":{\"workspace\":"
            + "\"registry.qits.example.eu/qits/workspace\",\"desk\":"
            + "\"registry.qits.example.eu/qits/project-agent\",\"release\":"
            + "\"registry.qits.example.eu/qits/build-images\"},\"probeImage\":null,"
            + "\"registryMirrors\":null,\"adoptedLeases\":[]}",
        Json.write(ackWire));
    SlotImages before =
        new SlotImages(
            "registry.qits.example.eu/qits/workspace",
            "registry.qits.example.eu/qits/project-agent",
            null);
    SystemRunnerAck beforeAck = new SystemRunnerAck(before, null, null);
    Map<String, Object> oldWire = CODEC.encode(new Ack(1, 4, List.of(), beforeAck.extensions()));
    assertFalse(Json.write(oldWire).contains("release"), "no release key while there is none");
    SlotImages decoded = SystemRunnerAck.of((Ack) CODEC.decode(oldWire)).slotImages();
    assertEquals(before, decoded);
    assertNull(decoded.of(SlotType.RELEASE), "no release prefix: every RELEASE lease is refused");
  }

  @Test
  void aLogPageIsADockerOpSpelledByItsName() {
    assertJson(
        "{\"type\":\"docker\",\"requestId\":\""
            + R1
            + "\",\"op\":\"LOG_PAGE\",\"name\":\""
            + LEASE_CONTAINER
            + "\",\"tail\":null,\"since\":\"0\",\"argv\":null,\"timeoutSeconds\":null}",
        new Docker(R1, DockerOp.LOG_PAGE, LEASE_CONTAINER, null, "0", null, null));
    assertTrue(DockerOp.LOG_PAGE.named());
  }

  @Test
  void theNodesDiskUsageIsADockerOpThatNamesNothing() {
    assertJson(
        "{\"type\":\"docker\",\"requestId\":\""
            + R1
            + "\",\"op\":\"DISK_USAGE\",\"name\":null,"
            + "\"tail\":null,\"since\":null,\"argv\":null,\"timeoutSeconds\":null}",
        new Docker(R1, DockerOp.DISK_USAGE, null, null, null, null, null));
    assertFalse(DockerOp.DISK_USAGE.named());
  }

  @Test
  void thisTargetsVolumeSizesAreADockerOpThatNamesNothing() {
    assertJson(
        "{\"type\":\"docker\",\"requestId\":\""
            + R1
            + "\",\"op\":\"VOLUME_SIZES\",\"name\":null,"
            + "\"tail\":null,\"since\":null,\"argv\":null,\"timeoutSeconds\":null}",
        new Docker(R1, DockerOp.VOLUME_SIZES, null, null, null, null, null));
    assertFalse(DockerOp.VOLUME_SIZES.named());
  }

  // --- the golden spelling ---------------------------------------------------------------------

  private static final String FULL_SPEC_JSON =
      "{\"image\":\""
          + WS_IMAGE
          + "\",\"env\":{\"QITS_TOKEN\":\"qits_tok_X\",\"TZ\":\"Europe/Berlin\"},\"user\":\"1000\","
          + "\"limits\":{\"memory\":\"4g\",\"memorySwap\":\"8g\",\"pidsLimit\":4096,\"cpus\":\"2\","
          + "\"oomScoreAdj\":600}}";

  @Test
  void eachFrameIsSpelledExactlyAsTheDossierSaysKeyOrderIncluded() {
    assertJson(
        "{\"type\":\"estate\",\"leases\":["
            + "{\"leaseId\":\""
            + L1
            + "\",\"slotType\":\"WORKSPACE\",\"desired\":\"RUNNING\",\"spec\":"
            + FULL_SPEC_JSON
            + ",\"specHash\":\"sha256:aaa\",\"workVolume\":\"ws-42\",\"adopt\":{\"container\":\""
            + OLD_WS
            + "\",\"volume\":\""
            + OLD_WS
            + "\"}},"
            + "{\"leaseId\":\""
            + L2
            + "\",\"slotType\":\"DESK\",\"desired\":\"ENDED\",\"spec\":null,\"specHash\":null,"
            + "\"workVolume\":\"desk-7\",\"adopt\":null}],"
            + "\"purges\":[\"qits-system-runner-work-ws-9-1a2b3c4d\"],"
            + "\"warmImages\":[\""
            + WARM_TAG
            + "\",\""
            + WARM_DIGEST
            + "\"],\"workVolumes\":[]}",
        new Estate(
            List.of(workspace(), endedDesk()),
            List.of("qits-system-runner-work-ws-9-1a2b3c4d"),
            List.of(WARM_TAG, WARM_DIGEST)));
    assertJson(
        "{\"type\":\"estate\",\"leases\":[],\"purges\":[],\"warmImages\":[],"
            + "\"workVolumes\":[]}",
        new Estate(List.of(), null, null));
    assertJson("{\"type\":\"probeLogin\"}", new ProbeLogin());
    assertJson("{\"type\":\"healthCheck\",\"requestId\":\"req-1\"}", new HealthCheck("req-1"));
    assertJson(
        "{\"type\":\"inventory\",\"leases\":["
            + "{\"leaseId\":\""
            + L1
            + "\",\"state\":\"RUNNING\",\"specHash\":\"sha256:aaa\",\"exitCode\":null,"
            + "\"detail\":null},"
            + "{\"leaseId\":\"l2\",\"state\":\"EXITED\",\"specHash\":\"h\",\"exitCode\":137,"
            + "\"detail\":null}],"
            + "\"volumes\":[\"qits-system-runner-work-ws-42-1a2b3c4d\"]}",
        new Inventory(
            List.of(
                new LeaseReport(L1, LeaseState.RUNNING, "sha256:aaa", null, null),
                new LeaseReport("l2", LeaseState.EXITED, "h", 137, null)),
            List.of("qits-system-runner-work-ws-42-1a2b3c4d")));
    assertJson(
        "{\"type\":\"loginState\",\"claude\":\"PRESENT\",\"kimi\":\"UNKNOWN\","
            + "\"checkedAt\":\"2026-10-23T07:00:00Z\",\"volume\":\"qits-system-runner-dot-claude-1a2b3c4d\"}",
        new LoginState(
            LoginPresence.PRESENT,
            LoginPresence.UNKNOWN,
            "2026-10-23T07:00:00Z",
            "qits-system-runner-dot-claude-1a2b3c4d"));
    assertJson(
        "{\"type\":\"healthChecked\",\"ok\":true,\"detail\":\"fine\",\"requestId\":\"req-1\","
            + "\"checks\":[{\"name\":\"login\",\"ok\":true,\"detail\":\"x\",\"data\":{}}]}",
        new HealthChecked(
            true, "fine", "req-1", List.of(new CheckResult("login", true, "x", Map.of()))));
  }

  @Test
  void theUsageFrameSpellsEachReadingAndLeavesOutWhatTheRunnerCouldNotRead() {
    assertJson(
        "{\"type\":\"usage\",\"cpuBusyPercent\":37.5,\"cpuCount\":16,"
            + "\"memoryTotalBytes\":34359738368,\"memoryAvailableBytes\":21474836480,"
            + "\"diskTotalBytes\":549755813888,\"diskUsedBytes\":214748364800}",
        new NodeUsage(37.5, 16, 32L << 30, 20L << 30, 512L << 30, 200L << 30));
    assertJson(
        "{\"type\":\"usage\",\"cpuCount\":4}", new NodeUsage(null, 4, null, null, null, null));
  }

  @Test
  void theInventorysMemoryFactsAreSpelledAfterTheOldFieldsAndLeftOutWhenNull() {
    assertJson(
        "{\"type\":\"inventory\",\"leases\":["
            + "{\"leaseId\":\"l2\",\"state\":\"EXITED\",\"specHash\":\"h\",\"exitCode\":137,"
            + "\"detail\":null,\"oomKills\":1,\"oomEvents\":1,\"memoryPeakBytes\":4294967296,"
            + "\"oomKilled\":true},"
            + "{\"leaseId\":\"l3\",\"state\":\"RUNNING\",\"specHash\":\"h\",\"exitCode\":null,"
            + "\"detail\":null,\"oomKills\":0}],"
            + "\"volumes\":[],"
            + "\"node\":{\"nodeOomKills\":292,\"kernelOomKills\":297,"
            + "\"memoryMaxBytes\":34359738368,\"memoryTotalBytes\":68719476736}}",
        new Inventory(
            List.of(
                new LeaseReport("l2", LeaseState.EXITED, "h", 137, null, 1L, 1L, 4L << 30, true),
                new LeaseReport("l3", LeaseState.RUNNING, "h", null, null, 0L, null, null, null)),
            List.of(),
            new NodeMemory(292L, 297L, 32L << 30, 64L << 30, null)));
    // A bare host's root has no memory.events and no limit: only the kernel's count is left.
    assertJson(
        "{\"type\":\"inventory\",\"leases\":[],\"volumes\":[],"
            + "\"node\":{\"kernelOomKills\":297}}",
        new Inventory(List.of(), List.of(), new NodeMemory(null, 297L, null, null, null)));
    // qits-2362: that same bare host still has a MemTotal, spelled last, after memoryMaxBytes.
    assertJson(
        "{\"type\":\"inventory\",\"leases\":[],\"volumes\":[],"
            + "\"node\":{\"kernelOomKills\":297,\"memoryTotalBytes\":17179869184}}",
        new Inventory(List.of(), List.of(), new NodeMemory(null, 297L, null, 16L << 30, null)));
    // qits-2503: the builder's cap is spelled after memoryTotalBytes, and alone when it is all the
    // node knows.
    assertJson(
        "{\"type\":\"inventory\",\"leases\":[],\"volumes\":[],"
            + "\"node\":{\"kernelOomKills\":297,\"memoryTotalBytes\":17179869184,"
            + "\"builderMemoryBytes\":6442450944}}",
        new Inventory(
            List.of(), List.of(), new NodeMemory(null, 297L, null, 16L << 30, 6L << 30)));
    assertJson(
        "{\"type\":\"inventory\",\"leases\":[],\"volumes\":[],"
            + "\"node\":{\"builderMemoryBytes\":12884901888}}",
        new Inventory(List.of(), List.of(), new NodeMemory(null, null, null, null, 12L << 30)));
    // qits-2568: the builder gate's width is spelled last, after builderMemoryBytes.
    assertJson(
        "{\"type\":\"inventory\",\"leases\":[],\"volumes\":[],"
            + "\"node\":{\"builderMemoryBytes\":17179869184,\"builderConcurrentBuilds\":2}}",
        new Inventory(List.of(), List.of(), new NodeMemory(null, null, null, null, 16L << 30, 2)));
    // qits-2844: available memory, swap and pressure are spelled last, after
    // builderConcurrentBuilds.
    assertJson(
        "{\"type\":\"inventory\",\"leases\":[],\"volumes\":[],"
            + "\"node\":{\"builderMemoryBytes\":17179869184,\"builderConcurrentBuilds\":2,"
            + "\"memoryAvailableBytes\":17179869184,\"swapTotalBytes\":4294967296,"
            + "\"swapFreeBytes\":1073741824,\"memoryPressureFullAvg300\":12.5}}",
        new Inventory(
            List.of(),
            List.of(),
            new NodeMemory(
                null, null, null, null, 16L << 30, 2, 16L << 30, 4L << 30, 1L << 30, 12.5)));
    // alone when it is all the node knows.
    assertJson(
        "{\"type\":\"inventory\",\"leases\":[],\"volumes\":[],"
            + "\"node\":{\"memoryAvailableBytes\":8589934592}}",
        new Inventory(
            List.of(),
            List.of(),
            new NodeMemory(null, null, null, null, null, null, 8L << 30, null, null, null)));
    // 0.0 is a real pressure reading, not an absence, so it is spelled too.
    assertJson(
        "{\"type\":\"inventory\",\"leases\":[],\"volumes\":[],"
            + "\"node\":{\"memoryPressureFullAvg300\":0.0}}",
        new Inventory(
            List.of(),
            List.of(),
            new NodeMemory(null, null, null, null, null, null, null, null, null, 0.0)));
    // qits-3958: the CPU count and load are spelled last, after memoryPressureFullAvg300.
    assertJson(
        "{\"type\":\"inventory\",\"leases\":[],\"volumes\":[],"
            + "\"node\":{\"memoryPressureFullAvg300\":0.0,\"cpuCount\":24,\"cpuLoad1\":3.5}}",
        new Inventory(
            List.of(),
            List.of(),
            new NodeMemory(null, null, null, null, null, null, null, null, null, 0.0, 24, 3.5)));
    // A load of 0.0 is a reading, so it is spelled too.
    assertJson(
        "{\"type\":\"inventory\",\"leases\":[],\"volumes\":[],"
            + "\"node\":{\"cpuCount\":8,\"cpuLoad1\":0.0}}",
        new Inventory(
            List.of(),
            List.of(),
            new NodeMemory(null, null, null, null, null, null, null, null, null, null, 8, 0.0)));
  }

  @Test
  void theResolversAndTheGenerationAreSpelledLastAndLeftOutAtTheirDefaults() {
    assertJson(
        "{\"type\":\"inventory\",\"leases\":["
            + "{\"leaseId\":\"l1\",\"state\":\"RUNNING\",\"specHash\":\"h\",\"exitCode\":null,"
            + "\"detail\":null,\"oomKills\":0,\"resolvers\":[\"100.96.0.1\",\"192.168.188.1\"]},"
            + "{\"leaseId\":\"l2\",\"state\":\"RUNNING\",\"specHash\":\"h\",\"exitCode\":null,"
            + "\"detail\":null,\"resolversStale\":true},"
            + "{\"leaseId\":\"l3\",\"state\":\"RUNNING\",\"specHash\":\"h\",\"exitCode\":null,"
            + "\"detail\":null}],"
            + "\"volumes\":[]}",
        new Inventory(
            List.of(
                new LeaseReport(
                    "l1",
                    LeaseState.RUNNING,
                    "h",
                    null,
                    null,
                    0L,
                    null,
                    null,
                    null,
                    List.of("100.96.0.1", "192.168.188.1"),
                    false),
                new LeaseReport(
                    "l2", LeaseState.RUNNING, "h", null, null, null, null, null, null, null, true),
                new LeaseReport("l3", LeaseState.RUNNING, "h", null, null)),
            List.of()));
    assertJson(
        "{\"type\":\"estate\",\"leases\":["
            + "{\"leaseId\":\"l1\",\"slotType\":\"DESK\",\"desired\":\"ENDED\",\"spec\":null,"
            + "\"specHash\":null,\"workVolume\":\"desk-7\",\"adopt\":null,\"generation\":2},"
            + "{\"leaseId\":\"l2\",\"slotType\":\"DESK\",\"desired\":\"ENDED\",\"spec\":null,"
            + "\"specHash\":null,\"workVolume\":\"desk-7\",\"adopt\":null}],"
            + "\"purges\":[],\"warmImages\":[],\"workVolumes\":[]}",
        new Estate(
            List.of(
                new LeaseEntry("l1", SlotType.DESK, DesiredState.ENDED, null, null, "desk-7", null, 2),
                new LeaseEntry("l2", SlotType.DESK, DesiredState.ENDED, null, null, "desk-7", null)),
            List.of()));
  }

  @Test
  void framesWithoutTheResolversOrTheGenerationReadAsTheDefaults() {
    Map<String, Object> lease = new LinkedHashMap<>();
    lease.put("leaseId", L1);
    lease.put("state", "RUNNING");
    lease.put("specHash", "h");
    Map<String, Object> inventory = new LinkedHashMap<>();
    inventory.put("type", "inventory");
    inventory.put("leases", List.of(lease));
    inventory.put("volumes", List.of());
    LeaseReport report = ((Inventory) CODEC.decode(inventory)).leases().getFirst();
    assertEquals(List.of(), report.resolvers());
    assertEquals(false, report.resolversStale());
    lease.put("resolvers", null);
    lease.put("resolversStale", null);
    report = ((Inventory) CODEC.decode(inventory)).leases().getFirst();
    assertEquals(List.of(), report.resolvers());
    assertEquals(false, report.resolversStale());

    Estate estate =
        (Estate) CODEC.decode(estateOf(Map.of("leaseId", L2, "slotType", "DESK", "desired", "ENDED")));
    assertEquals(0, estate.leases().getFirst().generation());
    // Either box for a number, as for every other one.
    estate =
        (Estate)
            CODEC.decode(
                estateOf(
                    Map.of("leaseId", L2, "slotType", "DESK", "desired", "ENDED", "generation", 4)));
    assertEquals(4, estate.leases().getFirst().generation());
  }

  @Test
  void aNegativeGenerationIsMalformedAndRefusedByTheRecord() {
    assertMalformed(
        estateOf(Map.of("leaseId", L2, "slotType", "DESK", "desired", "ENDED", "generation", -1)));
    assertThrows(
        IllegalArgumentException.class,
        () -> new LeaseEntry(L2, SlotType.DESK, DesiredState.ENDED, null, null, null, null, -1));
  }

  @Test
  void theSignInFramesAreSpelledExactlyAsTheContractSaysKeyOrderIncluded() {
    assertJson(
        "{\"type\":\"signIn\",\"signInId\":\"" + S1 + "\",\"harness\":\"kimi\"}",
        new SignIn(S1, "kimi"));
    assertJson(
        "{\"type\":\"signInCode\",\"signInId\":\"" + S1 + "\",\"code\":\"abc#def\"}",
        new SignInCode(S1, "abc#def"));
    assertJson(
        "{\"type\":\"signInCancel\",\"signInId\":\"" + S1 + "\"}", new SignInCancel(S1));
    assertJson(
        "{\"type\":\"signInProgress\",\"signInId\":\""
            + S1
            + "\",\"harness\":\"kimi\",\"state\":\"AWAITING_BROWSER\",\"url\":\""
            + KIMI_URL
            + "\",\"userCode\":\"ABCD-1234\",\"detail\":null}",
        new SignInProgress(
            S1, "kimi", SignInState.AWAITING_BROWSER, KIMI_URL, "ABCD-1234", null));
  }

  @Test
  void theDockerFramesAreSpelledExactlyAsTheDossierSaysKeyOrderIncluded() {
    assertJson(
        "{\"type\":\"docker\",\"requestId\":\""
            + R1
            + "\",\"op\":\"EXEC\",\"name\":\""
            + LEASE_CONTAINER
            + "\",\"tail\":null,\"since\":null,\"argv\":[\"cat\",\"/etc/os-release\"],"
            + "\"timeoutSeconds\":30}",
        new Docker(
            R1, DockerOp.EXEC, LEASE_CONTAINER, null, null, List.of("cat", "/etc/os-release"), 30));
    assertJson(
        "{\"type\":\"docker\",\"requestId\":\""
            + R1
            + "\",\"op\":\"LIST_VOLUMES\",\"name\":null,\"tail\":null,\"since\":null,"
            + "\"argv\":null,\"timeoutSeconds\":null}",
        new Docker(R1, DockerOp.LIST_VOLUMES, null, null, null, null, null));
    assertJson(
        "{\"type\":\"docker-result\",\"requestId\":\""
            + R1
            + "\",\"status\":\"OK\",\"body\":\"hi\\n\",\"truncated\":false,\"exitCode\":0,"
            + "\"stderr\":\"\"}",
        new DockerResult(R1, DockerStatus.OK, "hi\n", false, 0, ""));
    assertJson(
        "{\"type\":\"docker-result\",\"requestId\":\""
            + R1
            + "\",\"status\":\"REFUSED\",\"body\":\"\",\"truncated\":false,\"exitCode\":null,"
            + "\"stderr\":null}",
        new DockerResult(R1, DockerStatus.REFUSED, null, false, null, null));
  }

  @Test
  void aDockerFrameWithoutAUuidRequestIdOrWithAnUnknownOpOrStatusIsMalformed() {
    assertMalformed(Map.of("type", "docker", "op", "LIST_CONTAINERS"));
    assertMalformed(Map.of("type", "docker", "requestId", "req-1", "op", "LIST_CONTAINERS"));
    assertMalformed(Map.of("type", "docker", "requestId", R1.toString()));
    assertMalformed(Map.of("type", "docker", "requestId", R1.toString(), "op", "PRUNE"));
    assertMalformed(
        Map.of("type", "docker", "requestId", R1.toString(), "op", "LOGS", "tail", "x"));
    assertMalformed(Map.of("type", "docker-result", "status", "OK", "body", ""));
    assertMalformed(Map.of("type", "docker-result", "requestId", R1.toString()));
    assertMalformed(
        Map.of("type", "docker-result", "requestId", R1.toString(), "status", "MAYBE"));
  }

  @Test
  void aDockerResultReadsAnAbsentBodyAsEmptyAndEitherBoxForItsNumbers() {
    assertEquals(
        new DockerResult(R1, DockerStatus.OK, "", false, 3, null),
        CODEC.decode(
            Map.of(
                "type", "docker-result", "requestId", R1.toString(), "status", "OK", "exitCode",
                3L)));
    assertEquals(
        new Docker(R1, DockerOp.LOGS, LEASE_CONTAINER, 5000, null, null, null),
        CODEC.decode(
            Map.of(
                "type", "docker", "requestId", R1.toString(), "op", "LOGS", "name", LEASE_CONTAINER,
                "tail", 5000.0)));
  }

  @Test
  void aSignInFrameWithoutItsIdHarnessCodeOrAKnownStateIsMalformed() {
    assertMalformed(Map.of("type", "signIn", "harness", "claude"));
    assertMalformed(Map.of("type", "signIn", "signInId", S1));
    assertMalformed(Map.of("type", "signInCode", "signInId", S1));
    assertMalformed(Map.of("type", "signInCode", "code", "abc"));
    assertMalformed(Map.of("type", "signInCancel"));
    assertMalformed(Map.of("type", "signInProgress", "signInId", S1));
    assertMalformed(Map.of("type", "signInProgress", "signInId", S1, "state", "WAITING"));
    assertMalformed(Map.of("type", "signInProgress", "state", "STARTING"));
  }

  @Test
  void aSignInCodeNeverPrintsItsCodeAndTheTerminalStatesAreTheFourEnds() {
    assertEquals(
        "SignInCode[signInId=" + S1 + ", code=<redacted>]",
        new SignInCode(S1, "secret-code").toString());
    assertEquals(
        Set.of(
            SignInState.SUCCEEDED, SignInState.FAILED, SignInState.EXPIRED, SignInState.CANCELLED),
        Arrays.stream(SignInState.values())
            .filter(SignInState::terminal)
            .collect(Collectors.toSet()));
  }

  private static void assertJson(String expected, SystemRunnerMessage frame) {
    assertEquals(expected, Json.write(CODEC.encode(frame)), () -> "spelling of " + frame);
  }

  // --- tolerance and refusals --------------------------------------------------------------------

  @Test
  void unknownFieldsAreIgnoredAndEitherBoxForANumberIsFine() {
    Map<String, Object> estate =
        new LinkedHashMap<>(CODEC.encode(new Estate(List.of(workspace()), List.of())));
    estate.put("priority", 7);
    @SuppressWarnings("unchecked")
    Map<String, Object> lease =
        new LinkedHashMap<>(((List<Map<String, Object>>) estate.get("leases")).getFirst());
    @SuppressWarnings("unchecked")
    Map<String, Object> spec = new LinkedHashMap<>((Map<String, Object>) lease.get("spec"));
    @SuppressWarnings("unchecked")
    Map<String, Object> limits = new LinkedHashMap<>((Map<String, Object>) spec.get("limits"));
    limits.put("pidsLimit", 4096); // an Integer, as Jackson decodes a small number
    spec.put("limits", limits);
    spec.put("network", "qits-net"); // a field this version cannot express is not obeyed
    spec.put("hostDockerSocket", true);
    spec.put("mounts", List.of(Map.of("source", "/", "target", "/host")));
    lease.put("spec", spec);
    estate.put("leases", List.of(lease));
    assertEquals(new Estate(List.of(workspace()), List.of()), CODEC.decode(estate));
  }

  @Test
  void anInventoryOfTheOldShapeDecodesWithEveryMemoryFactNull() {
    Map<String, Object> lease = new LinkedHashMap<>();
    lease.put("leaseId", L1);
    lease.put("state", "EXITED");
    lease.put("specHash", "h");
    lease.put("exitCode", 137);
    lease.put("detail", null);
    Map<String, Object> old = new LinkedHashMap<>();
    old.put("type", "inventory");
    old.put("leases", List.of(lease));
    old.put("volumes", List.of());
    Inventory inventory = (Inventory) CODEC.decode(old);
    assertEquals(
        new Inventory(
            List.of(new LeaseReport(L1, LeaseState.EXITED, "h", 137, null)), List.of(), null),
        inventory);
    LeaseReport report = inventory.leases().getFirst();
    assertNull(report.oomKills());
    assertNull(report.oomEvents());
    assertNull(report.memoryPeakBytes());
    assertNull(report.oomKilled());
    assertNull(inventory.node());

    // Either box for a number, a null node, and a node that is not an object all read tolerantly.
    lease.put("oomKills", 3);
    lease.put("memoryPeakBytes", 4.294967296E9);
    lease.put("oomKilled", "yes");
    old.put("node", "not-an-object");
    Inventory tolerant = (Inventory) CODEC.decode(old);
    assertEquals(3L, tolerant.leases().getFirst().oomKills());
    assertEquals(4L << 30, tolerant.leases().getFirst().memoryPeakBytes());
    assertNull(tolerant.leases().getFirst().oomKilled());
    assertNull(tolerant.node());
    old.put("node", null);
    assertNull(((Inventory) CODEC.decode(old)).node());
    old.put("node", Map.of("kernelOomKills", 5));
    assertEquals(new NodeMemory(null, 5L, null, null, null), ((Inventory) CODEC.decode(old)).node());

    // qits-2362: a payload from before memoryTotalBytes existed decodes it as null, and a payload
    // that carries it decodes it like any other node field.
    old.put("node", Map.of("kernelOomKills", 5, "memoryTotalBytes", 17179869184L));
    assertEquals(
        new NodeMemory(null, 5L, null, 16L << 30, null), ((Inventory) CODEC.decode(old)).node());

    // qits-2503: the same for builderMemoryBytes — absent in a payload from before it (above, null)
    // or from a runner without a build plane, read like any other node field when present.
    old.put(
        "node",
        Map.of(
            "kernelOomKills", 5, "memoryTotalBytes", 17179869184L, "builderMemoryBytes", 6442450944L));
    assertEquals(
        new NodeMemory(null, 5L, null, 16L << 30, 6L << 30),
        ((Inventory) CODEC.decode(old)).node());

    // qits-2568: builderConcurrentBuilds is null from a runner before it (above), and read when
    // present.
    old.put("node", Map.of("builderMemoryBytes", 8589934592L, "builderConcurrentBuilds", 1));
    assertEquals(
        new NodeMemory(null, null, null, null, 8L << 30, 1),
        ((Inventory) CODEC.decode(old)).node());

    // qits-2844: a payload from before memoryAvailableBytes, swapTotalBytes, swapFreeBytes and
    // memoryPressureFullAvg300 existed decodes every one of them as null (above), and a payload
    // that carries them decodes each like any other node field.
    old.put(
        "node",
        Map.of(
            "builderMemoryBytes",
            8589934592L,
            "builderConcurrentBuilds",
            1,
            "memoryAvailableBytes",
            17179869184L,
            "swapTotalBytes",
            4294967296L,
            "swapFreeBytes",
            1073741824L,
            "memoryPressureFullAvg300",
            12.5));
    assertEquals(
        new NodeMemory(
            null, null, null, null, 8L << 30, 1, 16L << 30, 4L << 30, 1L << 30, 12.5),
        ((Inventory) CODEC.decode(old)).node());
    // Either box for memoryPressureFullAvg300's number, as for every other one.
    old.put("node", Map.of("memoryPressureFullAvg300", 7));
    assertEquals(
        7.0,
        ((Inventory) CODEC.decode(old)).node().memoryPressureFullAvg300());

    // qits-3958: a frame without cpuCount and cpuLoad1 decodes both as null, and one with them
    // decodes each like any other node field, either box for the load's number.
    old.put("node", Map.of("memoryPressureFullAvg300", 0.5));
    NodeMemory before = ((Inventory) CODEC.decode(old)).node();
    assertNull(before.cpuCount());
    assertNull(before.cpuLoad1());
    old.put("node", Map.of("cpuCount", 24, "cpuLoad1", 3.5));
    assertEquals(
        new NodeMemory(null, null, null, null, null, null, null, null, null, null, 24, 3.5),
        ((Inventory) CODEC.decode(old)).node());
    old.put("node", Map.of("cpuCount", 24L, "cpuLoad1", 3));
    assertEquals(
        new NodeMemory(null, null, null, null, null, null, null, null, null, null, 24, 3.0),
        ((Inventory) CODEC.decode(old)).node());
    // qits-4386: the pressures likewise; a node without them (above) reads as null.
    assertNull(((Inventory) CODEC.decode(old)).node().cpuPressureSomeAvg10());
    assertNull(((Inventory) CODEC.decode(old)).node().ioPressureFullAvg60());
    old.put("node", Map.of("cpuPressureSomeAvg10", 0.5, "ioPressureFullAvg60", 37));
    assertEquals(
        new NodeMemory(
            null, null, null, null, null, null, null, null, null, null, null, null, 0.5, 37.0),
        ((Inventory) CODEC.decode(old)).node());
  }

  @Test
  void anUnknownTypeIsTheBasesTypedError() {
    RunnerDecodeException e =
        assertThrows(
            RunnerDecodeException.class, () -> CODEC.decode(Map.of("type", "take", "leaseId", L1)));
    assertEquals(RunnerDecodeException.Reason.UNKNOWN_TYPE, e.reason());
  }

  @Test
  void anEstateWithoutWarmImagesNamesNoneAsEveryServerBeforeItSends() {
    Map<String, Object> old = new LinkedHashMap<>();
    old.put("type", "estate");
    old.put("leases", List.of());
    old.put("purges", List.of());
    assertEquals(List.of(), ((Estate) CODEC.decode(old)).warmImages());
    old.put("warmImages", null);
    assertEquals(List.of(), ((Estate) CODEC.decode(old)).warmImages());
    old.put("warmImages", List.of(WARM_TAG));
    assertEquals(List.of(WARM_TAG), ((Estate) CODEC.decode(old)).warmImages());
    assertMalformed(Map.of("type", "estate", "leases", List.of(), "warmImages", "not-a-list"));
  }

  @Test
  void anEstateOrInventoryWithoutItsListIsMalformedNeverEmpty() {
    // Read as empty, an absent `leases` would have the runner end every lease on its node.
    assertMalformed(Map.of("type", "estate", "purges", List.of()));
    assertMalformed(Map.of("type", "estate", "leases", Map.of()));
    assertMalformed(Map.of("type", "inventory", "volumes", List.of()));
    assertMalformed(Map.of("type", "inventory", "leases", List.of()));
    assertMalformed(
        Map.of(
            "type", "inventory", "leases", List.of(Map.of("state", "RUNNING")), "volumes", List.of()));
  }

  @Test
  void leasesOfTheRemovedCiAndAgentSlotTypesAreDroppedFromTheEstate() {
    // qits-4010 / qits-4213: a host before them may still name a CI or AGENT lease; the runner runs none
    Map<String, Object> spec = Map.of("image", WS_IMAGE, "user", "1001");
    Map<String, Object> wire = new LinkedHashMap<>();
    wire.put("type", "estate");
    wire.put(
        "leases",
        List.of(
            Map.of("leaseId", L1, "slotType", "CI", "desired", "RUNNING", "spec", spec, "specHash", "h"),
            Map.of(
                "leaseId", "l-agent", "slotType", "AGENT", "desired", "RUNNING", "spec", spec,
                "specHash", "h", "workVolume", "agent-1"),
            Map.of(
                "leaseId", L2, "slotType", "WORKSPACE", "desired", "RUNNING", "spec", spec,
                "specHash", "h", "workVolume", "ws-1")));
    wire.put("purges", List.of());
    Estate estate = (Estate) CODEC.decode(wire);
    assertEquals(List.of(L2), estate.leases().stream().map(LeaseEntry::leaseId).toList());
  }

  @Test
  void aMissingLeaseTypeDesiredSpecHashOrImageAndAnUnknownStateAreMalformed() {
    Map<String, Object> spec = Map.of("image", WS_IMAGE);
    assertMalformed(estateOf(Map.of("slotType", "WORKSPACE", "desired", "RUNNING", "spec", spec, "specHash", "h")));
    assertMalformed(estateOf(Map.of("leaseId", L1, "desired", "RUNNING", "spec", spec, "specHash", "h")));
    assertMalformed(estateOf(Map.of("leaseId", L1, "slotType", "BATCH", "desired", "RUNNING", "spec", spec, "specHash", "h")));
    assertMalformed(estateOf(Map.of("leaseId", L1, "slotType", "WORKSPACE", "spec", spec, "specHash", "h")));
    assertMalformed(estateOf(Map.of("leaseId", L1, "slotType", "WORKSPACE", "desired", "PAUSED", "spec", spec, "specHash", "h")));
    assertMalformed(estateOf(Map.of("leaseId", L1, "slotType", "WORKSPACE", "desired", "RUNNING", "specHash", "h")));
    assertMalformed(estateOf(Map.of("leaseId", L1, "slotType", "WORKSPACE", "desired", "RUNNING", "spec", spec)));
    assertMalformed(
        estateOf(
            Map.of(
                "leaseId", L1, "slotType", "WORKSPACE", "desired", "RUNNING", "spec",
                Map.of("env", Map.of()), "specHash", "h")));
    assertMalformed(
        Map.of(
            "type",
            "inventory",
            "leases",
            List.of(Map.of("leaseId", L1, "state", "EXPLODED")),
            "volumes",
            List.of()));
  }

  @Test
  void anEndedEntryNeedsNoSpecAndAnUnknownLoginPresenceIsUnknown() {
    Estate estate =
        (Estate) CODEC.decode(estateOf(Map.of("leaseId", L2, "slotType", "DESK", "desired", "ENDED")));
    assertEquals(
        new LeaseEntry(L2, SlotType.DESK, DesiredState.ENDED, null, null, null, null),
        estate.leases().getFirst());
    assertEquals(
        new LoginState(LoginPresence.UNKNOWN, LoginPresence.UNKNOWN, null, null),
        CODEC.decode(Map.of("type", "loginState", "claude", "EXPIRED")));
  }

  private static Map<String, Object> estateOf(Map<String, Object> lease) {
    return Map.of("type", "estate", "leases", List.of(lease), "purges", List.of());
  }

  private static void assertMalformed(Map<String, Object> wire) {
    RunnerDecodeException e =
        assertThrows(RunnerDecodeException.class, () -> CODEC.decode(wire), wire::toString);
    assertEquals(RunnerDecodeException.Reason.MALFORMED, e.reason(), wire::toString);
  }

  /**
   * The JSON a map becomes, in its own iteration order — what Jackson and Vert.x both write for
   * these shapes. Test-only and deliberately minimal: strings, numbers, booleans, null, maps, lists.
   */
  static final class Json {

    static String write(Object value) {
      StringBuilder out = new StringBuilder();
      write(value, out);
      return out.toString();
    }

    private static void write(Object value, StringBuilder out) {
      switch (value) {
        case null -> out.append("null");
        case String s -> {
          out.append('"');
          for (char c : s.toCharArray()) {
            switch (c) {
              case '"' -> out.append("\\\"");
              case '\\' -> out.append("\\\\");
              case '\n' -> out.append("\\n");
              default -> out.append(c);
            }
          }
          out.append('"');
        }
        case Number n -> out.append(n);
        case Boolean b -> out.append(b);
        case Map<?, ?> m -> {
          out.append('{');
          boolean first = true;
          for (Map.Entry<?, ?> e : m.entrySet()) {
            if (!first) {
              out.append(',');
            }
            first = false;
            write(String.valueOf(e.getKey()), out);
            out.append(':');
            write(e.getValue(), out);
          }
          out.append('}');
        }
        case List<?> l -> {
          out.append('[');
          for (int i = 0; i < l.size(); i++) {
            if (i > 0) {
              out.append(',');
            }
            write(l.get(i), out);
          }
          out.append(']');
        }
        default -> throw new IllegalArgumentException("not a wire value: " + value.getClass());
      }
    }
  }

  // --- the Go module prefix (qits-3357) -----------------------------------------------------------

  private static final NodeMirror WITH_PREFIX =
      new NodeMirror(
          true,
          true,
          true,
          "registry.qits.example.eu/qits/qits-mirror-node:2026.1206.1",
          "node-mirror-client",
          "s3cr3t-value",
          "https://idp.qits.example.eu/idp/token",
          "https://githost.qits.example.eu/git",
          "https://events.qits.example.eu",
          "https://projects.qits.example.eu",
          "https://registry.qits.example.eu",
          "https://mirror.qits.example.eu",
          "https://mirror.qits.example.eu",
          "qits.example.eu");

  @Test
  void theGoModulePrefixRoundTripsThroughTheAckAsTheLastKey() {
    SystemRunnerAck ext = new SystemRunnerAck(SlotImages.NONE, null, null, WITH_PREFIX);
    Map<String, Object> ackWire = CODEC.encode(new Ack(1, 4, List.of(), ext.extensions()));
    SystemRunnerAck decoded = SystemRunnerAck.of((Ack) CODEC.decode(ackWire));
    assertEquals(ext, decoded);
    assertEquals("qits.example.eu", decoded.nodeMirrorOrOff().goModulePrefix());
    assertTrue(
        Json.write(ackWire)
            .contains(
                "\"imageMirrorUrl\":\"https://mirror.qits.example.eu\","
                    + "\"goModulePrefix\":\"qits.example.eu\"}"),
        Json.write(ackWire));
    assertTrue(WITH_PREFIX.toString().contains("goModulePrefix=qits.example.eu"));
  }

  @Test
  void aHostBeforeTheGoModulePrefixSendsNoneAndANewRunnerReadsNull() {
    // ALL_ON is built with the thirteen-argument constructor, as a host before qits-3357 builds it.
    Map<String, Object> wire = ALL_ON.toWire();
    assertFalse(wire.containsKey("goModulePrefix"), "null is left out: the spelling before it");
    NodeMirror decoded = NodeMirror.of(wire);
    assertEquals(null, decoded.goModulePrefix());
    assertEquals(ALL_ON, decoded);
  }

  @Test
  void aRunnerReadsOnlyTheKeysItKnowsSoAnOldRunnerIgnoresTheGoModulePrefix() {
    // An old runner's decoder is this decoder without the new key: every other field is read the
    // same with or without it, and a key no decoder knows is ignored, as the new one is by old code.
    Map<String, Object> wire = new LinkedHashMap<>(WITH_PREFIX.toWire());
    wire.remove("goModulePrefix");
    assertEquals(ALL_ON, NodeMirror.of(wire));
    Map<String, Object> unknown = new LinkedHashMap<>(WITH_PREFIX.toWire());
    unknown.put("aKeyFromALaterHost", "x");
    assertEquals(WITH_PREFIX, NodeMirror.of(unknown));
  }

  @Test
  void anOffMirrorCarriesNoGoModulePrefix() {
    Map<String, Object> stray = new LinkedHashMap<>(WITH_PREFIX.toWire());
    stray.put("git", false);
    stray.put("artifacts", false);
    stray.put("images", false);
    assertEquals(NodeMirror.OFF, NodeMirror.of(stray));
    assertEquals(Map.of("git", false), NodeMirror.OFF.toWire());
  }

  @Test
  void imageBuildEntryAndDigestReportRoundTrip() {
    ImageBuild build =
        new ImageBuild(
            "worktrees/fold",
            ".",
            "docker",
            "Dockerfile",
            null,
            "registry.qits.example.eu/qits/app:2026.1210.1",
            true,
            null,
            Map.of("QITS_DOMAIN", "example.eu"));
    LeaseEntry entry =
        new LeaseEntry(
            "lease-img-1",
            SlotType.IMAGE_BUILD,
            DesiredState.RUNNING,
            new LeaseSpec("registry.qits.example.eu/qits/build-images/ci-slot:1", Map.of(), "build", Limits.NONE),
            "h-img",
            "rel-qrels-rr-1",
            null,
            0,
            null,
            null,
            null,
            build);
    Estate estate = new Estate(List.of(entry), List.of(), List.of(), List.of("rel-qrels-rr-1"));
    Estate decodedEstate = (Estate) CODEC.decode(CODEC.encode(estate));
    assertEquals(estate, decodedEstate);

    String digest = "sha256:" + "a".repeat(64);
    LeaseReport report =
        new LeaseReport(
            "lease-img-1",
            LeaseState.EXITED,
            "h-img",
            0,
            null,
            null,
            null,
            null,
            false,
            List.of(),
            false,
            null,
            digest);
    Inventory inv = new Inventory(List.of(report), List.of(), null);
    Inventory decodedInv = (Inventory) CODEC.decode(CODEC.encode(inv));
    assertEquals(inv, decodedInv);
    assertEquals(digest, decodedInv.leases().getFirst().digest());
  }

  @Test
  void execExitedFrameRoundTrips() {
    ExecExited exited =
        new ExecExited(
            L1, new ExecReport("exec-42", ExecState.EXITED, 137, true, "oom killed"));
    Map<String, Object> wire = CODEC.encode(exited);
    assertEquals("exec-exited", wire.get("type"));
    assertEquals(exited, CODEC.decode(wire));
  }

  private static ImageBuild tagged(boolean push, List<String> tags, String cacheFrom) {
    return new ImageBuild(
        null, null, null, null, null, "r.example.eu/qits/x:1", push, null, Map.of(), tags, cacheFrom, false);
  }

  @Test
  void imageBuildTagsAndCacheRoundTripAndOldSenderDecodes() {
    ImageBuild build =
        new ImageBuild(
            "worktrees/fold", ".", "docker", "Dockerfile", null, "r.example.eu/qits/x:1", true,
            null, Map.of(), List.of("r.example.eu/qits/x:latest"), "r.example.eu/qits/x:latest", true);
    LeaseEntry entry =
        new LeaseEntry(
            "l", SlotType.IMAGE_BUILD, DesiredState.RUNNING,
            new LeaseSpec("r.example.eu/b:1", Map.of(), "build", Limits.NONE),
            "h", "k", null, 0, null, null, null, build);
    Estate estate = new Estate(List.of(entry), List.of(), List.of(), List.of("k"));
    Estate decoded = (Estate) CODEC.decode(CODEC.encode(estate));
    assertEquals(estate, decoded);
    assertEquals(List.of("r.example.eu/qits/x:latest"), decoded.leases().get(0).imageBuild().tags());
    assertTrue(decoded.leases().get(0).imageBuild().cacheInline());

    ImageBuild plain = new ImageBuild(null, null, null, null, null, null, false, null, Map.of());
    Estate plainEstate =
        new Estate(
            List.of(
                new LeaseEntry(
                    "l", SlotType.IMAGE_BUILD, DesiredState.RUNNING,
                    new LeaseSpec("r.example.eu/b:1", Map.of(), "build", Limits.NONE),
                    "h", "k", null, 0, null, null, null, plain)),
            List.of(), List.of(), List.of("k"));
    Map<String, Object> wire = CODEC.encode(plainEstate);
    String text = wire.toString();
    assertFalse(text.contains("tags"));
    assertFalse(text.contains("cacheFrom"));
    assertFalse(text.contains("cacheInline"));
    ImageBuild back = ((Estate) CODEC.decode(wire)).leases().get(0).imageBuild();
    assertEquals(List.of(), back.tags());
    assertNull(back.cacheFrom());
    assertFalse(back.cacheInline());
  }

  @Test
  void imageBuildTagAndCacheValidation() {
    assertThrows(IllegalArgumentException.class, () -> tagged(false, List.of("r.example.eu/x:2"), null));
    assertThrows(IllegalArgumentException.class, () -> tagged(true, List.of("bad tag"), null));
    assertThrows(IllegalArgumentException.class, () -> tagged(true, List.of("a:1,b:2"), null));
    assertThrows(IllegalArgumentException.class, () -> tagged(true, List.of(" "), null));
    assertThrows(
        IllegalArgumentException.class,
        () -> tagged(true, java.util.Collections.singletonList(null), null));
    assertThrows(IllegalArgumentException.class, () -> tagged(true, List.of(), "bad ref"));
    assertEquals(List.of(), tagged(true, null, "  ").tags());
    assertNull(tagged(true, null, " ").cacheFrom());
    assertEquals("r.example.eu/x:c", tagged(true, List.of(), " r.example.eu/x:c ").cacheFrom());
  }
}
