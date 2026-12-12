package eu.wohlben.qits.systemrunner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.runner.toolkit.NodeRecord;
import eu.wohlben.qits.runner.toolkit.NodeRecord.Level;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The kernel log as node records (qits-3206), read from regular files as the same parser reads
 * {@code /dev/kmsg}: which lines ship, their attributes and times, the sequence kept across a
 * restart and reset by a new boot, an unreadable device logged once, and the setting that switches
 * it off.
 */
class KernelLogTest {

  private static final Instant NOW = Instant.parse("2026-12-07T09:00:00Z");
  private static final long NOW_NANOS = NOW.getEpochSecond() * 1_000_000_000L;
  private static final String CID =
      "4f6c1e0b2a9d4f6c1e0b2a9d4f6c1e0b2a9d4f6c1e0b2a9d4f6c1e0b2a9d0001";

  private static final String OUT_OF_MEMORY =
      "Out of memory: Killed process 1234 (java) total-vm:8123456kB, anon-rss:4012345kB,"
          + " file-rss:0kB, shmem-rss:0kB, UID:1000 pgtables:9000kB oom_score_adj:800";
  private static final String OOM_KILL =
      "oom-kill:constraint=CONSTRAINT_MEMCG,nodemask=(null),cpuset=docker-"
          + CID
          + ".scope,mems_allowed=0,oom_memcg=/system.slice/docker-"
          + CID
          + ".scope,task_memcg=/system.slice/docker-"
          + CID
          + ".scope,task=java,pid=1234,uid=1000";
  private static final String SEGFAULT =
      "python3[4321]: segfault at 0 ip 00007f3a1c2b4d5e sp 00007ffd9e8f7a60 error 4 in"
          + " libc.so.6[7f3a1c200000+195000]";

  @TempDir Path dir;

  private final List<NodeRecord> shipped = Collections.synchronizedList(new ArrayList<>());
  private final ContainerEventsTest.MovingClock clock = new ContainerEventsTest.MovingClock(NOW);
  private final List<Duration> slept = new ArrayList<>();

  /** Run at each sleep, in order; the reader is closed at the first sleep past the last. */
  private final Deque<Runnable> atSleep = new ArrayDeque<>();

  private KernelLog reader;

  /** What the reader under test names a container's lease by; none unless a test sets one. */
  private Function<String, List<String>> leaseOf = id -> List.of();

  @Test
  void onlyOomKillsAndFatalFaultsShipAsWarnsWithTheirSequencePriorityAndContainer()
      throws Exception {
    Path kmsg =
        kmsg(
            "6,100,900000000,-;eth0: link becomes ready",
            "3,101,950000000,-;" + OUT_OF_MEMORY,
            " SUBSYSTEM=memory",
            " DEVICE=+memory:x",
            "6,102,960000000,-;" + OOM_KILL,
            "6,103,970000000,c;" + SEGFAULT,
            "4,104,980000000,-;general protection fault, probably for non-canonical address",
            "6,105,990000000,-;java invoked oom-killer: gfp_mask=0xcc0(GFP_KERNEL), order=0",
            "4,106,991000000,-;audit: type=1400 apparmor=\"DENIED\"");
    uptime("1000.50 3000.00");
    bootId("boot-a");

    run(kmsg);

    assertEquals(
        List.of(OUT_OF_MEMORY, OOM_KILL, SEGFAULT),
        shipped.subList(0, 3).stream().map(NodeRecord::body).toList());
    assertEquals(5, shipped.size(), shipped::toString);
    assertTrue(shipped.stream().allMatch(r -> r.level() == Level.WARN));
    assertEquals(
        Map.of("qits.node.record", "kernel", "kernel.seq", "101", "kernel.priority", "3"),
        shipped.get(0).attributes());
    assertEquals(
        List.of("qits.node.record", "kernel.seq", "kernel.priority", "container.id"),
        List.copyOf(shipped.get(1).attributes().keySet()));
    assertEquals(CID, shipped.get(1).attributes().get("container.id"));
    assertEquals("6", shipped.get(1).attributes().get("kernel.priority"));
    assertFalse(shipped.get(2).attributes().containsKey("container.id"));
  }

  @Test
  void aContainerIsNamedByEitherCgroupDriversSpelling() {
    assertEquals(Optional.of(CID), KernelLog.containerId(OOM_KILL));
    assertEquals(
        Optional.of(CID),
        KernelLog.containerId("Memory cgroup out of memory: Killed process in /docker/" + CID));
    assertEquals(Optional.empty(), KernelLog.containerId(OUT_OF_MEMORY));
    assertEquals(Optional.empty(), KernelLog.containerId("docker-abc.scope"));
  }

  @Test
  void aRecordIsStampedAtBootPlusItsTimestampAndNeverInTheFuture() throws Exception {
    Path kmsg =
        kmsg("3,1,999000000,-;" + OUT_OF_MEMORY, "3,2,1200000000,-;" + OUT_OF_MEMORY);
    uptime("1000.50 3000.00");
    bootId("boot-a");

    run(kmsg);

    long boot = NOW_NANOS - 1_000_500_000_000L;
    assertEquals(boot + 999_000_000_000L, shipped.get(0).epochNanos(), "boot + 999 s");
    assertEquals(NOW_NANOS, shipped.get(1).epochNanos(), "past now: now");
  }

  @Test
  void aRecordArrivingAfterAWaitIsLiveStampedNowAndTheOffsetFollowsIt() throws Exception {
    Path kmsg = kmsg("3,1,999000000,-;" + OUT_OF_MEMORY);
    uptime("1000.50 3000.00");
    bootId("boot-a");
    // A suspended host: the monotonic timestamps went on from where they were, 5 s later.
    atSleep.add(() -> {});
    atSleep.add(
        () ->
            append(
                kmsg, "3,2,1005000000,-;" + OUT_OF_MEMORY, "3,3,1004000000,-;" + OUT_OF_MEMORY));

    run(kmsg);

    assertEquals(3, shipped.size(), shipped::toString);
    long now = NOW_NANOS + Duration.ofSeconds(2).toNanos();
    assertEquals(now, shipped.get(1).epochNanos(), "live: stamped now");
    assertEquals(now - 1_000_000_000L, shipped.get(2).epochNanos(), "1 s before the live one");
  }

  @Test
  void aRestartSkipsWhatItShippedAndANewBootStartsAfresh() throws Exception {
    Path kmsg = kmsg("3,10,1000,-;" + OUT_OF_MEMORY, "6,11,2000,-;" + SEGFAULT);
    uptime("100.00 100.00");
    bootId("boot-a");
    run(kmsg);
    assertEquals(
        "boot-a 11", Files.readString(dir.resolve("state").resolve(KernelLog.CURSOR)).strip());

    append(kmsg, "3,12,3000,-;" + OUT_OF_MEMORY);
    shipped.clear();
    run(kmsg);
    assertEquals(List.of("12"), seqs());

    bootId("boot-b");
    shipped.clear();
    run(kmsg);
    assertEquals(List.of("10", "11", "12"), seqs(), "another boot's sequence numbers");
  }

  @Test
  void anUnreadableDeviceIsOneInfoLineAndATryEveryTenMinutesUntilItIsThere() throws Exception {
    Path kmsg = dir.resolve("kmsg");
    uptime("100.00 100.00");
    bootId("boot-a");
    atSleep.add(() -> {});
    atSleep.add(() -> {});
    atSleep.add(() -> append(kmsg, "3,1,1000,-;" + OUT_OF_MEMORY));

    try (LogCapture log = LogCapture.start(KernelLog.class)) {
      run(kmsg);
      assertEquals(
          List.of(
              "INFO system-runner does not read the kernel log at "
                  + kmsg
                  + ": No such file or directory; it tries again every 10 minutes",
              "INFO system-runner reads the kernel log at " + kmsg),
          log.lines());
    }
    assertEquals(
        List.of(KernelLog.RETRY, KernelLog.RETRY, KernelLog.RETRY), slept.subList(0, 3));
    assertEquals(1, shipped.size());
  }

  @Test
  void aBrokenPipeIsAnOverrunAndTheReaderReadsOn() throws Exception {
    reader = reader(dir.resolve("unused"));
    byte[] record = ("3,7,1000,-;" + OUT_OF_MEMORY + "\n").getBytes(StandardCharsets.UTF_8);
    InputStream device =
        new InputStream() {
          int reads;

          @Override
          public int read() {
            throw new UnsupportedOperationException();
          }

          @Override
          public int read(byte[] b) throws IOException {
            reads++;
            if (reads == 1) {
              throw new IOException("Broken pipe");
            }
            if (reads == 2) {
              System.arraycopy(record, 0, b, 0, record.length);
              return record.length;
            }
            return -1;
          }
        };

    reader.readFrom(device);

    assertEquals(List.of("7"), seqs());
  }

  @Test
  void theSettingIsTheDeviceByDefaultAndEmptySwitchesItOff() throws Exception {
    var identity = SystemRunnerIdentity.IDENTITY;
    assertEquals(
        Optional.of(Path.of("/dev/kmsg")),
        KernelLogSettings.parse(identity, name -> null).device());
    assertEquals(
        Optional.of(Path.of("/tmp/k")),
        KernelLogSettings.parse(
                identity, name -> name.equals("QITS_SYSTEM_RUNNER_KMSG") ? " /tmp/k " : null)
            .device());
    KernelLogSettings off =
        KernelLogSettings.parse(
            identity, name -> name.equals("QITS_SYSTEM_RUNNER_KMSG") ? "" : null);
    assertEquals(Optional.empty(), off.device());

    KernelLog none =
        new KernelLog(off, dir, shipped::add, clock, d -> {}, KernelLog.RETRY, KernelLog.POLL);
    try (LogCapture log = LogCapture.start(KernelLog.class)) {
      none.start();
      none.close();
      assertEquals(
          List.of(
              "INFO system-runner does not read the kernel log: QITS_SYSTEM_RUNNER_KMSG is empty"),
          log.lines());
    }
  }

  @Test
  void aKillInALeaseContainerNamesTheLeaseAndOtherContainersNone() {
    String other = CID.substring(0, 60) + "ffff";
    String lease = "01a2624f-9d47-7251-86b9-5b234882e4e3";
    KernelLog.Parsed hit = KernelLog.parse("6,102,960000000,-;" + OOM_KILL).orElseThrow();
    KernelLog.Parsed neighbour =
        KernelLog.parse("6,103,960000000,-;" + OOM_KILL.replace(CID, other)).orElseThrow();
    Function<String, List<String>> leases = id -> CID.equals(id) ? List.of(lease) : List.of();

    NodeRecord named = KernelLog.nodeRecord(hit, NOW_NANOS, leases);
    assertEquals(CID, named.attributes().get("container.id"));
    assertEquals(lease, named.attributes().get("qits.lease.id"));

    NodeRecord unnamed = KernelLog.nodeRecord(neighbour, NOW_NANOS, leases);
    assertEquals(other, unnamed.attributes().get("container.id"));
    assertFalse(unnamed.attributes().containsKey("qits.lease.id"));
    KernelLog.Parsed noCgroup = KernelLog.parse("3,104,970000000,-;" + OUT_OF_MEMORY).orElseThrow();
    NodeRecord none = KernelLog.nodeRecord(noCgroup, NOW_NANOS, leases);
    assertFalse(none.attributes().containsKey("qits.lease.id"));
  }

  @Test
  void theReaderShipsALeaseContainersKillWithItsLease() throws Exception {
    Path kmsg = kmsg("6,102,960000000,-;" + OOM_KILL);
    uptime("1000.50 3000.00");
    bootId("boot-a");
    leaseOf = id -> CID.equals(id) ? List.of("lease-1") : List.of();

    run(kmsg);

    assertEquals(1, shipped.size(), shipped::toString);
    assertEquals("lease-1", shipped.get(0).attributes().get("qits.lease.id"));
  }

  // ---- a kill inside a lease's image build (qits-3739) -------------------------------------------

  /** The target's builder, a BuildKit {@code RUN} step's id below it, and the step's own cgroup. */
  private static final String BUILDER =
      "9b1d2c3e4f5a6b7c8d9e0f1a2b3c4d5e6f7a8b9c0d1e2f3a4b5c6d7e8f9a0b1c";

  private static final String EXEC_ID = "k3x0m2q9v8b7n6c5z4l1p0o9i";

  /**
   * What the kernel (6.x) writes for a native-image killed at the builder's cap in a {@code RUN}
   * step: buildkitd's runc worker put the step in containerd's default {@code /buildkit/<exec id>}
   * of buildkitd's own cgroup namespace, whose root is the builder container's scope.
   */
  private static final String BUILDKIT_OOM_KILL =
      "oom-kill:constraint=CONSTRAINT_MEMCG,nodemask=(null),cpuset="
          + EXEC_ID
          + ",mems_allowed=0,oom_memcg=/system.slice/docker-"
          + BUILDER
          + ".scope,task_memcg=/system.slice/docker-"
          + BUILDER
          + ".scope/buildkit/"
          + EXEC_ID
          + ",task=native-image,pid=48213,uid=0";

  @Test
  void aKillInABuildKitStepNamesTheBuilderTheStepAndTheLeasesThatMayHaveSentIt() {
    KernelLog.Parsed step = KernelLog.parse("3,210,970000000,-;" + BUILDKIT_OOM_KILL).orElseThrow();
    String lease = "01a2624f-9d47-7251-86b9-5b234882e4e3";
    String other = "01a2624f-9d47-7251-86b9-5b234882e4e4";

    NodeRecord one =
        KernelLog.nodeRecord(
            step, NOW_NANOS, id -> BUILDER.equals(id) ? List.of(lease) : List.of());
    assertEquals(BUILDER, one.attributes().get("container.id"));
    assertEquals(EXEC_ID, one.attributes().get("buildkit.exec.id"));
    assertEquals(lease, one.attributes().get("qits.lease.id"));
    assertFalse(one.attributes().containsKey("qits.lease.ids"));

    NodeRecord several =
        KernelLog.nodeRecord(
            step, NOW_NANOS, id -> BUILDER.equals(id) ? List.of(lease, other) : List.of());
    assertFalse(several.attributes().containsKey("qits.lease.id"));
    assertEquals(lease + "," + other, several.attributes().get("qits.lease.ids"));

    // cgroupfs driver: docker/<builder>/buildkit/<exec id>
    KernelLog.Parsed cgroupfs =
        KernelLog.parse(
                "3,211,970000000,-;"
                    + BUILDKIT_OOM_KILL.replace(
                        "/system.slice/docker-" + BUILDER + ".scope", "/docker/" + BUILDER))
            .orElseThrow();
    NodeRecord fs =
        KernelLog.nodeRecord(
            cgroupfs, NOW_NANOS, id -> BUILDER.equals(id) ? List.of(lease) : List.of());
    assertEquals(BUILDER, fs.attributes().get("container.id"));
    assertEquals(EXEC_ID, fs.attributes().get("buildkit.exec.id"));
    assertEquals(lease, fs.attributes().get("qits.lease.id"));

    NodeRecord plain = KernelLog.nodeRecord(KernelLog.parse("6,212,960000000,-;" + OOM_KILL)
        .orElseThrow(), NOW_NANOS, id -> List.of());
    assertFalse(plain.attributes().containsKey("buildkit.exec.id"));
  }

  @Test
  void theParserIgnoresContinuationsAndJunk() {
    assertTrue(KernelLog.parse(" SUBSYSTEM=memory").isEmpty());
    assertTrue(KernelLog.parse("").isEmpty());
    assertTrue(KernelLog.parse("no header at all").isEmpty());
    assertTrue(KernelLog.parse("x,1,2,-;text").isEmpty());
    assertEquals(
        new KernelLog.Parsed(30, 5, 77, "a;b"), KernelLog.parse("30,5,77,-,caller=T1;a;b").get());
  }

  // ---- helpers ---------------------------------------------------------------------------------

  private List<String> seqs() {
    return shipped.stream().map(r -> r.attributes().get("kernel.seq")).toList();
  }

  /** The reader on {@code kmsg} until the sleeps {@link #atSleep} scripts run out. */
  private void run(Path kmsg) throws Exception {
    reader = reader(kmsg);
    reader.run();
  }

  private KernelLog reader(Path kmsg) throws IOException {
    Path state = Files.createDirectories(dir.resolve("state"));
    return new KernelLog(
        new KernelLogSettings(
            Optional.of(kmsg), dir.resolve("uptime"), dir.resolve("boot_id")),
        state,
        shipped::add,
        clock,
        d -> {
          slept.add(d);
          clock.advance(d);
          Runnable next = atSleep.poll();
          if (next == null) {
            reader.close();
          } else {
            next.run();
          }
        },
        KernelLog.RETRY,
        KernelLog.POLL,
        leaseOf);
  }

  private Path kmsg(String... lines) throws IOException {
    Path file = dir.resolve("kmsg");
    Files.writeString(file, String.join("\n", lines) + "\n");
    return file;
  }

  private static void append(Path file, String... lines) {
    try {
      Files.writeString(
          file,
          String.join("\n", lines) + "\n",
          StandardOpenOption.CREATE,
          StandardOpenOption.APPEND);
    } catch (IOException e) {
      throw new AssertionError(e);
    }
  }

  private void uptime(String text) throws IOException {
    Files.writeString(dir.resolve("uptime"), text + "\n");
  }

  private void bootId(String id) throws IOException {
    Files.writeString(dir.resolve("boot_id"), id + "\n");
  }
}
