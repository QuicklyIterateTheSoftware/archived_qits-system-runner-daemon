package eu.wohlben.qits.systemrunner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.runner.toolkit.RunnerDocker;
import eu.wohlben.qits.runner.toolkit.RunnerIdentity;
import eu.wohlben.qits.systemrunner.protocol.DesiredState;
import eu.wohlben.qits.systemrunner.protocol.DockerStatus;
import eu.wohlben.qits.systemrunner.protocol.Exec;
import eu.wohlben.qits.systemrunner.protocol.ExecOp;
import eu.wohlben.qits.systemrunner.protocol.ExecReport;
import eu.wohlben.qits.systemrunner.protocol.ExecResult;
import eu.wohlben.qits.systemrunner.protocol.ExecState;
import eu.wohlben.qits.systemrunner.protocol.LeaseEntry;
import eu.wohlben.qits.systemrunner.protocol.LeaseSpec;
import eu.wohlben.qits.systemrunner.protocol.Limits;
import eu.wohlben.qits.systemrunner.protocol.SlotType;
import eu.wohlben.qits.systemrunner.protocol.SystemRunnerProtocol;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/**
 * Commands in a lease (qits-3601), with the real scripts: a "docker" that runs {@code docker exec
 * <container> <command…>} as the command itself on this machine, and answers the container's
 * inspect from a file. So START, STATES, PAGE and CANCEL run as they run in a container.
 */
@EnabledOnOs(OS.LINUX)
class LeaseExecsTest {

  private static final RunnerIdentity IDENTITY = SystemRunnerIdentity.IDENTITY;
  private static final String TARGET = "r1";
  private static final String L1 = "8273c743-e0bb-4d93-90d4-391aa10d9151";
  private static final String IMAGE = "registry.example/qits/build-images/ci-slot:1";
  private static final String SECRET = "lease-token-0123456789";

  @TempDir Path dir;

  private String base;
  private Path calls;
  private Path failStates;
  private Path work;
  private Path inspect;
  private Path fail;
  private final Map<String, LeaseEntry> estate = new HashMap<>();
  private final Set<String> held = new java.util.HashSet<>(Set.of("rel-me", "rel-b"));
  private LeaseExecs execs;

  /** A tmpfs directory of this test's own in /dev/shm: where secret files go (qits-3510). */
  private Path shmRoot;

  /** The shell the scripts run in as {@code sh}. */
  String shell() {
    return "/bin/dash";
  }

  @BeforeEach
  void setUp() throws Exception {
    base = dir.resolve("x.").toString();
    work = Files.createDirectories(dir.resolve("work"));
    inspect = dir.resolve("inspect");
    fail = dir.resolve("fail");
    calls = dir.resolve("calls");
    failStates = dir.resolve("fail-states");
    Path docker = dir.resolve("docker");
    Path bin = Files.createDirectories(dir.resolve("bin"));
    Files.createSymbolicLink(bin.resolve("sh"), Path.of(shell()));
    // docker exec [-i] <container> <command…>, run here as this user with an empty environment, as
    // a container starts without the docker CLI's; every argv is logged, so a suite sees that no
    // value is on a command line.
    Files.writeString(
        docker,
        """
        #!/bin/sh
        if [ -f "%1$s" ]; then echo "docker broke" >&2; exit 1; fi
        case "$1" in
          exec)
            shift
            u=default
            while :; do
              case "$1" in
                -i) shift ;;
                -u) u=$2; shift 2 ;;
                *) break ;;
              esac
            done
            shift
            printf '%%s %%s\n' "$u" "$*" >> "%3$s"
            # a node whose processes no signal ends: the scripts' kill is one that does nothing
            if [ -f "%5$s" ]; then
              script=$3; shift 3
              set -- sh -c "kill() { :; }
            $script" "$@"
            fi
            case "$*" in *"for id in"*) [ -f "%4$s" ] && { echo "states broke" >&2; exit 1; } ;; esac
            case "$*" in *"/memory.stat"*) [ -f "%6$s" ] && exec sleep 30 ;; esac
            exec env -i PATH="%7$s:$PATH" "$@" ;;
          inspect) cat "%2$s" 2>/dev/null; exit 0 ;;
        esac
        exit 0
        """
            .formatted(fail, inspect, calls, failStates, dir.resolve("immortal"),
                dir.resolve("hang"), bin));
    Files.setPosixFilePermissions(docker, PosixFilePermissions.fromString("rwx------"));
    running(L1);
    RunnerDocker runner = new RunnerDocker(IDENTITY, docker.toString(), Duration.ofSeconds(20));
    estate.put(L1, release(L1, null));
    execs =
        new LeaseExecs(
            runner,
            new TargetNames(IDENTITY, TARGET),
            new LeaseContainers(IDENTITY, TARGET, runner),
            id -> Optional.ofNullable(estate.get(id)),
            held::contains,
            base);
    shmRoot = Files.createTempDirectory(Path.of("/dev/shm"), "qits-exec-test-");
    execs.shm(shmRoot.resolve("x.").toString());
    execs.cgroup(dir.resolve("no-cgroup").toString());
  }

  @AfterEach
  void removeShmRoot() throws Exception {
    if (shmRoot == null) {
      return;
    }
    try (var walk = Files.walk(shmRoot)) {
      for (Path p : walk.sorted(java.util.Comparator.reverseOrder()).toList()) {
        p.toFile().setWritable(true);
        Files.deleteIfExists(p);
      }
    } catch (java.io.IOException | java.io.UncheckedIOException racedWithADetachedShell) {
      // its own INNER removes what it holds
    }
  }

  /**
   * START is fire-and-forget: the detached shell writes {@code exit} into the exec directory after
   * the answer has gone. The {@code @TempDir} must not be deleted under it, or the cleanup races
   * with that write and fails with a DirectoryNotEmptyException (qits-3671). So each exec
   * directory is waited on until it has an {@code exit} or its process is gone. The pid file is
   * read directly: STATES would go through the docker script, which some tests break on purpose.
   */
  @AfterEach
  void awaitDetachedShells() throws Exception {
    List<Path> execDirs;
    try (var children = Files.list(dir)) {
      execDirs =
          children
              .filter(p -> p.getFileName().toString().startsWith("x."))
              .filter(p -> Files.isRegularFile(p.resolve("pid")))
              .toList();
    }
    for (Path execDir : execDirs) {
      awaitTrue(() -> Files.exists(execDir.resolve("exit")) || !shellAlive(execDir));
    }
  }

  /** The pid file is written right after the background start, so an empty one is momentary. */
  private static boolean shellAlive(Path execDir) {
    try {
      long pid = Long.parseLong(Files.readString(execDir.resolve("pid")).trim());
      return ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
    } catch (NumberFormatException | java.io.IOException e) {
      return true;
    }
  }

  private Path ed(String execId) {
    return Path.of(base + execId);
  }

  private void running(String leaseId) throws Exception {
    Files.writeString(
        inspect, "c1|running|0|" + leaseId + "|RELEASE|h|m|false|null|0|net |1073741824\n");
  }

  private static LeaseEntry release(String leaseId, String role) {
    Map<String, String> env = new LinkedHashMap<>();
    env.put("QITS_TOKEN", SECRET);
    return new LeaseEntry(
        leaseId,
        SlotType.RELEASE,
        DesiredState.RUNNING,
        new LeaseSpec(IMAGE, env, "1001", new Limits("1g", null, null, null, null)),
        "h",
        "rel-r1",
        null,
        0,
        null,
        role);
  }

  private ExecResult ask(ExecOp op, String execId, List<String> argv, Map<String, String> env,
      String workdir, Long offset) {
    return ask(op, execId, argv, env, workdir, offset, null, op == ExecOp.LOG_PAGE ? false : null);
  }

  private ExecResult ask(ExecOp op, String execId, List<String> argv, Map<String, String> env,
      String workdir, Long offset, String workKey, Boolean secretEnv) {
    return execs.answer(
        new Exec(UUID.randomUUID(), op, L1, execId, argv, env, workdir, offset, workKey, secretEnv));
  }

  private ExecResult states(String... ids) {
    return execs.answer(
        new Exec(
            UUID.randomUUID(), ExecOp.STATES, L1, null, null, null, null, null, null, null,
            List.of(ids)));
  }

  private void preparer() {
    estate.put(L1, release(L1, SystemRunnerProtocol.ROLE_PREPARER));
  }

  /** In the preparer, a command for request rel-me. */
  private ExecResult start(String execId, Map<String, String> env, String... argv) {
    String key = SystemRunnerProtocol.ROLE_PREPARER.equals(estate.get(L1).role()) ? "rel-me" : null;
    return ask(ExecOp.START, execId, List.of(argv), env, work.toString(), null, key, null);
  }

  private ExecReport state(String execId) {
    return states(execId).execs().stream()
        .filter(r -> r.execId().equals(execId))
        .findFirst()
        .orElseThrow(() -> new AssertionError("no " + execId));
  }

  private ExecReport awaitEnd(String execId) throws InterruptedException {
    awaitTrue(() -> state(execId).state() != ExecState.RUNNING);
    return state(execId);
  }

  /**
   * qits-3969: a command that ran two seconds and exited answers its log after its exit code was
   * read, in the preparer and in a request's lease alike, as long as its lease runs.
   */
  @Test
  void anEndedCommandAnswersItsLogAfterItsExitCodeInAPreparerAndARequestsLease() throws Exception {
    for (boolean inPreparer : List.of(true, false)) {
      if (inPreparer) {
        preparer();
      } else {
        estate.put(L1, release(L1, null));
      }
      String id = inPreparer ? "two-p" : "two-r";
      ExecResult started =
          start(id, Map.of(), "sh", "-c", "sleep 2; echo two seconds in; echo why >&2; exit 2");
      assertEquals(DockerStatus.OK, started.status(), started::toString);
      assertEquals(new ExecReport(id, ExecState.EXITED, 2, false, null), awaitEnd(id));
      ExecResult page = ask(ExecOp.LOG_PAGE, id, null, null, null, 0L, null, false);
      assertEquals(DockerStatus.OK, page.status(), page::toString);
      assertEquals("two seconds in\nwhy\n", page.text());
      assertEquals(ExecState.EXITED, state(id).state(), "the read changes nothing");
    }
    ExecResult unknown = ask(ExecOp.LOG_PAGE, "never-ran", null, null, null, 0L, null, false);
    assertEquals(DockerStatus.NOT_FOUND, unknown.status());
    assertTrue(unknown.detail().startsWith("no exec "), unknown.detail());
  }

  @Test
  void aCommandRunsInItsWorkdirWithItsOwnEnvironmentAndEndsWithItsExitCode() throws Exception {
    preparer();
    Map<String, String> env = new LinkedHashMap<>();
    env.put("QITS_STEP_TOKEN", "step-token-abcdef");
    env.put("PLAIN", "plain value with spaces");
    env.put("UNICODE", "grün");
    env.put("NEWLINE", "ends in a newline\n");
    ExecResult started =
        start("e1", env, "sh", "-c", "pwd; echo $PLAIN; echo $UNICODE; echo \"$1\";"
            + " printf '%s|' \"$NEWLINE\"; echo; echo $QITS_STEP_TOKEN;"
            + " echo ${QITS_TOKEN-no runner token}; echo oops >&2; exit 3", "argv", "Straße ü");
    assertEquals(DockerStatus.OK, started.status(), started::toString);
    assertEquals(
        List.of(new ExecReport("e1", ExecState.RUNNING, null, null, null)), started.execs());
    assertEquals(1, execs.held(), "the step token is held, to redact it");

    ExecReport done = awaitEnd("e1");
    assertEquals(new ExecReport("e1", ExecState.EXITED, 3, false, null), done);

    ExecResult page = ask(ExecOp.LOG_PAGE, "e1", null, null, null, 0L, null, true);
    assertEquals(DockerStatus.OK, page.status());
    String plain = "\nplain value with spaces\ngrün\nStraße ü\nends in a newline\n|\n";
    assertEquals(work + plain + "***\nno runner token\noops\n", page.text(),
        "UTF-8 whole, the step's secret redacted, stderr joined; no runner variable leaks in");
    assertFalse(page.more());
    assertEquals(
        (long) (work + plain + "step-token-abcdef\nno runner token\noops\n")
            .getBytes(StandardCharsets.UTF_8).length,
        page.offset(),
        "the cursor counts the log's bytes, not the redacted text's");
    ExecResult after = ask(ExecOp.LOG_PAGE, "e1", null, null, null, page.offset(), null, true);
    assertEquals("", after.text());
    assertEquals(page.offset(), after.offset());
    assertFalse(Files.readString(ed("e1").resolve("log")).contains("***"), "the file is the log");
    for (Path f : List.of(ed("e1").resolve("oom0"), ed("e1").resolve("exit"), ed("e1").resolve("pid"))) {
      assertFalse(Files.readString(f).contains("step-token"), f.toString());
    }
    String argv = Files.readString(calls);
    assertFalse(argv.contains("step-token-abcdef"), "no value on a docker command line");
    assertFalse(argv.contains("plain value"), "no value on a docker command line");
    assertFalse(argv.contains("Straße"), "nor the command, which the runner's locale would mangle");
    assertFalse(argv.contains(work.toString()), "nor the workdir");
    assertEquals("rwx--x--x", perms(ed("e1")), "others enter it and read its states");
    assertEquals("rw-------", perms(ed("e1").resolve("log")), "only its user reads its log");
    assertEquals("rw-r--r--", perms(ed("e1").resolve("exit")));
  }

  private static String perms(Path path) throws Exception {
    return PosixFilePermissions.toString(Files.getPosixFilePermissions(path));
  }

  @Test
  void aRequestsContainerTakesASecretTooAndRunsAsItsOwnUser() throws Exception {
    ExecResult started = start("s1", Map.of("QITS_STEP_TOKEN", "step-token-abcdef"), "true");
    assertEquals(DockerStatus.OK, started.status(), started::toString);
    assertFalse(Files.readString(calls).contains("-u"), "as the container's own user");
    assertFalse(Files.readString(calls).contains("step-token-abcdef"), "no value on a command line");
  }

  @Test
  void aPreparerCommandRunsInItsRequestsDirectoryOrInTmp() throws Exception {
    preparer();
    ExecResult none = ask(ExecOp.START, "p4", List.of("pwd"), Map.of(), null, null, null, null);
    assertEquals(DockerStatus.OK, none.status());
    awaitEnd("p4");
    assertEquals("/tmp\n", ask(ExecOp.LOG_PAGE, "p4", null, null, null, 0L).text());
    ExecResult own = ask(ExecOp.START, "p5", List.of("pwd"), Map.of(), null, null, "rel-b", null);
    assertEquals(DockerStatus.OK, own.status());
    awaitEnd("p5");
    assertTrue(
        ask(ExecOp.LOG_PAGE, "p5", null, null, null, 0L).text().contains("cannot enter /work/rel-b"),
        "a request's command runs in its directory");
    ExecResult two = ask(ExecOp.START, "p6", List.of("sleep", "30"), Map.of(), null, null, "rel-b", null);
    ExecResult three = ask(ExecOp.START, "p7", List.of("true"), Map.of(), null, null, "rel-b", null);
    assertEquals(DockerStatus.OK, two.status());
    assertEquals(DockerStatus.OK, three.status(), "qits-system, not the runner, limits them");
    assertEquals(DockerStatus.OK, ask(ExecOp.CANCEL, "p6", null, null, null, null).status());
  }

  @Test
  void aPreparerCommandNamesOnlyAWellFormedWorkKeyHeldOnThisTarget() throws Exception {
    preparer();
    for (String key : List.of("rel-../x", "rel-a/b", "ws-1", "rel-", "rel-.git")) {
      ExecResult r = ask(ExecOp.START, "k1", List.of("true"), Map.of(), null, null, key, null);
      assertEquals(DockerStatus.REFUSED, r.status(), key);
      assertTrue(r.detail().contains("not a release work key"), r.detail());
    }
    ExecResult missing =
        ask(ExecOp.START, "k1", List.of("true"), Map.of(), null, null, "rel-other", null);
    assertEquals(DockerStatus.REFUSED, missing.status());
    assertTrue(missing.detail().contains("not held on this target"), missing.detail());
    assertFalse(Files.exists(ed("k1")));
    estate.put(L1, release(L1, null));
    ExecResult ignored =
        ask(ExecOp.START, "k2", List.of("true"), Map.of(), work.toString(), null, "rel-other", null);
    assertEquals(DockerStatus.OK, ignored.status(), "a request's lease ignores the key");
    awaitEnd("k2");
  }

  @Test
  void aStatesReadThatFailsIsAFailedAnswer() throws Exception {
    start("f0", Map.of(), "true");
    Files.writeString(failStates, "");
    ExecResult states = states("f0");
    assertEquals(DockerStatus.FAILED, states.status());
    assertTrue(states.detail().contains("states were not read"), states.detail());
  }

  @Test
  void aLogStartedWithASecretTheRunnerNoLongerHoldsIsWithheld() throws Exception {
    preparer();
    start("w1", Map.of("QITS_STEP_TOKEN", "step-token-abcdef"), "sh", "-c", "echo $QITS_STEP_TOKEN");
    awaitEnd("w1");
    LeaseExecs restarted =
        new LeaseExecs(
            new RunnerDocker(IDENTITY, dir.resolve("docker").toString(), Duration.ofSeconds(20)),
            new TargetNames(IDENTITY, TARGET),
            new LeaseContainers(
                IDENTITY,
                TARGET,
                new RunnerDocker(IDENTITY, dir.resolve("docker").toString(), Duration.ofSeconds(20))),
            id -> Optional.ofNullable(estate.get(id)),
            held::contains,
            base);
    for (Boolean secretEnv : java.util.Arrays.asList(true, null)) {
      ExecResult withheld =
          restarted.answer(
              new Exec(UUID.randomUUID(), ExecOp.LOG_PAGE, L1, "w1", null, null, null, 0L, null,
                  secretEnv));
      assertEquals(DockerStatus.REFUSED, withheld.status(), String.valueOf(secretEnv));
      assertTrue(withheld.detail().contains("withheld"), withheld.detail());
    }
    ExecResult plain =
        restarted.answer(
            new Exec(UUID.randomUUID(), ExecOp.LOG_PAGE, L1, "w1", null, null, null, 0L, null,
                false));
    assertEquals(DockerStatus.OK, plain.status(), "a command without a secret is served");
    assertEquals(DockerStatus.OK, ask(ExecOp.LOG_PAGE, "w1", null, null, null, 0L, null, true)
        .status(), "the runner that started it still holds it");
  }

  @Test
  void aSecretIsRedactedAcrossPageBoundariesAndFromAnyOffset() {
    byte[] secret = "page-boundary-secret".getBytes(StandardCharsets.UTF_8);
    byte[] log = new byte[LeaseExecs.PAGE_BYTES + 100];
    java.util.Arrays.fill(log, (byte) 'a');
    int at = LeaseExecs.PAGE_BYTES - 5;
    System.arraycopy(secret, 0, log, at, secret.length);

    LeaseExecs.Page first = LeaseExecs.cut(log, 0, 0, log.length, List.of(secret));
    assertTrue(first.text().endsWith("***"), "not cut inside the secret");
    assertFalse(first.text().contains("page-"));
    assertEquals(at + secret.length, first.next(), "the page takes the whole secret");
    assertTrue(first.more());

    int offset = at + 7;
    int from = offset - (secret.length - 1);
    LeaseExecs.Page inside =
        LeaseExecs.cut(
            java.util.Arrays.copyOfRange(log, from, log.length),
            offset - from,
            from,
            log.length,
            List.of(secret));
    assertTrue(inside.text().startsWith("***"), "a page that starts inside a secret hides its tail");
    assertFalse(inside.text().contains("secret"), inside.text().substring(0, 30));

    byte[] lines = "one\ntwo page-boundary-secret\nthree\n".getBytes(StandardCharsets.UTF_8);
    LeaseExecs.Page whole = LeaseExecs.cut(lines, 0, 0, lines.length, List.of(secret, new byte[0]));
    assertEquals("one\ntwo ***\nthree\n", whole.text());
    assertFalse(whole.more());
    LeaseExecs.Page past = LeaseExecs.cut(lines, lines.length, 0, lines.length, List.of(secret));
    assertEquals("", past.text());
    assertEquals(lines.length, past.next());
  }

  @Test
  void aSecretWithNonAsciiBytesIsRedactedOnAPageAndAcrossItsEdge() throws Exception {
    String value = "tökén-ßecret-ü";
    ExecResult started = start("u1", Map.of("QITS_STEP_TOKEN", value), "sh", "-c",
        "echo \"před $QITS_STEP_TOKEN po\"");
    assertEquals(DockerStatus.OK, started.status(), started::toString);
    assertEquals(new ExecReport("u1", ExecState.EXITED, 0, false, null), awaitEnd("u1"));
    ExecResult page = ask(ExecOp.LOG_PAGE, "u1", null, null, null, 0L, null, true);
    assertEquals("před *** po\n", page.text());

    byte[] secret = value.getBytes(StandardCharsets.UTF_8);
    byte[] log = new byte[LeaseExecs.PAGE_BYTES + 100];
    java.util.Arrays.fill(log, (byte) 'a');
    int at = LeaseExecs.PAGE_BYTES - 3;
    System.arraycopy(secret, 0, log, at, secret.length);
    LeaseExecs.Page first = LeaseExecs.cut(log, 0, 0, log.length, List.of(secret));
    assertTrue(first.text().endsWith("a***"), "the page takes the whole secret, not half a ö");
    assertEquals(at + secret.length, first.next());
    int from = at + 2;
    LeaseExecs.Page inside =
        LeaseExecs.cut(
            java.util.Arrays.copyOfRange(log, at, log.length),
            from - at,
            at,
            log.length,
            List.of(secret));
    assertTrue(inside.text().startsWith("***a"), inside.text().substring(0, 10));
    assertFalse(inside.text().contains("\uFFFD"), "no broken character where the secret was");
  }

  @Test
  void aLongLineIsCutBetweenCharactersNeverInsideOne() {
    byte[] log = new byte[LeaseExecs.PAGE_BYTES + 10];
    java.util.Arrays.fill(log, (byte) 'a');
    byte[] umlaut = "ü".getBytes(StandardCharsets.UTF_8);
    System.arraycopy(umlaut, 0, log, LeaseExecs.PAGE_BYTES - 1, 2);
    LeaseExecs.Page page = LeaseExecs.cut(log, 0, 0, log.length, List.of());
    assertEquals(LeaseExecs.PAGE_BYTES - 1, page.next(), "the ü comes whole with the next page");
    assertTrue(page.more());
    byte[] tail = java.util.Arrays.copyOfRange(log, (int) page.next(), log.length);
    assertTrue(
        LeaseExecs.cut(tail, 0, page.next(), log.length, List.of()).text().startsWith("ü"));
    byte[] continuation = new byte[LeaseExecs.PAGE_BYTES + 4];
    java.util.Arrays.fill(continuation, (byte) 0x80);
    assertEquals(
        LeaseExecs.PAGE_BYTES,
        LeaseExecs.cut(continuation, 0, 0, continuation.length, List.of()).next(),
        "a page of no whole character still moves on");
  }

  @Test
  void theWorkdirCommandAndEnvironmentGoOnStdinAsAsciiBase64Lines() {
    Map<String, String> env = new LinkedHashMap<>();
    env.put("A", "x y");
    env.put("B", "");
    env.put("C", "ü");
    assertEquals(
        "@w L3c=\n@a ZWNobw==\n@a w7w=\nA=eCB5\nB=\nC=w7w=\n",
        LeaseExecs.stdinOf(env, "/w", List.of("echo", "ü")));
  }

  // --- secrets as files (qits-3510) ------------------------------------------------------------

  private ExecResult startWithFiles(String execId, Map<String, String> env, String... argv) {
    return execs.answer(
        new Exec(
            UUID.randomUUID(), ExecOp.START, L1, execId, List.of(argv), env, work.toString(),
            null, null, null, null, true));
  }

  private Path shmOf(String execId) {
    return shmRoot.resolve("x." + execId);
  }

  /** Every process of this user whose environment or command line holds {@code value}. */
  private static List<String> processesHolding(String value) {
    byte[] needle = value.getBytes(StandardCharsets.UTF_8);
    List<String> holding = new java.util.ArrayList<>();
    java.io.File[] procs = new java.io.File("/proc").listFiles((d, n) -> n.matches("[0-9]+"));
    for (java.io.File proc : procs == null ? new java.io.File[0] : procs) {
      for (String part : List.of("environ", "cmdline")) {
        try {
          byte[] bytes = Files.readAllBytes(proc.toPath().resolve(part));
          for (int i = 0; i + needle.length <= bytes.length; i++) {
            if (java.util.Arrays.equals(bytes, i, i + needle.length, needle, 0, needle.length)) {
              holding.add(proc.getName() + "/" + part);
              break;
            }
          }
        } catch (java.io.IOException | SecurityException notOurs) {
          // another user's, or gone
        }
      }
    }
    return holding;
  }

  @Test
  void withSecretFilesASecretIsAFileNamedByKeyFileAndInNoEnvironmentOrCommandLine()
      throws Exception {
    Map<String, String> env = new LinkedHashMap<>();
    env.put("QITS_STEP_TOKEN", "step-token-filed-0123456789");
    env.put("PLAIN", "plain value");
    Path ready = dir.resolve("ready");
    Path go = dir.resolve("go");
    ExecResult started =
        startWithFiles(
            "sf1", env, "sh", "-c",
            "echo \"file=$QITS_STEP_TOKEN_FILE\"; echo \"var=${QITS_STEP_TOKEN-unset}\";"
                + " echo \"plain=$PLAIN\"; echo \"read=$(cat \"$QITS_STEP_TOKEN_FILE\")\";"
                + " : > " + ready + "; i=0; while [ ! -f " + go + " ] && [ $i -lt 400 ]; do"
                + " sleep 0.05; i=$((i+1)); done");
    assertEquals(DockerStatus.OK, started.status(), started::toString);
    assertEquals(1, execs.held(), "still held, to redact a value the command prints");
    awaitTrue(() -> Files.exists(ready));

    Path secrets = shmOf("sf1");
    Path file = secrets.resolve("QITS_STEP_TOKEN");
    assertEquals("rwx------", perms(secrets), "only the command's user enters it");
    assertEquals("r--------", perms(file), "only its user reads it, nobody writes it");
    assertEquals("step-token-filed-0123456789", Files.readString(file));
    assertEquals(
        List.of(),
        processesHolding("step-token-filed-0123456789"),
        "no process's environment or command line holds the value while the command runs");
    assertFalse(Files.readString(calls).contains("step-token-filed"), "nor a docker argv");
    assertFalse(
        Files.readString(calls).contains("c3RlcC10b2tlbi1maWxlZ"), "nor its base64 on one");

    Files.writeString(go, "");
    assertEquals(new ExecReport("sf1", ExecState.EXITED, 0, false, null), awaitEnd("sf1"));
    awaitTrue(() -> !Files.exists(secrets));
    String log = ask(ExecOp.LOG_PAGE, "sf1", null, null, null, 0L, null, true).text();
    assertEquals(
        "file=" + file + "\nvar=unset\nplain=plain value\nread=***\n",
        log,
        "the variable is gone, the file names it, a value read back is still redacted");
  }

  @Test
  void withSecretFilesAValueTheContainerCarriesIsUnsetToo() throws Exception {
    Path docker = dir.resolve("docker");
    // the "container" carries its own QITS_STEP_TOKEN, as a spec env would give it
    Files.writeString(
        docker,
        Files.readString(docker)
            .replace("exec env -i PATH=\"$PATH\" \"$@\"",
                "exec env -i PATH=\"$PATH\" QITS_STEP_TOKEN=container-value-0123 \"$@\""));
    startWithFiles(
        "sf2", Map.of("QITS_STEP_TOKEN", "step-token-abcdef"), "sh", "-c",
        "echo \"${QITS_STEP_TOKEN-unset}\"");
    awaitEnd("sf2");
    assertEquals("unset\n", ask(ExecOp.LOG_PAGE, "sf2", null, null, null, 0L, null, true).text());
  }

  @Test
  void withoutSecretFilesASecretIsInTheEnvironmentAsBeforeAndNoDirectoryIsMade() throws Exception {
    start("sf3", Map.of("QITS_STEP_TOKEN", "step-token-abcdef"), "sh", "-c",
        "echo \"${QITS_STEP_TOKEN_FILE-none}\"");
    awaitEnd("sf3");
    assertEquals("none\n", ask(ExecOp.LOG_PAGE, "sf3", null, null, null, 0L, null, true).text());
    assertFalse(Files.exists(shmOf("sf3")));
  }

  @Test
  void aCancelledCommandsSecretFilesAreRemoved() throws Exception {
    startWithFiles("sf4", Map.of("QITS_STEP_TOKEN", "step-token-abcdef"), "sleep", "60");
    awaitTrue(() -> Files.exists(shmOf("sf4").resolve("QITS_STEP_TOKEN")));
    ExecResult cancelled = ask(ExecOp.CANCEL, "sf4", null, null, null, null);
    assertEquals(DockerStatus.OK, cancelled.status(), cancelled::toString);
    assertFalse(Files.exists(shmOf("sf4")), "gone with the cancel, whatever INNER got to do");
  }

  @Test
  void secretFilesOutsideATmpfsAreRefusedWith73BeforeAnythingIsWritten() throws Exception {
    Path disk = Files.createDirectories(dir.resolve("not-shm"));
    execs.shm(disk.resolve("x.").toString());
    ExecResult refused =
        startWithFiles("sf5", Map.of("QITS_STEP_TOKEN", "step-token-abcdef"), "true");
    assertEquals(DockerStatus.REFUSED, refused.status(), refused::toString);
    assertTrue(refused.detail().contains("not a tmpfs"), refused.detail());
    assertTrue(refused.detail().contains("was not started"), refused.detail());
    assertFalse(Files.exists(disk.resolve("x.sf5")), "no secret file on a disk");
    assertFalse(Files.exists(ed("sf5")), "and no command");
    assertEquals(0, execs.held());

    ExecResult noSecret = startWithFiles("sf6", Map.of("PLAIN", "x"), "true");
    assertEquals(
        DockerStatus.OK, noSecret.status(), "a command without a secret writes no file anywhere");
    awaitEnd("sf6");
  }

  @Test
  void aSecretAndItsFileVariableBothNamedAreRefused() {
    Map<String, String> env = new LinkedHashMap<>();
    env.put("QITS_STEP_TOKEN", "step-token-abcdef");
    env.put("QITS_STEP_TOKEN_FILE", "/elsewhere");
    ExecResult refused = startWithFiles("sf7", env, "true");
    assertEquals(DockerStatus.REFUSED, refused.status());
    assertTrue(refused.detail().contains("QITS_STEP_TOKEN_FILE"), refused.detail());
  }

  @Test
  void withSecretFilesASecretGoesOnStdinAsAnAtSLine() {
    Map<String, String> env = new LinkedHashMap<>();
    env.put("A", "x y");
    env.put("QITS_TOKEN", "t");
    assertEquals(
        "@w L3c=\n@a ZWNobw==\nA=eCB5\n@s QITS_TOKEN=dA==\n",
        LeaseExecs.stdinOf(env, List.of(), "/w", List.of("echo"), true));
    assertEquals(
        "@w L3c=\n@a ZWNobw==\nA=eCB5\nQITS_TOKEN=dA==\n",
        LeaseExecs.stdinOf(env, List.of(), "/w", List.of("echo"), false));
  }

  @Test
  void theLeasesOwnSecretIsRedactedTooAndALongLogComesInWholeLinePages() throws Exception {
    start("e2", Map.of(), "sh", "-c", "echo " + SECRET + "; i=0; while [ $i -lt 40000 ]; do"
        + " echo line-$i; i=$((i+1)); done");
    awaitEnd("e2");
    long size = Files.size(ed("e2").resolve("log"));
    assertTrue(size > LeaseExecs.PAGE_BYTES, "more than one page: " + size);

    ExecResult first = ask(ExecOp.LOG_PAGE, "e2", null, null, null, null);
    assertTrue(first.more());
    assertTrue(first.text().startsWith("***\nline-0\n"), first.text().substring(0, 30));
    assertTrue(first.text().endsWith("\n"), "whole lines");
    ExecResult second = ask(ExecOp.LOG_PAGE, "e2", null, null, null, first.offset());
    assertFalse(second.more());
    assertEquals(size, second.offset());
    assertTrue(second.text().endsWith("line-39999\n"));
    String whole = first.text() + second.text();
    assertEquals(40001, whole.split("\n").length, "nothing lost or doubled between pages");
  }

  @Test
  void aCancelEndsTheCommandAndEveryProcessItStarted() throws Exception {
    start("e3", Map.of(), "sh", "-c", "sleep 60 & sleep 60; echo never");
    awaitTrue(() -> Files.exists(ed("e3").resolve("pid")));
    assertEquals(ExecState.RUNNING, state("e3").state());

    ExecResult cancelled = ask(ExecOp.CANCEL, "e3", null, null, null, null);
    assertEquals(DockerStatus.OK, cancelled.status(), cancelled::toString);
    assertEquals(
        List.of(new ExecReport("e3", ExecState.CANCELLED, null, null, "cancelled")),
        cancelled.execs());
    String pid = Files.readString(ed("e3").resolve("pid")).strip();
    awaitTrue(() -> !Files.exists(Path.of("/proc/" + pid)));
    assertFalse(Files.readString(ed("e3").resolve("log")).contains("never"));

    ExecResult again = ask(ExecOp.CANCEL, "e3", null, null, null, null);
    assertEquals(ExecState.CANCELLED, again.execs().getFirst().state(), "idempotent");
  }

  // ---- what a smaller memory limit waits for (qits-4348) ----------------------------------------

  private static final long IDLE = 128L << 20;

  private Optional<String> waits() {
    return execs.look(L1, "c1", IDLE, false, false).waits().map(LeaseLauncher.ShrinkWait::why);
  }

  /** A shrink to {@link #IDLE} of a container that kept a larger limit; {@code set} counts it. */
  private Optional<LeaseLauncher.ShrinkWait> heldShrink(AtomicInteger set) {
    return heldShrink(execs, set);
  }

  private static Optional<LeaseLauncher.ShrinkWait> heldShrink(LeaseExecs execs, AtomicInteger set) {
    return execs.set(L1, execs.look(L1, "c1", IDLE, true, false), set::incrementAndGet);
  }

  /** Another try of a held shrink: a look that may clear the way. */
  private Optional<String> clearing() {
    return execs.look(L1, "c1", IDLE, true, true).waits().map(LeaseLauncher.ShrinkWait::why);
  }

  /** Processes a test started that no command's end ends: killed by their pid alone. */
  private final List<Long> mine = new java.util.ArrayList<>();

  @AfterEach
  void endMine() {
    for (long pid : mine) {
      ProcessHandle.of(pid).ifPresent(ProcessHandle::destroyForcibly);
    }
  }

  /** The pid a process of a test wrote to {@code file}, ended after the test. */
  private long mine(Path file) throws Exception {
    long pid = pidIn(file);
    mine.add(pid);
    return pid;
  }

  /** A shell script that writes its pid to {@code file} and stays. */
  private static String stays(Path file) {
    return "echo $$ > " + file + "; exec sleep 300";
  }

  /**
   * A command that ends at once and leaves a process with no parent and a session of its own
   * behind; {@code how} goes before its shell.
   */
  private long leaveBehind(String execId, String how) throws Exception {
    Path file = dir.resolve(execId + "-left");
    start(execId, Map.of(), "sh", "-c", "(" + how + " setsid sh -c \"$1\" &)", "x", stays(file));
    long pid = mine(file);
    assertEquals(ExecState.EXITED, awaitEnd(execId).state());
    return pid;
  }

  /** A container whose memory in use, {@code mib}, cannot be reclaimed. */
  private Path using(long mib) throws Exception {
    Path cgroup = Files.createDirectories(dir.resolve("cgroup"));
    execs.cgroup(cgroup.toString());
    Files.writeString(cgroup.resolve("memory.current"), (mib << 20) + "\n");
    Files.writeString(cgroup.resolve("memory.stat"), "inactive_file 0\nactive_file 0\n");
    return cgroup;
  }

  private long looks() throws Exception {
    return Files.readString(calls).lines().filter(l -> l.contains("echo \"need $need\"")).count();
  }

  @Test
  void aLookThatHangsIsGivenUpAndItsLeaseIsLeftAloneForAWhileButItsCommandsStart()
      throws Exception {
    Path hang = Files.createFile(dir.resolve("hang"));
    long before = System.nanoTime();
    var look = java.util.concurrent.CompletableFuture.supplyAsync(this::waits);
    awaitTrue(() -> {
      try {
        return Files.exists(calls) && looks() == 1;
      } catch (Exception e) {
        return false;
      }
    });
    assertEquals(DockerStatus.OK, start("meanwhile", Map.of(), "true").status());
    assertFalse(look.isDone(), "a START does not wait for a look");

    assertTrue(look.get().orElse("").contains("could not be read"));
    long took = Duration.ofNanos(System.nanoTime() - before).toSeconds();
    assertTrue(took <= 10, () -> "docker's own deadline is 20 s, the look took " + took);

    Files.delete(hang);
    assertEquals(Optional.of("the last look into it timed out"), waits());
    assertEquals(1, looks(), "docker is not asked again yet");
  }

  @Test
  void aLookAllowsNoLongerALimitOnceACommandStarted() throws Exception {
    AtomicInteger set = new AtomicInteger();
    LeaseExecs.Look look = execs.look(L1, "c1", IDLE, true, false);
    assertEquals(Optional.empty(), look.waits());
    start("since", Map.of(), "true");
    assertEquals(
        Optional.of(new LeaseLauncher.ShrinkWait("a command started in it", true)),
        execs.set(L1, look, set::incrementAndGet));
    LeaseExecs.Look old =
        new LeaseExecs.Look(
            Optional.empty(), true, look.starts() + 1,
            System.nanoTime() - LeaseExecs.LOOK_VALID.toNanos() - 1);
    assertTrue(execs.set(L1, old, set::incrementAndGet).isPresent());
    assertEquals(0, set.get());
  }

  @Test
  void whatAnEndedCommandLeftBehindIsEndedOnlyWhenItHoldsAShrink() throws Exception {
    long left = leaveBehind("ended", "");
    long unmarked = leaveBehind("unmarked", "env -u QITS_EXEC_DIR");
    long unknown = leaveBehind("unknown", "env QITS_EXEC_DIR=" + base + "nobody");
    long lookalike =
        leaveBehind("lookalike", "env -u QITS_EXEC_DIR OTHER=\"a\nQITS_EXEC_DIR=" + ed("ended") + "\"");
    using(20);
    assertEquals(Optional.empty(), clearing());
    assertTrue(alive(left), "a later step may use it, and it holds nothing back");

    Path cgroup = using(500);
    assertTrue(waits().isPresent());
    assertTrue(alive(left), "an estate's look ends nothing");
    long looks = looks();
    try (LogCapture log = LogCapture.start(LeaseExecs.class)) {
      assertTrue(clearing().orElse("").contains("cannot be reclaimed"));
      assertTrue(
          log.lines().stream()
              .anyMatch(l -> l.contains("ended 1 process(es) that exec ended left behind in lease " + L1)),
          () -> "" + log.lines());
    }
    assertEquals(looks + 2, looks(), "looked at again after it");
    assertFalse(alive(left));
    assertTrue(alive(unmarked), "one an older runner's command left has no marker");
    assertTrue(alive(unknown), "the marker of no command here");
    assertTrue(alive(lookalike), "a value that reads like the marker is none");
    Files.writeString(cgroup.resolve("memory.current"), (4L << 20) + "\n");
    assertEquals(Optional.empty(), clearing());
  }

  @Test
  void nothingIsEndedWhileACommandRunsOrInALeaseThatIsNoReleaseLease() throws Exception {
    long left = leaveBehind("ended", "");
    using(500);
    Path go = dir.resolve("go");
    start("runs", Map.of(), "sh", "-c", "while [ ! -f \"$1\" ]; do sleep 0.05; done", "x", go.toString());
    long running = pidIn(ed("runs").resolve("pid"));
    assertTrue(clearing().isPresent());
    assertTrue(alive(left), "the command that runs may use it");
    assertTrue(alive(running));
    Files.createFile(go);
    awaitEnd("runs");

    LeaseEntry release = estate.get(L1);
    estate.put(
        L1,
        new LeaseEntry(
            L1, SlotType.DESK, DesiredState.RUNNING, release.spec(), "h", "desk-1", null));
    assertTrue(clearing().isPresent());
    assertTrue(alive(left));

    estate.put(L1, release);
    assertTrue(clearing().isPresent());
    assertFalse(alive(left));
  }

  /** The script by itself: it looks for a running command again before its signals. */
  @Test
  void theScriptThatEndsLeftoversRefusesWhileACommandRuns() throws Exception {
    long left = leaveBehind("ended", "");
    start("runs", Map.of(), "sleep", "300");
    mine(ed("runs").resolve("pid"));
    Process script =
        new ProcessBuilder(shell(), "-c", LeaseExecs.LEFTOVERS, "qits-exec", base, "2", "1").start();
    assertEquals("busy\ndone\n", new String(script.getInputStream().readAllBytes()));
    assertTrue(alive(left));
    ask(ExecOp.CANCEL, "runs", null, null, null, null);
  }

  @Test
  void whatIgnoresTheTermIsKilled() throws Exception {
    Path file = dir.resolve("deaf-left");
    start(
        "deafleft", Map.of(), "sh", "-c", "(setsid sh -c \"$1\" &)", "x",
        "trap '' TERM; echo $$ > " + file + "; while :; do sleep 0.1; done");
    long pid = mine(file);
    awaitEnd("deafleft");
    using(500);
    clearing();
    assertFalse(alive(pid));
  }

  @Test
  void aCancelEndsAProcessThatDetachedBefore() throws Exception {
    Path file = dir.resolve("detached");
    start("parent", Map.of(), "sh", "-c", "(setsid sh -c \"$1\" &); sleep 300", "x", stays(file));
    long pid = mine(file);
    long lead = pidIn(ed("parent").resolve("pid"));
    awaitTrue(
        () -> ProcessHandle.of(pid).flatMap(ProcessHandle::parent)
            .map(p -> p.pid() != lead && p.info().command().map(c -> !c.endsWith("sh")).orElse(true))
            .orElse(true));
    long bystander = leaveBehind("other", "");

    ask(ExecOp.CANCEL, "parent", null, null, null, null);
    assertFalse(alive(pid));
    assertTrue(alive(bystander), "another command's process is not this cancel's");
    assertTrue(Files.exists(ed("parent").resolve("gone")));
  }

  @Test
  void pagesNotYetWrittenAreWrittenWhenTheyAloneHoldAShrink() throws Exception {
    Path cgroup = using(900);
    Path synced = dir.resolve("synced");
    execs.work(work.toString());
    // a sync that takes a moment and leaves the page cache clean
    Path sync = dir.resolve("bin").resolve("sync");
    Path clean = dir.resolve("clean");
    memoryStat(cgroup, 860, 0);
    Files.move(cgroup.resolve("memory.stat"), clean);
    memoryStat(cgroup, 860, 400);
    Files.writeString(
        sync, "#!/bin/sh\necho \"$*\" >> " + synced + "\nsleep 1\ncat " + clean + " > "
            + cgroup.resolve("memory.stat") + "\n");
    Files.setPosixFilePermissions(sync, PosixFilePermissions.fromString("rwx------"));
    long left = leaveBehind("ended", "");

    assertTrue(waits().isPresent(), "an estate's look does not wait for a sync");
    assertFalse(Files.exists(synced));
    assertEquals(Optional.empty(), clearing());
    assertEquals("-f " + work + "\n", Files.readString(synced));
    assertTrue(alive(left), "nothing is ended for what a sync solves");
  }

  @Test
  void aSmallerLimitLeavesAMarginAndAnIdleContainerStillFits() throws Exception {
    // a fresh release container peaks at about 4 MiB
    using(4);
    assertEquals(Optional.empty(), waits());
    using(96);
    assertEquals(Optional.empty(), waits());
    using(97);
    assertTrue(waits().isPresent(), "31 MiB free is too little");
  }

  @Test
  void aHeldShrinkWaitsForTheCommandThatStartedUnderTheLargerLimit() throws Exception {
    Path cgroup = Files.createDirectories(dir.resolve("cgroup"));
    execs.cgroup(cgroup.toString());
    Path go = dir.resolve("go");
    AtomicInteger set = new AtomicInteger();
    Files.writeString(cgroup.resolve("memory.max"), (2048L << 20) + "\n");
    start("big", Map.of(), "sh", "-c", "while [ ! -f \"$1\" ]; do sleep 0.05; done", "x", go.toString());
    // the note is the limit it started under, whatever the container has later
    Files.writeString(cgroup.resolve("memory.max"), IDLE + "\n");

    LeaseLauncher.ShrinkWait waits = heldShrink(set).orElseThrow();
    assertEquals("exec big started under a larger limit", waits.why());
    assertTrue(waits.byWork());
    assertEquals(0, set.get());
    assertEquals(Optional.empty(), waits(), "an ordinary shrink does not wait for it");

    Files.createFile(go);
    awaitEnd("big");
    assertEquals(Optional.empty(), heldShrink(set));
    assertEquals(1, set.get(), "applied once it ended");
  }

  @Test
  void aHeldShrinkDoesNotWaitForACommandThatStartedUnderNoMoreThanIt() throws Exception {
    Path cgroup = Files.createDirectories(dir.resolve("cgroup"));
    execs.cgroup(cgroup.toString());
    AtomicInteger set = new AtomicInteger();
    Files.writeString(cgroup.resolve("memory.max"), IDLE + "\n");
    start("small", Map.of(), "sleep", "300");
    assertEquals(Optional.empty(), heldShrink(set));
    assertEquals(1, set.get());

    // a command whose limit nobody noted, as one an older runner started, may have had more
    Files.delete(ed("small").resolve("limit"));
    assertTrue(heldShrink(set).orElseThrow().byWork());
    assertEquals(1, set.get());
    ask(ExecOp.CANCEL, "small", null, null, null, null);
    assertEquals(Optional.empty(), heldShrink(set));
  }

  @Test
  void aHeldShrinkIsNotSetWhileACommandStarts() throws Exception {
    var starting = new java.util.concurrent.CountDownLatch(1);
    var started = new java.util.concurrent.CountDownLatch(1);
    RunnerDocker runner =
        new RunnerDocker(IDENTITY, dir.resolve("docker").toString(), Duration.ofSeconds(20));
    LeaseExecs slow =
        new LeaseExecs(
            runner,
            new TargetNames(IDENTITY, TARGET),
            new LeaseContainers(IDENTITY, TARGET, runner),
            id -> Optional.ofNullable(estate.get(id)),
            held::contains,
            base,
            (argv, stdin, deadline) -> {
              starting.countDown();
              try {
                started.await();
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
              return new RunnerDocker.Result(0, "", "", false, false);
            });
    slow.cgroup(dir.resolve("no-cgroup").toString());
    AtomicInteger set = new AtomicInteger();
    var start =
        java.util.concurrent.CompletableFuture.supplyAsync(
            () ->
                slow.answer(
                    new Exec(
                        UUID.randomUUID(), ExecOp.START, L1, "s1", List.of("true"), Map.of(), null,
                        null, null, null)));
    starting.await();
    assertEquals(
        Optional.of(new LeaseLauncher.ShrinkWait("a command starts in it", true)),
        heldShrink(slow, set));
    started.countDown();
    assertEquals(
        DockerStatus.OK, start.get(20, java.util.concurrent.TimeUnit.SECONDS).status());
    assertEquals(Optional.empty(), heldShrink(slow, set));
    assertEquals(1, set.get());
  }

  private long pidIn(Path file) throws Exception {
    awaitTrue(() -> file.toFile().length() > 0);
    return Long.parseLong(Files.readString(file).strip());
  }

  private static boolean alive(long pid) {
    return ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
  }

  @Test
  void aShrinkWaitsForACancelledCommandsChildrenThatEndLate() throws Exception {
    Path group = dir.resolve("group-pid");
    Path own = dir.resolve("own-pid");
    // one child ends two seconds after its TERM; one has a session of its own and ends likewise
    String late = "trap 'sleep 2; exit 0' TERM; echo $$ > %s; while :; do sleep 0.1; done";
    start(
        "late", Map.of(), "sh", "-c",
        "sh -c \"$1\" & setsid sh -c \"$2\" & wait", "x", late.formatted(group), late.formatted(own));
    long groupPid = pidIn(group);
    long ownPid = pidIn(own);
    assertEquals(Optional.empty(), waits(), "a running command that was not cancelled is no reason");

    var cancel =
        java.util.concurrent.CompletableFuture.supplyAsync(
            () -> ask(ExecOp.CANCEL, "late", null, null, null, null));
    awaitTrue(() -> Files.exists(ed("late").resolve("cancelled")));
    assertEquals(ExecState.CANCELLED, state("late").state(), "qits-system hears of it at once");
    Optional<String> during = waits();
    assertTrue(during.orElse("").contains("cancelled exec late still has"), during::toString);

    assertEquals(DockerStatus.OK, cancel.get(30, java.util.concurrent.TimeUnit.SECONDS).status());
    assertFalse(alive(groupPid), "the cancel answers once they are gone");
    assertFalse(alive(ownPid), "the one in a session of its own too");
    assertEquals(Optional.empty(), waits());
  }

  @Test
  void aCancelKillsAChildInItsOwnSessionThatIgnoresTheTerm() throws Exception {
    Path own = dir.resolve("deaf-pid");
    start(
        "deaf", Map.of(), "sh", "-c",
        "setsid sh -c \"$1\" & wait", "x",
        "trap '' TERM; echo $$ > " + own + "; while :; do sleep 0.1; done");
    long pid = pidIn(own);

    ask(ExecOp.CANCEL, "deaf", null, null, null, null);
    assertFalse(alive(pid));
    assertEquals(Optional.empty(), waits());
  }

  @Test
  void aCancelledCommandThatNeverEndsKeepsTheMemoryWithAWarningUntilItIsGone() throws Exception {
    start("never", Map.of(), "sleep", "300");
    awaitTrue(() -> ed("never").resolve("pid").toFile().length() > 0);
    long pid = pidIn(ed("never").resolve("pid"));
    Path immortal = Files.createFile(dir.resolve("immortal"));
    try (LogCapture log = LogCapture.start(LeaseExecs.class)) {
      long before = System.nanoTime();
      ExecResult cancelled = ask(ExecOp.CANCEL, "never", null, null, null, null);
      long took = Duration.ofNanos(System.nanoTime() - before).toMillis();
      assertTrue(took < 14_000, () -> "qits-system waits 15 s, the cancel took " + took + " ms");
      assertEquals(DockerStatus.OK, cancelled.status(), cancelled::toString);
      assertTrue(
          log.lines().stream()
              .anyMatch(l -> l.startsWith("WARN") && l.contains("never") && l.contains("outlived")),
          () -> log.lines().toString());
    }
    assertTrue(waits().orElse("").contains("cancelled exec never still has 2 process"), waits()::toString);
    assertTrue(waits().isPresent(), "for as long as it lives");

    Files.delete(immortal);
    ask(ExecOp.CANCEL, "never", null, null, null, null);
    assertFalse(alive(pid));
    assertEquals(Optional.empty(), waits());
  }

  @Test
  void aShrinkNeverGoesBelowTheMemoryTheKernelCannotReclaim() throws Exception {
    Path cgroup = Files.createDirectories(dir.resolve("cgroup"));
    execs.cgroup(cgroup.toString());
    // 900 MiB in use: 800 of clean page cache, 20 of reclaimable slab, 80 that must stay
    Files.writeString(cgroup.resolve("memory.current"), (900L << 20) + "\n");
    memoryStat(cgroup, 800, 0);
    assertEquals(Optional.empty(), waits(), "page cache is no reason: a normal end shrinks");

    // the same page cache, 100 MiB of it not written back yet
    memoryStat(cgroup, 800, 100);
    assertEquals((180L << 20) + " bytes in use cannot be reclaimed", waits().orElse(null));

    // a file in a tmpfs is in memory.current and in no file counter
    memoryStat(cgroup, 300, 0);
    assertTrue(waits().isPresent());
  }

  private static void memoryStat(Path cgroup, long fileMiB, long dirtyMiB) throws Exception {
    Files.writeString(
        cgroup.resolve("memory.stat"),
        "anon 1\ninactive_file %d\nactive_file %d\nfile_dirty %d\nfile_writeback 0\nslab_reclaimable %d\n"
            .formatted((fileMiB - 100) << 20, 100L << 20, dirtyMiB << 20, 20L << 20));
  }

  @Test
  void aLookThatFailsIsAReasonNotToShrink() throws Exception {
    Files.createFile(fail);
    assertTrue(waits().orElse("").contains("could not be read"), waits()::toString);
  }

  @Test
  void aCancelOfACommandThatEndedChangesNothing() throws Exception {
    start("e4", Map.of(), "true");
    awaitEnd("e4");
    ExecResult cancelled = ask(ExecOp.CANCEL, "e4", null, null, null, null);
    assertEquals(new ExecReport("e4", ExecState.EXITED, 0, false, null), cancelled.execs().getFirst());
  }

  @Test
  void anIdTakenIsRefusedAndAWorkdirThatIsNotThereEndsWith126() throws Exception {
    start("e5", Map.of(), "true");
    ExecResult twice = start("e5", Map.of(), "true");
    assertEquals(DockerStatus.REFUSED, twice.status());
    assertTrue(twice.detail().contains("exists already"), twice.detail());

    ask(ExecOp.START, "e6", List.of("true"), Map.of(), "/no/such/dir", null);
    assertEquals(126, awaitEnd("e6").exitCode());
    assertTrue(
        ask(ExecOp.LOG_PAGE, "e6", null, null, null, 0L).text().contains("cannot enter /no/such/dir"));
  }

  @Test
  void theDefaultWorkdirOfARequestsContainerIsWhereThePreparerSeesItsDirectory() throws Exception {
    ask(ExecOp.START, "e7", List.of("pwd"), Map.of(), null, null);
    awaitEnd("e7");
    String seven = ask(ExecOp.LOG_PAGE, "e7", null, null, null, 0L).text();
    assertTrue(
        seven.equals("/work/rel-r1\n") || seven.contains("cannot enter /work/rel-r1\n"),
        "it ran in /work/<its key>, or said it could not: " + seven);
  }

  @Test
  void theWorkdirOfARequestsLeaseWhoseKeyIsNoReleaseKeyIsTheWorkspace() {
    LeaseEntry odd = release(L1, null);
    LeaseEntry noKey =
        new LeaseEntry(
            odd.leaseId(), odd.slotType(), odd.desired(), odd.spec(), odd.specHash(), null,
            odd.adopt(), odd.generation(), odd.memory(), odd.role());
    LeaseEntry badKey =
        new LeaseEntry(
            odd.leaseId(), odd.slotType(), odd.desired(), odd.spec(), odd.specHash(), "rel-../x",
            odd.adopt(), odd.generation(), odd.memory(), odd.role());
    Exec start = new Exec(UUID.randomUUID(), ExecOp.START, L1, "w", List.of("pwd"), Map.of(),
        null, null, null, null);
    assertEquals("/work/rel-r1", LeaseExecs.workdirOf(start, odd));
    assertEquals("/workspace", LeaseExecs.workdirOf(start, noKey));
    assertEquals("/workspace", LeaseExecs.workdirOf(start, badKey));
  }

  @Test
  void aShellThatDiedWithoutAnExitRecordIsFailed() throws Exception {
    start("e9", Map.of(), "sleep", "60");
    awaitTrue(() -> Files.exists(ed("e9").resolve("pid")));
    String pid = Files.readString(ed("e9").resolve("pid")).strip();
    new ProcessBuilder("kill", "-KILL", "--", "-" + pid).start().waitFor();
    new ProcessBuilder("kill", "-KILL", pid).start().waitFor();
    ExecReport failed = awaitEnd("e9");
    assertEquals(ExecState.FAILED, failed.state());
    assertNull(failed.exitCode());
  }

  /**
   * qits-4727: a command that ends between the look for its exit file and the look for its process
   * is told by its exit code. {@code between} runs after its pid was read, where the second look
   * is still to come.
   */
  private String statesWhile(String between) throws Exception {
    Path prefix = work.resolve("race-");
    Path dir = Files.createDirectories(work.resolve("race-e1"));
    Process gone = new ProcessBuilder("true").start();
    gone.waitFor();
    Files.writeString(dir.resolve("pid"), gone.pid() + "\n");
    Files.writeString(dir.resolve("oom0"), "0\n");
    String read = "read -r pid _ < \"$d/pid\"";
    assertTrue(LeaseExecs.STATES.contains(read), "the place between the two looks");
    String script = LeaseExecs.STATES.replace(read, read + "\n" + between);
    Process look =
        new ProcessBuilder("sh", "-c", script, "qits-exec", prefix.toString(), "e1").start();
    String out = new String(look.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    look.waitFor();
    return out;
  }

  @Test
  void aCommandThatEndsDuringTheLookIsToldByItsExitCode() throws Exception {
    ExecReport ended =
        LeaseExecs.parseStates(statesWhile("echo '3 0' > \"$d/exit\"")).getFirst();
    assertEquals(ExecState.EXITED, ended.state());
    assertEquals(3, ended.exitCode());
  }

  @Test
  void aCommandGoneWithoutAnExitCodeHasFailed() throws Exception {
    assertEquals(ExecState.FAILED, LeaseExecs.parseStates(statesWhile(":")).getFirst().state());
  }

  @Test
  void aCommandCancelledDuringTheLookIsCancelled() throws Exception {
    assertEquals(
        ExecState.CANCELLED,
        LeaseExecs.parseStates(statesWhile(": > \"$d/cancelled\"")).getFirst().state());
  }

  /** An empty exit file, as a power loss leaves one, was read as exit code 0. */
  @Test
  void anExitFileWithoutANumberIsNoSuccess() throws Exception {
    assertEquals(
        ExecState.FAILED, LeaseExecs.parseStates(statesWhile(": > \"$d/exit\"")).getFirst().state());
    Path dir = work.resolve("race-e1");
    Files.writeString(dir.resolve("exit"), "");
    Process wait =
        new ProcessBuilder("sh", "-c", LeaseExecs.WAIT, "qits-exec", work.resolve("race-") + "", "e1")
            .start();
    String out = new String(wait.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    assertEquals(ExecState.FAILED, LeaseExecs.parseStates(out).getFirst().state());
  }

  @Test
  void whatIsNotARunningReleaseLeaseOrAKnownCommandIsNotFound() throws Exception {
    assertEquals(
        DockerStatus.NOT_FOUND,
        execs.answer(new Exec(UUID.randomUUID(), ExecOp.STATES, "other", null, null, null, null, null))
            .status());
    estate.put("ended", new LeaseEntry("ended", SlotType.RELEASE, DesiredState.ENDED, null, null,
        null, null));
    assertEquals(
        DockerStatus.NOT_FOUND,
        execs.answer(new Exec(UUID.randomUUID(), ExecOp.STATES, "ended", null, null, null, null, null))
            .status());
    LeaseEntry ws = new LeaseEntry("ws", SlotType.WORKSPACE, DesiredState.RUNNING,
        new LeaseSpec(IMAGE, Map.of(), "1000", null), "h", "ws-1", null);
    estate.put("ws", ws);
    assertEquals(
        DockerStatus.NOT_FOUND,
        execs.answer(new Exec(UUID.randomUUID(), ExecOp.STATES, "ws", null, null, null, null, null))
            .status(),
        "commands run in RELEASE leases alone");
    assertEquals(DockerStatus.NOT_FOUND, ask(ExecOp.LOG_PAGE, "nope", null, null, null, 0L).status());
    assertEquals(DockerStatus.NOT_FOUND, ask(ExecOp.CANCEL, "nope", null, null, null, null).status());
    assertEquals(List.of(), ask(ExecOp.STATES, null, null, null, null, null).execs(), "none asked");
    assertEquals(List.of(), states("e1").execs(), "none yet");

    Files.writeString(inspect, "c1|exited|0|" + L1 + "|RELEASE|h|m|false|null|0|net |0\n");
    ExecResult stopped = start("e10", Map.of(), "true");
    assertEquals(DockerStatus.NOT_FOUND, stopped.status());
    assertTrue(stopped.detail().contains("no running container"), stopped.detail());
    Files.writeString(inspect, "");
    assertEquals(DockerStatus.NOT_FOUND, start("e10", Map.of(), "true").status());
  }

  @Test
  void anIdAKeyAWorkdirOrACommandItCannotTakeIsRefused() {
    assertEquals(DockerStatus.REFUSED, start("../x", Map.of(), "true").status());
    assertEquals(DockerStatus.REFUSED, start("e1", Map.of("A-B", "x"), "true").status());
    assertEquals(
        DockerStatus.REFUSED,
        ask(ExecOp.START, "e1", List.of("true"), Map.of(), "relative", null).status());
    assertEquals(DockerStatus.REFUSED, start("e1", Map.of(), "echo", "a\0b").status());
  }

  @Test
  void dockerThatFailsIsAFailedAnswer() throws Exception {
    start("e11", Map.of(), "true");
    awaitEnd("e11");
    Files.writeString(fail, "");
    // the inspect fails first: a container docker cannot say anything about
    for (ExecResult r :
        List.of(
            start("e12", Map.of(), "true"),
            states("e11"),
            ask(ExecOp.LOG_PAGE, "e11", null, null, null, 0L),
            ask(ExecOp.CANCEL, "e11", null, null, null, null))) {
      assertEquals(DockerStatus.FAILED, r.status(), r::toString);
    }
  }

  @Test
  void dockerExecThatFailsAfterTheInspectIsAFailedAnswer() throws Exception {
    Path docker = dir.resolve("docker2");
    Files.writeString(
        docker,
        """
        #!/bin/sh
        case "$1" in
          inspect) cat "%s"; exit 0 ;;
          exec) echo "exec broke" >&2; exit 1 ;;
        esac
        """
            .formatted(inspect));
    Files.setPosixFilePermissions(docker, PosixFilePermissions.fromString("rwx------"));
    RunnerDocker runner = new RunnerDocker(IDENTITY, docker.toString(), Duration.ofSeconds(20));
    LeaseExecs broken =
        new LeaseExecs(
            runner,
            new TargetNames(IDENTITY, TARGET),
            new LeaseContainers(IDENTITY, TARGET, runner),
            id -> Optional.ofNullable(estate.get(id)),
            held::contains,
            base);
    for (ExecOp op : ExecOp.values()) {
      ExecResult r =
          broken.answer(
              new Exec(
                  UUID.randomUUID(), op, L1, "e1", List.of("true"), Map.of(), null, 0L, null,
                  false, List.of("e1")));
      assertEquals(DockerStatus.FAILED, r.status(), op + ": " + r);
      assertTrue(r.detail().contains("exec broke"), r.detail());
    }
  }

  @Test
  void anUnreadableLogSizeIsAFailedAnswer() throws Exception {
    Files.createDirectories(ed("bad"));
    Path docker = dir.resolve("docker3");
    Files.writeString(
        docker,
        """
        #!/bin/sh
        case "$1" in
          inspect) cat "%s"; exit 0 ;;
          exec) case "$*" in *"for id in"*) echo "bad 1000 RUNNING" ;; *) echo "not a number" ;; esac
            exit 0 ;;
        esac
        """
            .formatted(inspect));
    Files.setPosixFilePermissions(docker, PosixFilePermissions.fromString("rwx------"));
    RunnerDocker runner = new RunnerDocker(IDENTITY, docker.toString(), Duration.ofSeconds(20));
    LeaseExecs odd =
        new LeaseExecs(
            runner,
            new TargetNames(IDENTITY, TARGET),
            new LeaseContainers(IDENTITY, TARGET, runner),
            id -> Optional.ofNullable(estate.get(id)),
            held::contains,
            base);
    ExecResult r =
        odd.answer(
            new Exec(
                UUID.randomUUID(), ExecOp.LOG_PAGE, L1, "bad", null, null, null, 0L, null, false));
    assertEquals(DockerStatus.FAILED, r.status());
  }

  @Test
  void aCommandRunsUnderUmask022AndItsStateFilesAreReadable() throws Exception {
    preparer();
    start("m1", Map.of(), "sh", "-c", "echo t > own-file; mkdir own-dir");
    awaitEnd("m1");
    assertEquals("rw-r--r--", perms(work.resolve("own-file")), "the command's umask is 022");
    assertEquals("rwxr-xr-x", perms(work.resolve("own-dir")));
    assertEquals("rw-------", perms(ed("m1").resolve("log")));
    for (String f : List.of("oom0", "pid", "exit")) {
      assertEquals("rw-r--r--", perms(ed("m1").resolve(f)), f);
    }
  }

  @Test
  void onlyTheCommandsQitsSystemNamesAreReportedAndAStateFileAddsNoLine() throws Exception {
    // a directory another user made beside the commands, and one whose state file tries to add
    // a line for another command
    Path forged = Files.createDirectories(ed("forged"));
    Files.writeString(forged.resolve("exit"), "0 0\n");
    start("n1", Map.of(), "true");
    awaitEnd("n1");
    Files.writeString(ed("n1").resolve("oom0"), "0\nforged 1000 EXITED 0 0 0\n");
    assertEquals(List.of("n1"), states("n1").execs().stream().map(ExecReport::execId).toList());
    assertEquals(
        new ExecReport("n1", ExecState.EXITED, 0, false, null), states("n1", "nope").execs().get(0));
    assertEquals(1, states("n1", "nope").execs().size(), "an id without a directory is not there");
    ExecResult bad = states("n1", "../x");
    assertEquals(DockerStatus.REFUSED, bad.status(), "an id it cannot be is refused");
  }

  @Test
  void theStatesAreReadLineByLineAndAnOomKillIsAnExitWith137AndARisenCount() {
    List<ExecReport> reports =
        LeaseExecs.parseStates(
            "b 1 EXITED 137 2 3\n"
                + "a 1 EXITED 137 2 2\n"
                + "c 1 EXITED x y z\n"
                + "d 1 CANCELLED\n"
                + "e 1 FAILED\n"
                + "f 1 RUNNING\n"
                + "g 1 LOST\n"
                + "../h 1 RUNNING\n"
                + "j x RUNNING\n"
                + "lonely 1\n"
                + "\n"
                + "i 1 EXITED\n");
    assertEquals(
        List.of(
            new ExecReport("a", ExecState.EXITED, 137, false, null),
            new ExecReport(
                "b",
                ExecState.EXITED,
                137,
                true,
                "the kernel's OOM killer ended it: the lease's memory was too small"),
            new ExecReport("c", ExecState.EXITED, null, false, null),
            new ExecReport("d", ExecState.CANCELLED, null, null, "cancelled"),
            new ExecReport(
                "e", ExecState.FAILED, null, null, "its shell ended without an exit code"),
            new ExecReport("f", ExecState.RUNNING, null, null, null),
            new ExecReport("i", ExecState.EXITED, null, false, null)),
        reports);
    assertEquals(List.of(), LeaseExecs.parseStates(null));
  }

  @Test
  void secretsAreTheLongValuesOfSecretKeysAndAreKeptWhileTheirLeaseRuns() throws Exception {
    Map<String, String> env = new LinkedHashMap<>();
    env.put("QITS_TOKEN", "long-enough-token");
    env.put("API_TOKEN", "short");
    env.put("PLAIN", "not-a-secret-value");
    env.put("PASSWORD", null);
    assertEquals(List.of("long-enough-token"), LeaseExecs.secretsOf(env));

    preparer();
    start("e13", Map.of("QITS_TOKEN", "long-enough-token"), "true");
    assertEquals(1, execs.held());
    execs.retain(Set.of(L1));
    assertEquals(1, execs.held());
    execs.retain(Set.of());
    assertEquals(0, execs.held(), "forgotten when the lease ends");
    awaitEnd("e13");
  }

  @Test
  void aCommandGetsTheLiveNodeMirrorAddressesAndDropsCallerNodeVars() throws Exception {
    Map<String, String> specEnv = new LinkedHashMap<>();
    specEnv.put("QITS_MAVEN_REPOSITORY_URL", "https://registry.example/artifacts/maven/maven");
    specEnv.put("QITS_MAVEN_CENTRAL_URL", "https://mirror.example/mirror/maven/central");
    specEnv.put("GOPROXY", "https://registry.example/artifacts/go/go,https://mirror.example/mirror/go/golang,off");
    estate.put(
        L1,
        new LeaseEntry(
            L1,
            SlotType.RELEASE,
            DesiredState.RUNNING,
            new LeaseSpec(IMAGE, specEnv, "1001", new Limits("1g", null, null, null, null)),
            "h",
            null,
            null,
            0,
            null,
            SystemRunnerProtocol.ROLE_PREPARER));
    java.util.concurrent.atomic.AtomicReference<Map<String, String>> routed =
        new java.util.concurrent.atomic.AtomicReference<>(Map.of());
    RunnerDocker runner =
        new RunnerDocker(IDENTITY, dir.resolve("docker").toString(), Duration.ofSeconds(20));
    LeaseExecs withMirror =
        new LeaseExecs(
            runner,
            new TargetNames(IDENTITY, TARGET),
            new LeaseContainers(IDENTITY, TARGET, runner),
            id -> Optional.ofNullable(estate.get(id)),
            held::contains,
            route -> route == SlotPolicy.NodeArtifacts.LEASE_NETWORK ? routed.get() : Map.of(),
            base);

    // Mirror comes up AFTER the preparer started: the exec gets the live node URLs, and spoofed
    // QITS_NODE_* values from the caller are ignored.
    Map<String, String> live = new LinkedHashMap<>(NodeMirrorPlane.nodeArtifacts("172.18.0.1"));
    live.put(NodeMirrorPlane.NODE_GIT_URL, "http://172.18.0.1:47380/git/");
    routed.set(live);
    Map<String, String> callerEnv = new LinkedHashMap<>();
    callerEnv.put("QITS_NODE_GOPROXY", "http://evil/go");
    callerEnv.put("QITS_NODE_GIT_URL", "http://evil/git/");
    ExecResult started =
        withMirror.answer(
            new Exec(
                UUID.randomUUID(),
                ExecOp.START,
                L1,
                "e-mirror-on",
                List.of(
                    "sh",
                    "-c",
                    "printf '%s|%s|%s|%s|%s\\n' \"$QITS_MAVEN_CENTRAL_URL\" \"$QITS_MAVEN_REPOSITORY_URL\" \"$GOPROXY\" \"$QITS_NODE_GOPROXY\" \"$QITS_NODE_GIT_URL\""),
                callerEnv,
                work.toString(),
                null,
                "rel-me",
                null));
    assertEquals(DockerStatus.OK, started.status(), started::toString);
    awaitTrue(() -> Files.exists(ed("e-mirror-on").resolve("exit")));
    String outOn = Files.readString(ed("e-mirror-on").resolve("log")).trim();
    assertEquals(
        "http://172.18.0.1:47380/artifacts/registry/artifacts/maven/central"
            + "|http://172.18.0.1:47380/artifacts/registry/artifacts/maven/maven"
            + "|http://172.18.0.1:47380/artifacts/registry/artifacts/go/go,http://172.18.0.1:47380/artifacts/registry/artifacts/go/golang,off"
            + "|http://172.18.0.1:47380/artifacts/registry/artifacts/go/go,http://172.18.0.1:47380/artifacts/registry/artifacts/go/golang,off"
            + "|http://172.18.0.1:47380/git/",
        outOn);

    // Mirror later stops: the next exec falls back to the spec's addresses and unsets QITS_NODE_*.
    routed.set(Map.of());
    ExecResult stopped =
        withMirror.answer(
            new Exec(
                UUID.randomUUID(),
                ExecOp.START,
                L1,
                "e-mirror-off",
                List.of(
                    "sh",
                    "-c",
                    "printf '%s|%s|%s|%s\\n' \"$QITS_MAVEN_CENTRAL_URL\" \"$GOPROXY\" \"${QITS_NODE_GOPROXY-unset}\" \"${QITS_NODE_GIT_URL-unset}\""),
                callerEnv,
                work.toString(),
                null,
                "rel-me",
                null));
    assertEquals(DockerStatus.OK, stopped.status(), stopped::toString);
    awaitTrue(() -> Files.exists(ed("e-mirror-off").resolve("exit")));
    String outOff = Files.readString(ed("e-mirror-off").resolve("log")).trim();
    assertEquals(
        "https://mirror.example/mirror/maven/central"
            + "|https://registry.example/artifacts/go/go,https://mirror.example/mirror/go/golang,off"
            + "|unset|unset",
        outOff);
  }

  /**
   * qits-3986: while the node mirror is on but not routed yet (right after a runner start, as on
   * 2026-12-16 11:19Z for steps 77135 and 77113), a release command is refused for now, naming the
   * mirror, and never started with the platform's URLs; once routed it starts with the node's.
   */
  @Test
  void aCommandWaitsWhileTheNodeMirrorIsOnButNotRoutedAndStartsOnceItIs() throws Exception {
    Map<String, String> specEnv = new LinkedHashMap<>();
    specEnv.put("QITS_MAVEN_CENTRAL_URL", "https://mirror.example/mirror/maven/central");
    estate.put(
        L1,
        new LeaseEntry(
            L1,
            SlotType.RELEASE,
            DesiredState.RUNNING,
            new LeaseSpec(IMAGE, specEnv, "1001", new Limits("1g", null, null, null, null)),
            "h",
            null,
            null,
            0,
            null,
            SystemRunnerProtocol.ROLE_PREPARER));
    java.util.concurrent.atomic.AtomicReference<Map<String, String>> routed =
        new java.util.concurrent.atomic.AtomicReference<>(Map.of());
    java.util.concurrent.atomic.AtomicReference<Optional<String>> waits =
        new java.util.concurrent.atomic.AtomicReference<>(
            Optional.of("the node mirror does not serve its artifacts yet"));
    RunnerDocker runner =
        new RunnerDocker(IDENTITY, dir.resolve("docker").toString(), Duration.ofSeconds(20));
    LeaseExecs withMirror =
        new LeaseExecs(
                runner,
                new TargetNames(IDENTITY, TARGET),
                new LeaseContainers(IDENTITY, TARGET, runner),
                id -> Optional.ofNullable(estate.get(id)),
                held::contains,
                route -> route == SlotPolicy.NodeArtifacts.LEASE_NETWORK ? routed.get() : Map.of(),
                base)
            .nodeMirror(waits::get, () -> null);
    java.util.function.Function<String, Exec> start =
        id ->
            new Exec(
                UUID.randomUUID(),
                ExecOp.START,
                L1,
                id,
                List.of("sh", "-c", "printf '%s\\n' \"$QITS_MAVEN_CENTRAL_URL\""),
                Map.of(),
                work.toString(),
                null,
                "rel-me",
                null);

    ExecResult refused = withMirror.answer(start.apply("e-waits"));
    assertEquals(DockerStatus.REFUSED, refused.status(), refused::toString);
    assertTrue(refused.detail().contains("node mirror"), refused.detail());
    assertFalse(Files.exists(ed("e-waits")), "nothing started");

    routed.set(NodeMirrorPlane.nodeArtifacts("172.18.0.1"));
    waits.set(Optional.empty());
    ExecResult started = withMirror.answer(start.apply("e-routed"));
    assertEquals(DockerStatus.OK, started.status(), started::toString);
    awaitTrue(() -> Files.exists(ed("e-routed").resolve("exit")));
    assertEquals(
        "http://172.18.0.1:47380/artifacts/registry/artifacts/maven/central",
        Files.readString(ed("e-routed").resolve("log")).trim());
  }

  /**
   * qits-3986: a lease with its own image builder gets the shared builder's registry tables of
   * now in every command, not those of its create, which may predate the node's image cache; a
   * caller's own value is replaced.
   */
  @Test
  void anOwnBuilderCommandGetsTheBuildersRegistryTablesOfNow() throws Exception {
    Map<String, String> specEnv = new LinkedHashMap<>();
    specEnv.put(
        SystemRunnerProtocol.RELEASE_IMAGE_BUILDER, SystemRunnerProtocol.IMAGE_BUILDER_ROOTLESS);
    estate.put(
        L1,
        new LeaseEntry(
            L1,
            SlotType.RELEASE,
            DesiredState.RUNNING,
            new LeaseSpec(IMAGE, specEnv, "1001", new Limits("1g", null, null, null, null)),
            "h",
            null,
            null,
            0,
            null,
            null));
    java.util.concurrent.atomic.AtomicReference<String> tables =
        new java.util.concurrent.atomic.AtomicReference<>("[registry.\"a\"]\n");
    RunnerDocker runner =
        new RunnerDocker(IDENTITY, dir.resolve("docker").toString(), Duration.ofSeconds(20));
    LeaseExecs withBuilder =
        new LeaseExecs(
                runner,
                new TargetNames(IDENTITY, TARGET),
                new LeaseContainers(IDENTITY, TARGET, runner),
                id -> Optional.ofNullable(estate.get(id)),
                held::contains,
                route -> Map.of(),
                base)
            .nodeMirror(Optional::empty, tables::get);
    String key = SystemRunnerProtocol.RELEASE_BUILDKIT_REGISTRY_CONFIG;
    java.util.function.Function<String, Exec> start =
        id ->
            new Exec(
                UUID.randomUUID(),
                ExecOp.START,
                L1,
                id,
                List.of("sh", "-c", "printf '%s\\n' \"${" + key + "-unset}\""),
                Map.of(key, "c3Bvb2Y="),
                work.toString(),
                null,
                "rel-me",
                null);

    assertEquals(DockerStatus.OK, withBuilder.answer(start.apply("e-b1")).status());
    awaitTrue(() -> Files.exists(ed("e-b1").resolve("exit")));
    assertEquals(
        java.util.Base64.getEncoder()
            .encodeToString("[registry.\"a\"]\n".getBytes(StandardCharsets.UTF_8)),
        Files.readString(ed("e-b1").resolve("log")).trim());

    tables.set("[registry.\"cache\"]\n[registry.\"a\"]\n");
    assertEquals(DockerStatus.OK, withBuilder.answer(start.apply("e-b2")).status());
    awaitTrue(() -> Files.exists(ed("e-b2").resolve("exit")));
    assertEquals(
        java.util.Base64.getEncoder()
            .encodeToString(
                "[registry.\"cache\"]\n[registry.\"a\"]\n".getBytes(StandardCharsets.UTF_8)),
        Files.readString(ed("e-b2").resolve("log")).trim());
  }

  @Test
  void anExceptionIsAFailedAnswerNamingIt() {
    LeaseExecs throwing =
        new LeaseExecs(
            null,
            new TargetNames(IDENTITY, TARGET),
            null,
            id -> {
              throw new IllegalStateException("estate unreadable");
            },
            key -> true,
            base);
    ExecResult r = throwing.answer(new Exec(UUID.randomUUID(), ExecOp.STATES, L1, null, null,
        null, null, null));
    assertEquals(DockerStatus.FAILED, r.status());
    assertTrue(r.detail().contains("estate unreadable"), r.detail());
  }

  @Test
  void watcherPushesExecExitedWhenCommandCompletes() throws Exception {
    var pushed = new java.util.concurrent.CopyOnWriteArrayList<Map.Entry<String, ExecReport>>();
    RunnerDocker fakeDocker =
        new RunnerDocker(IDENTITY, dir.resolve("docker").toString(), Duration.ofSeconds(10));
    TargetNames names = new TargetNames(IDENTITY, TARGET);
    LeaseContainers containers = new LeaseContainers(IDENTITY, TARGET, fakeDocker);
    LeaseExecs watching =
        new LeaseExecs(
            fakeDocker,
            names,
            containers,
            id -> Optional.ofNullable(estate.get(id)),
            held::contains,
            route -> Map.of(),
            base,
            (leaseId, report) -> pushed.add(Map.entry(leaseId, report)));
    try {
      ExecResult started =
          watching.answer(
              new Exec(
                  UUID.randomUUID(),
                  ExecOp.START,
                  L1,
                  "e-watch",
                  List.of("sh", "-c", "exit 7"),
                  Map.of(),
                  work.toString(),
                  null,
                  "rel-me",
                  null));
      assertEquals(DockerStatus.OK, started.status(), started::toString);
      awaitTrue(() -> !pushed.isEmpty());
      assertEquals(L1, pushed.getFirst().getKey());
      assertEquals("e-watch", pushed.getFirst().getValue().execId());
      assertEquals(ExecState.EXITED, pushed.getFirst().getValue().state());
      assertEquals(7, pushed.getFirst().getValue().exitCode());
    } finally {
      watching.close();
    }
  }

  private static void awaitTrue(BooleanSupplier condition) throws InterruptedException {
    long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
    while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
      Thread.sleep(50);
    }
    assertTrue(condition.getAsBoolean(), "not within 20 s");
  }
}
