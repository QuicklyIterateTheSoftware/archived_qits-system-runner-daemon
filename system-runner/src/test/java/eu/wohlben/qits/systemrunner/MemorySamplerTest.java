package eu.wohlben.qits.systemrunner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.systemrunner.protocol.NodeMemory;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The memory facts over a fake cgroup tree in a temp dir (qits-1818): the node's root counters in
 * an LXC and on a bare host, no tree at all, the kernel's vmstat and meminfo (qits-2362), a
 * lease's cgroup under either docker cgroup driver and by the fallback search, the coarse peak,
 * and the last sample an exited lease keeps.
 */
class MemorySamplerTest {

  private static final String ID1 = "aaaa1111bbbb2222cccc3333dddd4444eeee5555ffff6666aaaa7777bbbb8888";
  private static final String ID2 = "1234123412341234123412341234123412341234123412341234123412341234";
  private static final long MIB = 1L << 20;

  @TempDir Path tmp;

  private Path root;
  private Path vmstat;

  @BeforeEach
  void tree() throws IOException {
    root = Files.createDirectories(tmp.resolve("host-cgroup"));
    vmstat = tmp.resolve("vmstat");
    Files.writeString(vmstat, "nr_free_pages 12345\noom_kill 297\nnr_foo 1\n");
  }

  // ---- the reader --------------------------------------------------------------------------------

  @Test
  void theReaderReadsTheCountersPeakAndLimitAndAnswersNullForAnythingElse() throws IOException {
    Path dir = Files.createDirectories(tmp.resolve("lease"));
    CgroupMemory memory = new CgroupMemory(dir);
    assertNull(memory.events());
    assertNull(memory.peakBytes());
    assertNull(memory.maxBytes());

    events(dir, 3, 2);
    Files.writeString(dir.resolve("memory.peak"), "4294967296\n");
    Files.writeString(dir.resolve("memory.max"), "max\n");
    assertEquals(new CgroupMemory.Events(3L, 2L), memory.events());
    assertEquals(4L << 30, memory.peakBytes());
    assertNull(memory.maxBytes(), "no limit is no number");

    Files.writeString(dir.resolve("memory.max"), "8589934592\n");
    Files.writeString(dir.resolve("memory.peak"), "garbage\n");
    Files.writeString(dir.resolve("memory.events"), "low 0\nhigh 0\n");
    assertEquals(8L << 30, memory.maxBytes());
    assertNull(memory.peakBytes());
    assertEquals(new CgroupMemory.Events(null, null), memory.events());

    assertEquals(297L, CgroupMemory.vmstatOomKills(vmstat));
    assertNull(CgroupMemory.vmstatOomKills(tmp.resolve("no-vmstat")));
    assertEquals(
        5L, CgroupMemory.counter("oom 1\noom_kill 5\noom_group_kill 0\n", "oom_kill"), "not oom");

    // qits-2362: MemTotal is in kB, converted to bytes, from a /proc/meminfo-shaped file.
    Path meminfo = tmp.resolve("meminfo");
    Files.writeString(
        meminfo,
        "MemTotal:       16369608 kB\nMemFree:         1234567 kB\nMemAvailable:    9876543 kB\n"
            + "SwapTotal:       2097148 kB\nSwapFree:         524287 kB\n");
    assertEquals(16369608L * 1024, CgroupMemory.memTotalBytes(meminfo));
    assertNull(CgroupMemory.memTotalBytes(tmp.resolve("no-meminfo")), "unreadable is null");
    assertNull(
        CgroupMemory.memTotalBytes(Files.writeString(tmp.resolve("no-total"), "MemFree: 1 kB\n")),
        "absent is null");

    // qits-2844: MemAvailable, SwapTotal and SwapFree are read the same way, out of the same file.
    assertEquals(9876543L * 1024, CgroupMemory.memAvailableBytes(meminfo));
    assertEquals(2097148L * 1024, CgroupMemory.swapTotalBytes(meminfo));
    assertEquals(524287L * 1024, CgroupMemory.swapFreeBytes(meminfo));
    assertNull(CgroupMemory.memAvailableBytes(tmp.resolve("no-meminfo")), "unreadable is null");
    assertNull(CgroupMemory.swapTotalBytes(tmp.resolve("no-meminfo")), "unreadable is null");
    assertNull(CgroupMemory.swapFreeBytes(tmp.resolve("no-meminfo")), "unreadable is null");
    assertNull(
        CgroupMemory.memAvailableBytes(
            Files.writeString(tmp.resolve("no-avail"), "MemFree: 1 kB\n")),
        "absent is null");
    // SwapTotal of 0 (no swap configured) is a real answer, not an absence.
    Path noSwap = tmp.resolve("no-swap-meminfo");
    Files.writeString(noSwap, "MemTotal: 1 kB\nSwapTotal:       0 kB\nSwapFree:        0 kB\n");
    assertEquals(0L, CgroupMemory.swapTotalBytes(noSwap));
    assertEquals(0L, CgroupMemory.swapFreeBytes(noSwap));

    // qits-2844: the full line's avg300= out of a /proc/pressure/memory-shaped file.
    Path pressure = tmp.resolve("pressure-memory");
    Files.writeString(
        pressure,
        "some avg10=0.00 avg60=0.00 avg300=0.00 total=0\n"
            + "full avg10=1.23 avg60=4.56 avg300=7.89 total=12345\n");
    assertEquals(7.89, CgroupMemory.pressureFullAvg300(pressure));
    assertNull(CgroupMemory.pressureFullAvg300(tmp.resolve("no-pressure")), "unreadable is null");
    for (String none : List.of("NaN", "Infinity", "-1.0")) {
      assertNull(
          CgroupMemory.pressure(
              Files.writeString(tmp.resolve("pressure-none"), "full avg60=" + none + " total=0\n"),
              "full",
              "avg60"),
          none);
    }
    assertNull(
        CgroupMemory.pressureFullAvg300(
            Files.writeString(tmp.resolve("no-full"), "some avg10=0.00 avg300=0.00 total=0\n")),
        "missing the full line is null");
    assertNull(
        CgroupMemory.pressureFullAvg300(
            Files.writeString(tmp.resolve("garbled-full"), "full avg10=1.23 avg300=garbage\n")),
        "a malformed avg300 is null");
  }

  // ---- the node ----------------------------------------------------------------------------------

  @Test
  void anLxcsRootCarriesTheNodeCounterAndItsLimit() throws IOException {
    events(root, 9, 292);
    Files.writeString(root.resolve("memory.max"), "34359738368\n");
    Files.writeString(tmp.resolve("meminfo"), "MemTotal:       16777216 kB\n");
    MemorySampler sampler = sampler();
    sampler.sample(List.of());
    assertEquals(new NodeMemory(292L, 297L, 32L << 30, 16777216L * 1024, null), sampler.node());
  }

  @Test
  void aBareHostsRootHasNoMemoryEventsAndOnlyTheKernelsCountAndTheTotalAreLeft() throws IOException {
    MemorySampler sampler = sampler();
    sampler.sample(List.of());
    assertEquals(new NodeMemory(null, 297L, null, null, null), sampler.node(), "meminfo not readable yet");

    // qits-2362: a bare host's root cgroup has no memory.max at all, so MemTotal is what is left
    // to size the node by.
    Files.writeString(tmp.resolve("meminfo"), "MemTotal:       8388608 kB\n");
    sampler.sample(List.of());
    assertEquals(new NodeMemory(null, 297L, null, 8388608L * 1024, null), sampler.node());
  }

  @Test
  void theNodesAvailableMemorySwapAndPressureRideBesideTheRest() throws IOException {
    // qits-2844: read out of the same meminfo and a sibling PSI file, null the same way as the
    // rest when unreadable.
    events(root, 9, 292);
    Files.writeString(root.resolve("memory.max"), "34359738368\n");
    Files.writeString(
        tmp.resolve("meminfo"),
        "MemTotal:       16777216 kB\nMemAvailable:    8388608 kB\nSwapTotal:       2097152 kB\n"
            + "SwapFree:         524288 kB\n");
    Path pressureDir = Files.createDirectories(tmp.resolve("pressure"));
    Files.writeString(
        pressureDir.resolve("memory"),
        "some avg10=0.00 avg60=0.00 avg300=0.00 total=0\n"
            + "full avg10=2.50 avg60=3.75 avg300=5.25 total=999\n");
    MemorySampler sampler = sampler();
    sampler.sample(List.of());
    assertEquals(
        new NodeMemory(
            292L,
            297L,
            32L << 30,
            16777216L * 1024,
            null,
            null,
            8388608L * 1024,
            2097152L * 1024,
            524288L * 1024,
            5.25),
        sampler.node());
  }

  @Test
  void aNodeWithoutMeminfoOrPressureLeavesTheNewFieldsNull() throws IOException {
    events(root, 9, 292);
    MemorySampler sampler = sampler();
    sampler.sample(List.of());
    NodeMemory node = sampler.node();
    assertNull(node.memoryAvailableBytes());
    assertNull(node.swapTotalBytes());
    assertNull(node.swapFreeBytes());
    assertNull(node.memoryPressureFullAvg300());
  }

  @Test
  void noTreeAtAllIsNullForEveryCgroupFactNeverAnException() {
    MemorySampler sampler =
        new MemorySampler(new CgroupSettings(tmp.resolve("not-bound"), vmstat));
    sampler.sample(List.of(running("l1", ID1)));
    assertEquals(new NodeMemory(null, 297L, null, null, null), sampler.node());
    assertEquals(MemorySampler.LeaseMemory.NONE, sampler.lease("l1"));
    assertNull(sampler.resolve(ID1));

    MemorySampler nothing =
        new MemorySampler(new CgroupSettings(tmp.resolve("not-bound"), tmp.resolve("no-vmstat")));
    nothing.sample(List.of());
    assertNull(nothing.node(), "nothing read is no node, not a node of nulls");
  }

  @Test
  void theBuildersCapIsReportedWhetherOrNotAnythingElseIsRead() throws IOException {
    // qits-2503: configuration, not a reading — so a node that reads nothing else still reports.
    MemorySampler nothingElse =
        new MemorySampler(
            new CgroupSettings(tmp.resolve("not-bound"), tmp.resolve("no-vmstat")), 6L << 30);
    nothingElse.sample(List.of());
    assertEquals(new NodeMemory(null, null, null, null, 6L << 30), nothingElse.node());

    events(root, 9, 292);
    Files.writeString(tmp.resolve("meminfo"), "MemTotal:       16777216 kB\n");
    MemorySampler sampler =
        new MemorySampler(
            new CgroupSettings(root, vmstat), BuildkitSettings.DEFAULTS.budget(null).memoryBytes());
    sampler.sample(List.of());
    assertEquals(new NodeMemory(292L, 297L, null, 16777216L * 1024, 8L << 30), sampler.node());
  }

  @Test
  void theBuilderGatesWidthIsReportedBesideItsCap() throws IOException {
    // qits-2568: the width placement caps the image-building leases by, configuration too.
    MemorySampler nothingElse =
        new MemorySampler(
            new CgroupSettings(tmp.resolve("not-bound"), tmp.resolve("no-vmstat")), null, 1);
    nothingElse.sample(List.of());
    assertEquals(new NodeMemory(null, null, null, null, null, 1), nothingElse.node());

    BuildkitSettings four =
        new BuildkitSettings(BuildkitSettings.DEFAULT_IMAGE, null, 4, List.of(), List.of());
    MemorySampler sampler =
        new MemorySampler(
            new CgroupSettings(tmp.resolve("not-bound"), tmp.resolve("no-vmstat")),
            four.budget(null).memoryBytes(),
            four.budget(null).width());
    sampler.sample(List.of());
    assertEquals(new NodeMemory(null, null, null, null, 32L << 30, 4), sampler.node());
  }

  // ---- finding a lease's cgroup ------------------------------------------------------------------

  @Test
  void theSystemdDriversScopeIsTheLeasesCgroup() throws IOException {
    Path scope = Files.createDirectories(root.resolve("system.slice/docker-" + ID1 + ".scope"));
    events(scope, 1, 1);
    Files.writeString(scope.resolve("memory.peak"), String.valueOf(512 * MIB));
    MemorySampler sampler = sampler();
    sampler.driver("systemd");
    sampler.sample(List.of(running("l1", ID1)));
    assertEquals(scope, sampler.resolve(ID1));
    assertEquals(new MemorySampler.LeaseMemory(1L, 1L, 512 * MIB), sampler.lease("l1"));
  }

  @Test
  void theCgroupfsDriversDirectoryIsTheLeasesCgroup() throws IOException {
    Path dir = Files.createDirectories(root.resolve("docker/" + ID1));
    events(dir, 0, 0);
    MemorySampler sampler = sampler();
    sampler.driver("cgroupfs");
    sampler.sample(List.of(running("l1", ID1)));
    assertEquals(dir, sampler.resolve(ID1));
    assertEquals(new MemorySampler.LeaseMemory(0L, 0L, null), sampler.lease("l1"));
  }

  @Test
  void aCgroupElsewhereIsFoundByTheBoundedSearchAndNothingDeeper() throws IOException {
    Path nested = Files.createDirectories(root.resolve("lxc.payload/docker.slice/docker-" + ID1 + ".scope"));
    Files.createDirectories(root.resolve("a/b/c/docker-" + ID2 + ".scope"));
    MemorySampler sampler = sampler();
    sampler.driver("systemd");
    assertEquals(nested, sampler.resolve(ID1));
    assertNull(sampler.resolve(ID2), "four levels down is past the search");
    assertNull(sampler.resolve("../" + ID1));
    assertNull(sampler.resolve(""));
  }

  // ---- the churn rule ----------------------------------------------------------------------------

  @Test
  void thePeakMovesOnlyBy64MiBButEveryOomCounterChangeIsReported() throws IOException {
    Path scope = Files.createDirectories(root.resolve("system.slice/docker-" + ID1 + ".scope"));
    events(scope, 0, 0);
    peak(scope, 100 * MIB);
    MemorySampler sampler = sampler();
    sampler.sample(List.of(running("l1", ID1)));
    assertEquals(new MemorySampler.LeaseMemory(0L, 0L, 100 * MIB), sampler.lease("l1"));

    peak(scope, 163 * MIB);
    sampler.sample(List.of(running("l1", ID1)));
    assertEquals(100 * MIB, sampler.lease("l1").memoryPeakBytes(), "63 MiB more is no news");

    peak(scope, 164 * MIB);
    sampler.sample(List.of(running("l1", ID1)));
    assertEquals(164 * MIB, sampler.lease("l1").memoryPeakBytes(), "64 MiB more is");

    peak(scope, 200 * MIB);
    events(scope, 0, 1);
    sampler.sample(List.of(running("l1", ID1)));
    assertEquals(new MemorySampler.LeaseMemory(1L, 0L, 164 * MIB), sampler.lease("l1"));

    assertEquals(null, MemorySampler.coarse(null, null));
    assertEquals(5L, MemorySampler.coarse(5L, null));
  }

  // ---- an exited lease ---------------------------------------------------------------------------

  @Test
  void anExitedLeaseKeepsItsLastSampleUntilItIsRecreatedOrGone() throws IOException {
    Path scope = Files.createDirectories(root.resolve("system.slice/docker-" + ID1 + ".scope"));
    events(scope, 1, 2);
    peak(scope, 4096 * MIB);
    MemorySampler sampler = sampler();
    sampler.sample(List.of(running("l1", ID1)));

    // The container exits: its cgroup goes with it, and the last sample stays.
    for (String f : List.of("memory.events", "memory.peak")) {
      Files.delete(scope.resolve(f));
    }
    Files.delete(scope);
    sampler.sample(List.of(exited("l1", ID1)));
    MemorySampler.LeaseMemory last = new MemorySampler.LeaseMemory(2L, 1L, 4096 * MIB);
    assertEquals(last, sampler.lease("l1"));
    sampler.sample(List.of(running("l1", ID1)));
    assertEquals(last, sampler.lease("l1"), "listed running but its cgroup is gone: kept");

    // Recreated under another id: a new container starts from nothing.
    sampler.sample(List.of(exited("l1", ID2)));
    assertEquals(MemorySampler.LeaseMemory.NONE, sampler.lease("l1"));

    // Gone from docker's listing: forgotten.
    Path again = Files.createDirectories(root.resolve("system.slice/docker-" + ID2 + ".scope"));
    events(again, 0, 0);
    sampler.sample(List.of(running("l1", ID2)));
    assertEquals(new MemorySampler.LeaseMemory(0L, 0L, null), sampler.lease("l1"));
    sampler.sample(List.of());
    assertEquals(MemorySampler.LeaseMemory.NONE, sampler.lease("l1"));
  }

  // ---- kills inside a lease (qits-3739) ---------------------------------------------------------

  @Test
  void aChildProcessKilledInsideARunningLeaseCountsInItsOomKills() throws IOException {
    Path scope = Files.createDirectories(root.resolve("system.slice/docker-" + ID1 + ".scope"));
    events(scope, 0, 0);
    MemorySampler sampler = sampler();
    sampler.sample(List.of(running("l1", ID1)));
    assertEquals(0L, sampler.lease("l1").oomKills());

    // A maven fork inside the container is killed at the lease's limit; its main process lives on,
    // so docker's State.OOMKilled never says so — the cgroup's oom_kill does.
    events(scope, 1, 1);
    sampler.sample(List.of(running("l1", ID1)));
    assertEquals(new MemorySampler.LeaseMemory(1L, 1L, null), sampler.lease("l1"));
  }

  @Test
  void aMainProcessKillTheLookCaughtIsCountedOnceWhenTheLeaseExits() throws IOException {
    Path scope = Files.createDirectories(root.resolve("system.slice/docker-" + ID1 + ".scope"));
    events(scope, 0, 0);
    MemorySampler sampler = sampler();
    sampler.sample(List.of(running("l1", ID1)));
    events(scope, 1, 1);
    sampler.sample(List.of(running("l1", ID1)));

    Files.delete(scope.resolve("memory.events"));
    Files.delete(scope);
    // exited(...) carries docker's OOMKilled true: the same kill, never a second one.
    sampler.sample(List.of(exited("l1", ID1)));
    sampler.sample(List.of(exited("l1", ID1)));
    assertEquals(1L, sampler.lease("l1").oomKills());
  }

  // ---- a lease killed whole (qits-4051) -----------------------------------------------------------

  @Test
  void aLeaseWhoseCgroupVanishedWhileListedRunningHoldsTheNodesKillsForItsExitedReport()
      throws IOException {
    events(root, 0, 131);
    Path scope = Files.createDirectories(root.resolve("system.slice/docker-" + ID1 + ".scope"));
    events(scope, 0, 0);
    MemorySampler sampler = sampler();
    sampler.sample(List.of(running("l1", ID1)));
    assertEquals(131L, sampler.node().nodeOomKills());
    assertEquals(297L, sampler.node().kernelOomKills());

    // Every process of the container is killed at its limit; systemd removes the empty scope
    // before docker reports the container gone, so this look lists it running with no cgroup while
    // the kernel already counts eleven kills.
    events(root, 0, 142);
    Files.writeString(vmstat, "oom_kill 308\n");
    Files.writeString(tmp.resolve("meminfo"), "MemTotal:       8388608 kB\n");
    Files.delete(scope.resolve("memory.events"));
    Files.delete(scope);
    sampler.sample(List.of(running("l1", ID1)));
    assertEquals(131L, sampler.node().nodeOomKills(), "held: no lease could carry the rise");
    assertEquals(297L, sampler.node().kernelOomKills(), "held: no lease could carry the rise");
    assertEquals(8388608L * 1024, sampler.node().memoryTotalBytes(), "the rest is fresh");
    assertEquals(0L, sampler.lease("l1").oomKills());

    // The next look lists it exited with docker's OOMKilled: the rise travels with that report.
    sampler.sample(List.of(exited("l1", ID1)));
    assertEquals(142L, sampler.node().nodeOomKills());
    assertEquals(308L, sampler.node().kernelOomKills());
  }

  @Test
  void aVanishedCgroupHoldsTheKillsBackOnlyForABoundedNumberOfLooks() throws IOException {
    Path scope = Files.createDirectories(root.resolve("system.slice/docker-" + ID1 + ".scope"));
    events(scope, 0, 0);
    MemorySampler sampler = sampler();
    sampler.sample(List.of(running("l1", ID1)));

    Files.writeString(vmstat, "oom_kill 300\n");
    Files.delete(scope.resolve("memory.events"));
    Files.delete(scope);
    for (int look = 1; look <= MemorySampler.HOLD_LOOKS; look++) {
      sampler.sample(List.of(running("l1", ID1)));
      assertEquals(297L, sampler.node().kernelOomKills(), "look " + look + " holds");
    }
    sampler.sample(List.of(running("l1", ID1)));
    assertEquals(300L, sampler.node().kernelOomKills(), "a docker that never says exited is let go");
  }

  @Test
  void aLeaseWhoseCgroupWasNeverFoundHoldsNothingBack() throws IOException {
    MemorySampler sampler = sampler();
    sampler.sample(List.of(running("l1", ID1)));
    Files.writeString(vmstat, "oom_kill 300\n");
    sampler.sample(List.of(running("l1", ID1)));
    assertEquals(300L, sampler.node().kernelOomKills());
  }

  @Test
  void aLeaseStillReadableHoldsNothingBack() throws IOException {
    Path scope = Files.createDirectories(root.resolve("system.slice/docker-" + ID1 + ".scope"));
    events(scope, 0, 0);
    MemorySampler sampler = sampler();
    sampler.sample(List.of(running("l1", ID1)));
    events(scope, 1, 1);
    Files.writeString(vmstat, "oom_kill 298\n");
    sampler.sample(List.of(running("l1", ID1)));
    assertEquals(298L, sampler.node().kernelOomKills(), "the lease's rise rides beside it");
    assertEquals(1L, sampler.lease("l1").oomKills());
  }

  @Test
  void aContainerIdNamesItsLeaseWhileTheLastLookListedIt() throws IOException {
    MemorySampler sampler = sampler();
    assertEquals(Optional.empty(), sampler.leaseOfContainer(ID1));
    sampler.sample(List.of(running("l1", ID1), exited("l2", ID2)));
    assertEquals(Optional.of("l1"), sampler.leaseOfContainer(ID1));
    assertEquals(Optional.of("l2"), sampler.leaseOfContainer(ID2), "an exited one too");
    assertEquals(Optional.empty(), sampler.leaseOfContainer(null));
    sampler.sample(List.of(exited("l2", ID2)));
    assertEquals(Optional.empty(), sampler.leaseOfContainer(ID1), "no longer listed: forgotten");
  }

  // ---- kills inside a lease's image build (qits-3739) --------------------------------------------

  private static final String BUILDER =
      "9b1d2c3e4f5a6b7c8d9e0f1a2b3c4d5e6f7a8b9c0d1e2f3a4b5c6d7e8f9a0b1c";
  private static final String ID3 = "5678567856785678567856785678567856785678567856785678567856785678";

  /** The builder's scope with a RUN step's cgroup below it, as buildkitd's runc worker makes it. */
  private Path builderScope(long oomKill) throws IOException {
    Path scope = Files.createDirectories(root.resolve("system.slice/docker-" + BUILDER + ".scope"));
    Files.createDirectories(scope.resolve("buildkit/k3x0m2q9v8b7n6c5z4l1p0o9i"));
    events(scope, oomKill, oomKill);
    return scope;
  }

  private MemorySampler builderSampler(String... ids) {
    MemorySampler sampler = sampler();
    sampler.driver("systemd");
    java.util.Iterator<String> answers = List.of(ids).iterator();
    sampler.builder(() -> answers.hasNext() ? answers.next() : BUILDER);
    return sampler;
  }

  @Test
  void aKillInTheBuilderWhileAnImageBuildRunsIsThatLeasesEvenOnceItHasExited()
      throws IOException {
    Path builder = builderScope(0);
    events(Files.createDirectories(root.resolve("system.slice/docker-" + ID1 + ".scope")), 0, 0);
    events(Files.createDirectories(root.resolve("system.slice/docker-" + ID2 + ".scope")), 0, 0);
    MemorySampler sampler = builderSampler();
    sampler.sample(List.of(seen("build", ID1, "running", "IMAGE_BUILD"), seen("ws", ID2, "running", "WORKSPACE")));
    assertEquals(0L, sampler.lease("build").oomKills());

    // native-image is killed in its RUN step's cgroup, below the builder's; the build fails and the
    // lease's buildctl exits before the next look.
    events(builder, 1, 1);
    Files.delete(root.resolve("system.slice/docker-" + ID1 + ".scope/memory.events"));
    Files.delete(root.resolve("system.slice/docker-" + ID1 + ".scope"));
    sampler.sample(List.of(seen("build", ID1, "exited", "IMAGE_BUILD"), seen("ws", ID2, "running", "WORKSPACE")));

    assertEquals(1L, sampler.lease("build").oomKills());
    assertEquals(0L, sampler.lease("ws").oomKills(), "a workspace sends nothing to the builder");
    sampler.sample(List.of(seen("build", ID1, "exited", "IMAGE_BUILD"), seen("ws", ID2, "running", "WORKSPACE")));
    assertEquals(1L, sampler.lease("build").oomKills(), "counted once");
  }

  @Test
  void aBuilderKillAddsToTheLeasesOwnAndConcurrentBuildsEachGetIt() throws IOException {
    Path builder = builderScope(0);
    Path own = Files.createDirectories(root.resolve("system.slice/docker-" + ID1 + ".scope"));
    events(own, 0, 0);
    MemorySampler sampler = builderSampler();
    List<LeaseContainers.Seen> both =
        List.of(
            seen("a", ID1, "running", "IMAGE_BUILD"),
            seen("b", ID2, "running", "IMAGE_BUILD"),
            seen("ws", ID3, "running", "WORKSPACE"));
    sampler.sample(both);

    events(own, 1, 1); // a fork in a's own container, at its own limit (criterion 2's path)
    events(builder, 2, 2);
    sampler.sample(both);

    assertEquals(3L, sampler.lease("a").oomKills());
    assertEquals(1L, sampler.lease("a").oomEvents(), "its own limit only");
    assertEquals(2L, sampler.lease("b").oomKills());
    assertEquals(null, sampler.lease("ws").oomKills());
    assertEquals(List.of("a", "b"), sampler.leasesOfContainer(BUILDER));
    assertEquals(List.of("a"), sampler.leasesOfContainer(ID1));
    assertEquals(List.of(), sampler.leasesOfContainer(ID3.replace('5', 'f')));
  }

  @Test
  void aBuilderKillWithNoBuildInItIsNobodysAndTheBaselineDoesNotLinger() throws IOException {
    Path builder = builderScope(4);
    MemorySampler sampler = builderSampler();
    sampler.sample(List.of(seen("a", ID1, "running", "IMAGE_BUILD")));
    sampler.sample(List.of());
    assertEquals(List.of(), sampler.leasesOfContainer(BUILDER));

    events(builder, 5, 5); // a kill while no build ran
    sampler.sample(List.of(seen("b", ID2, "running", "IMAGE_BUILD")));
    assertEquals(null, sampler.lease("b").oomKills());
    sampler.sample(List.of(seen("b", ID2, "running", "IMAGE_BUILD")));
    assertEquals(null, sampler.lease("b").oomKills());
  }

  @Test
  void aReplacedBuildersKillsCountFromNothing() throws IOException {
    builderScope(7);
    MemorySampler sampler = builderSampler(BUILDER, ID3);
    sampler.sample(List.of(seen("a", ID1, "running", "IMAGE_BUILD")));
    Files.delete(root.resolve("system.slice/docker-" + BUILDER + ".scope/memory.events"));
    Files.delete(root.resolve("system.slice/docker-" + BUILDER + ".scope/buildkit/k3x0m2q9v8b7n6c5z4l1p0o9i"));
    Files.delete(root.resolve("system.slice/docker-" + BUILDER + ".scope/buildkit"));
    Files.delete(root.resolve("system.slice/docker-" + BUILDER + ".scope"));
    events(Files.createDirectories(root.resolve("system.slice/docker-" + ID3 + ".scope")), 1, 1);

    sampler.sample(List.of(seen("a", ID1, "running", "IMAGE_BUILD")));

    assertEquals(1L, sampler.lease("a").oomKills());
    assertEquals(List.of("a"), sampler.leasesOfContainer(ID3));
  }

  @Test
  void onlyImageBuildDialsTheBuilder() {
    assertTrue(MemorySampler.dialsBuilder("IMAGE_BUILD"));
    for (String other : List.of("WORKSPACE", "DESK", "AGENT", "RELEASE", "CI", "NOPE")) {
      assertFalse(MemorySampler.dialsBuilder(other), other);
    }
    assertFalse(MemorySampler.dialsBuilder(null));
  }

  // ---- the inspect -------------------------------------------------------------------------------

  @Test
  void theInspectReadsDockersOomKilledAndNullWhenItSaysNothing() {
    assertEquals(
        Boolean.TRUE,
        LeaseContainers.parse(ID1 + "|exited|137|l1|CI|h|m|true").orElseThrow().oomKilled());
    assertEquals(
        Boolean.FALSE,
        LeaseContainers.parse(ID1 + "|exited|0|l1|CI|h|m|false").orElseThrow().oomKilled());
    assertNull(LeaseContainers.parse(ID1 + "|exited|0|l1|CI|h|m").orElseThrow().oomKilled());
    assertNull(
        LeaseContainers.parse(ID1 + "|exited|0|l1|CI|h|m|<no value>").orElseThrow().oomKilled());
  }

  // ---- the settings ------------------------------------------------------------------------------

  @Test
  void theSettingsDefaultToTheBoundTreeAndTheKernelsVmstat() {
    var identity = SystemRunnerIdentity.IDENTITY;
    assertEquals(CgroupSettings.DEFAULTS, CgroupSettings.parse(identity, k -> null));
    assertEquals(CgroupSettings.DEFAULTS, CgroupSettings.parse(identity, k -> " "));
    assertEquals(Path.of("/qits/host-cgroup"), CgroupSettings.DEFAULTS.hostCgroup());
    assertEquals(
        new CgroupSettings(
            Path.of("/elsewhere"),
            Path.of("/tmp/vmstat"),
            Path.of("/sys/devices/system/cpu/online")),
        CgroupSettings.parse(
            identity,
            k ->
                switch (k) {
                  case "QITS_SYSTEM_RUNNER_HOST_CGROUP" -> "/elsewhere";
                  case "QITS_SYSTEM_RUNNER_VMSTAT" -> "/tmp/vmstat";
                  default -> null;
                }));
    // qits-2362: meminfo has no env var of its own — it is vmstat's sibling.
    assertEquals(Path.of("/proc/meminfo"), CgroupSettings.DEFAULTS.meminfo());
    assertEquals(
        Path.of("/tmp/meminfo"),
        new CgroupSettings(Path.of("/elsewhere"), Path.of("/tmp/vmstat")).meminfo());
    // qits-2844: likewise pressure/memory, below vmstat's own directory.
    assertEquals(Path.of("/proc/pressure/memory"), CgroupSettings.DEFAULTS.pressureMemory());
    assertEquals(
        Path.of("/tmp/pressure/memory"),
        new CgroupSettings(Path.of("/elsewhere"), Path.of("/tmp/vmstat")).pressureMemory());
    // qits-3958: loadavg is vmstat's sibling too; the CPU list has a fixed path of its own.
    assertEquals(Path.of("/proc/loadavg"), CgroupSettings.DEFAULTS.loadavg());
    assertEquals(
        Path.of("/tmp/loadavg"),
        new CgroupSettings(Path.of("/elsewhere"), Path.of("/tmp/vmstat")).loadavg());
    assertEquals(
        Path.of("/sys/devices/system/cpu/online"), CgroupSettings.DEFAULTS.cpuOnline());
  }

  // ---- CPU count and load (qits-3958) -------------------------------------------------------------

  @Test
  void theOnlineListIsCountedRangeByRange() {
    assertEquals(24, CgroupMemory.onlineCpus("0-23\n"));
    assertEquals(8, CgroupMemory.onlineCpus("0-3,8-11\n"));
    assertEquals(1, CgroupMemory.onlineCpus("0\n"));
    assertEquals(5, CgroupMemory.onlineCpus("0,2,4-6"));
    assertNull(CgroupMemory.onlineCpus(""));
    assertNull(CgroupMemory.onlineCpus("garbage"));
    assertNull(CgroupMemory.onlineCpus("3-1"));
    assertNull(CgroupMemory.onlineCpus("0-1-2"));
    assertNull(CgroupMemory.onlineCpus(tmp.resolve("no-online")), "unreadable is null");
  }

  @Test
  void theCpuCountFallsBackToTheJvmsAndIsNullWhenNeitherAnswers() throws IOException {
    Path online = Files.writeString(tmp.resolve("online"), "0-3,8-11\n");
    assertEquals(8, MemorySampler.cpuCount(online, () -> 2));
    assertEquals(2, MemorySampler.cpuCount(tmp.resolve("no-online"), () -> 2));
    assertNull(MemorySampler.cpuCount(tmp.resolve("no-online"), () -> 0));
    assertNull(MemorySampler.cpuCount(null, () -> 2), "settings that read no CPU count");
  }

  @Test
  void theLoadIsLoadavgsFirstField() throws IOException {
    Path loadavg = Files.writeString(tmp.resolve("loadavg"), "3.47 2.10 1.05 2/1234 56789\n");
    assertEquals(3.47, CgroupMemory.load1(loadavg));
    assertNull(CgroupMemory.load1(tmp.resolve("no-loadavg")), "unreadable is null");
    assertNull(CgroupMemory.load1(Files.writeString(tmp.resolve("bad"), "x 1 2\n")));
    assertNull(CgroupMemory.load1(Files.writeString(tmp.resolve("empty"), "")));
  }

  @Test
  void theReportedLoadIsRoundedAndMovesOnlyByHalfALoadOrMore() {
    assertEquals(3.5, MemorySampler.coarseLoad(null, 3.47), "the first is rounded to one decimal");
    assertEquals(3.5, MemorySampler.coarseLoad(3.5, 3.9), "0.4 up is no move");
    assertEquals(3.5, MemorySampler.coarseLoad(3.5, 3.01), "0.49 down is no move");
    assertEquals(4.0, MemorySampler.coarseLoad(3.5, 4.0), "0.5 up moves");
    assertEquals(2.9, MemorySampler.coarseLoad(3.5, 2.94), "so does 0.56 down");
    assertNull(MemorySampler.coarseLoad(3.5, null), "nothing read is no load");
  }

  @Test
  void theNodeReportsItsCpusAndACoarseLoad() throws IOException {
    Path online = Files.writeString(tmp.resolve("online"), "0-23\n");
    Path loadavg = Files.writeString(tmp.resolve("loadavg"), "1.23 0.50 0.25 1/100 42\n");
    MemorySampler sampler =
        new MemorySampler(
            new CgroupSettings(tmp.resolve("not-bound"), tmp.resolve("no-vmstat"), online));
    sampler.sample(List.of());
    assertEquals(
        new NodeMemory(null, null, null, null, null, null, null, null, null, null, 24, 1.2),
        sampler.node());

    Files.writeString(loadavg, "1.60 0.50 0.25 1/100 42\n");
    sampler.sample(List.of());
    assertEquals(1.2, sampler.node().cpuLoad1(), "0.4 more is not worth a frame");

    Files.writeString(loadavg, "1.74 0.50 0.25 1/100 42\n");
    sampler.sample(List.of());
    assertEquals(1.7, sampler.node().cpuLoad1());
  }

  // ---- pressure (qits-4386) ----------------------------------------------------------------------

  private static String psi(String some10, String full60) {
    return "some avg10=" + some10 + " avg60=7.20 avg300=9.29 total=1\n"
        + "full avg10=0.55 avg60=" + full60 + " avg300=5.90 total=2\n";
  }

  @Test
  void thePressuresAreTheNodesOwnElseTheHostsAndNoneWhereTheKernelHasNone() throws IOException {
    Path proc = Files.createDirectories(tmp.resolve("proc"));
    Path node = Files.createDirectories(tmp.resolve("node"));
    MemorySampler sampler = new MemorySampler(new CgroupSettings(node, proc.resolve("vmstat")));
    sampler.sample(List.of());
    assertNull(sampler.node(), "no pressure, no figure");

    Path host = Files.createDirectories(proc.resolve("pressure"));
    Files.writeString(host.resolve("cpu"), psi("12.34", "0.00"));
    Files.writeString(host.resolve("io"), psi("1.00", "37.04"));
    sampler.sample(List.of());
    assertEquals(12.3, sampler.node().cpuPressureSomeAvg10());
    assertEquals(37.0, sampler.node().ioPressureFullAvg60());

    // the node's own cgroup: the host's file counts disks this node does not use
    Files.writeString(node.resolve("cpu.pressure"), psi("40.00", "0.00"));
    Files.writeString(node.resolve("io.pressure"), psi("1.00", "4.40"));
    sampler.sample(List.of());
    assertEquals(40.0, sampler.node().cpuPressureSomeAvg10());
    assertEquals(4.4, sampler.node().ioPressureFullAvg60());

    Files.writeString(node.resolve("io.pressure"), psi("1.00", "9.30"));
    sampler.sample(List.of());
    assertEquals(4.4, sampler.node().ioPressureFullAvg60(), "4.9 more is not worth a frame");
    Files.writeString(node.resolve("io.pressure"), psi("1.00", "x"));
    Files.delete(host.resolve("io"));
    sampler.sample(List.of());
    assertNull(sampler.node().ioPressureFullAvg60(), "malformed is none");
  }

  // ---- helpers -----------------------------------------------------------------------------------

  private MemorySampler sampler() {
    return new MemorySampler(new CgroupSettings(root, vmstat));
  }

  private static void events(Path dir, long oom, long oomKill) throws IOException {
    Files.writeString(
        dir.resolve("memory.events"),
        "low 0\nhigh 0\nmax 4\noom " + oom + "\noom_kill " + oomKill + "\noom_group_kill 0\n");
  }

  private static void peak(Path dir, long bytes) throws IOException {
    Files.writeString(dir.resolve("memory.peak"), bytes + "\n");
  }

  private static LeaseContainers.Seen running(String leaseId, String id) {
    return new LeaseContainers.Seen(id, leaseId, "running", 0, "IMAGE_BUILD", "h", null, null);
  }

  private static LeaseContainers.Seen seen(String leaseId, String id, String status, String type) {
    return new LeaseContainers.Seen(
        id, leaseId, status, "exited".equals(status) ? 1 : 0, type, "h", null, false);
  }

  private static LeaseContainers.Seen exited(String leaseId, String id) {
    return new LeaseContainers.Seen(id, leaseId, "exited", 137, "IMAGE_BUILD", "h", null, true);
  }
}
