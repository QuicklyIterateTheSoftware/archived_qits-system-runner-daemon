package eu.wohlben.qits.systemrunner;

import eu.wohlben.qits.systemrunner.protocol.NodeMemory;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import eu.wohlben.qits.systemrunner.protocol.SlotType;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

/**
 * The node's and every lease container's memory facts, sampled before each {@code inventory} is
 * built (qits-1818) — so on the 15 s look as well as at the {@code Ack} and around a convergence —
 * out of the node's cgroup tree the runner container sees read-only ({@link CgroupSettings}).
 *
 * <p><b>Where a lease's cgroup is.</b> Docker's cgroup driver says it: {@code
 * system.slice/docker-<fullId>.scope} under {@code systemd}, {@code docker/<fullId>} under {@code
 * cgroupfs}. When the driver is unknown, or the directory is not where it says, the tree is searched
 * at most {@value #SEARCH_DEPTH} levels deep for a directory whose name holds the full container
 * id. The answer is kept per lease while it is still there.
 *
 * <p><b>A stopped lease keeps its last sample.</b> Its cgroup goes with its container's processes,
 * so the {@code EXITED} report carries what was read while it ran — the OOM kill that ended it
 * included, when the look caught it. A lease whose container was recreated (another id) starts
 * again from nothing; a lease docker no longer lists is forgotten.
 *
 * <p><b>The peak is coarse on purpose.</b> {@code memory.peak} grows by the page, and an inventory
 * is sent on every change: the reported peak moves only when the read one exceeds it by {@link
 * #PEAK_STEP} or more, so a growing lease costs one frame per 64 MiB, not one per look. The OOM
 * counters are reported exactly — a change in one is the point.
 *
 * <p><b>The builder's cap is configuration, not a reading</b> (qits-2503): the node's facts carry
 * {@code builderMemoryBytes}, the {@code --memory} the target's shared buildkitd is started under
 * ({@link BuildPlane#memoryCapBytes()}, the node's release memory since qits-3957), whether or not
 * the builder container exists yet —
 * placement sizes the node by what the builder may take, not by what it happens to hold now. Its
 * gate's width, {@code builderConcurrentBuilds} ({@link BuildPlane#concurrentBuilds()},
 * qits-2568), travels beside it the same way: placement caps the image-building leases by it.
 *
 * <p><b>The node's available memory, swap and pressure ride beside the rest</b> (qits-2844):
 * {@code memoryAvailableBytes}, {@code swapTotalBytes} and {@code swapFreeBytes} out of {@code
 * /proc/meminfo}, and {@code memoryPressureFullAvg300} out of {@code /proc/pressure/memory} — read
 * the same way as {@code memoryTotalBytes} already was, and null the same way when unreadable.
 * Inside the runner's own container both files report the HOST's figures, not the container's: the
 * kernel does not namespace either one, which is exactly what placement needs to see host memory
 * pressure at all.
 *
 * <p><b>The node's CPU count and load ride beside the rest</b> (qits-3958), for release
 * admission: {@code cpuCount} out of {@code /sys/devices/system/cpu/online}, else the JVM's {@link
 * Runtime#availableProcessors()}, and {@code cpuLoad1}, the first field of {@code /proc/loadavg},
 * the host's figure. The load is coarse like the peak: rounded to one decimal, and the reported
 * value moves only when the read one differs from it by {@link #LOAD_STEP} or more.
 *
 * <p><b>A kill inside a lease's image build is the lease's</b> (qits-3739). A {@code RUN} step an
 * IMAGE_BUILD lease sends to the target's builder ({@link BuildPlane}) is not in the lease's
 * container: buildkitd's runc worker puts it in a cgroup of its own below the builder's — {@code
 * system.slice/docker-<builder>.scope/buildkit/<exec id>} on the host (cgroupfs: {@code
 * docker/<builder>/buildkit/<exec id>}), buildkitd being in a private cgroup namespace whose root
 * is the builder container's cgroup and the step's path containerd's default {@code
 * /<namespace>/<id>} — so its kill counts in the builder's {@code memory.events} {@code oom_kill}
 * and in no lease's. The builder's counter is sampled beside the leases' while one of them may have
 * a build in it, and each rise is credited to the leases that may: those of a builder-dialing type
 * ({@link SlotPolicy#injectsBuildkitHost}) running at this look or the one before (an IMAGE_BUILD
 * lease whose build the kill failed has usually exited by the next look). Their {@code oomKills}
 * is their own cgroup's plus those credits. Which of several concurrent builds a step belonged to
 * the cgroup tree does not say — the step's id is buildkit's own random one, and a per-build {@code
 * cgroup-parent} is part of every {@code RUN}'s cache key — so a kill while several builds run is
 * credited to each of them: they share the builder's cap, which is what the kernel enforced.
 *
 * <p><b>A lease that died between the listing and the read holds the node's kill counters back</b>
 * (qits-4051). A kill that takes a lease container's every process empties its cgroup, and
 * systemd removes an empty scope at once — before docker reports the container gone. A look that
 * listed the container running then finds its cgroup missing while {@code /proc/vmstat} already
 * counts the kills, and an inventory carrying both would raise the node's counter with no lease's
 * rising beside it: qits-system credits a node's kills to the leases whose count rose in the same
 * frame, so the kills would read as outside every lease. So while a lease listed running has lost
 * the cgroup an earlier look read, the node's {@code nodeOomKills} and {@code kernelOomKills} stay
 * at the last look's figures, for at most {@value #HOLD_LOOKS} looks: the next listing has the
 * container exited with docker's {@code OOMKilled}, and its report and the node's rise travel in
 * the same frame. A lease whose cgroup was never found holds nothing back.
 *
 * <p>Nothing here throws: no tree, no file, no permission all read as null.
 */
final class MemorySampler {

  /** The reported peak moves only by this much or more. */
  static final long PEAK_STEP = 64L << 20;

  /** The reported load moves only by this much or more. */
  static final double LOAD_STEP = 0.5;

  /** A reported pressure moves only by this many points or more (qits-4386). */
  static final double PRESSURE_STEP = 5;

  /** How deep below the root the fallback search looks for a lease's cgroup. */
  static final int SEARCH_DEPTH = 3;

  /** How many looks one vanished lease cgroup holds the node's kill counters back, at most. */
  static final int HOLD_LOOKS = 3;

  /** What an inventory reports of one lease; every field may be null. */
  record LeaseMemory(Long oomKills, Long oomEvents, Long memoryPeakBytes) {

    static final LeaseMemory NONE = new LeaseMemory(null, null, null);
  }

  /** The last sample of one lease's container: its id, where its cgroup was, and what it read. */
  private record Sample(String containerId, Path dir, LeaseMemory memory) {}

  private final Path root;
  private final Path vmstat;
  private final Path meminfo;
  private final Path pressureMemory;
  private final Path cpuOnline;
  private final Path loadavg;
  private final Path pressureCpu;
  private final Path pressureIo;
  private final IntSupplier processors;
  private final Map<String, Sample> samples = new HashMap<>();

  /** Per container whose cgroup vanished while it was listed running: the looks it has held. */
  private final Map<String, Integer> holding = new HashMap<>();
  private volatile Map<String, String> leaseByContainer = Map.of();

  /** The builder's full container id, asked only while a lease may have a build in it. */
  private Supplier<String> builderId = () -> null;

  /** The builder container whose cgroup {@link #builderDir} is, or null. */
  private volatile String builderContainer;

  private Path builderDir;

  /** The builder's {@code oom_kill} at the last look, or null when there is no baseline. */
  private Long builderKills;

  /** The builder-dialing leases running at the last look. */
  private Set<String> builderUsers = Set.of();

  /** The leases a builder kill would be credited to now, for the kernel log's thread. */
  private volatile List<String> builderCandidates = List.of();

  /** Builder kills credited to a lease, per lease, for the container they were credited under. */
  private record Credit(String containerId, long kills) {}

  private final Map<String, Credit> credited = new HashMap<>();
  private final Long builderMemoryBytes;
  private final Integer builderConcurrentBuilds;

  /**
   * The builder's cap and width now (qits-3957): they follow the node's release memory, which the
   * latest {@code Ack} names, so they are asked at each read. Null: the constructor's figures.
   */
  private Supplier<BuildkitSettings.Budget> budget;
  private String driver;
  private NodeMemory node;

  /** A sampler for a node without a build plane: no builder figure. */
  MemorySampler(CgroupSettings settings) {
    this(settings, null);
  }

  /**
   * A sampler whose node facts carry {@code builderMemoryBytes}, the build plane's configured cap
   * (qits-2503), or null when there is none.
   */
  MemorySampler(CgroupSettings settings, Long builderMemoryBytes) {
    this(settings, builderMemoryBytes, null);
  }

  /**
   * A sampler whose node facts also carry {@code builderConcurrentBuilds}, the width of the build
   * plane's gate (qits-2568), or null when there is none.
   */
  MemorySampler(CgroupSettings settings, Long builderMemoryBytes, Integer builderConcurrentBuilds) {
    this.root = settings.hostCgroup();
    this.vmstat = settings.vmstat();
    this.meminfo = settings.meminfo();
    this.pressureMemory = settings.pressureMemory();
    this.cpuOnline = settings.cpuOnline();
    this.loadavg = settings.loadavg();
    this.pressureCpu = settings.pressure("cpu");
    this.pressureIo = settings.pressure("io");
    this.processors = () -> Runtime.getRuntime().availableProcessors();
    this.builderMemoryBytes = builderMemoryBytes;
    this.builderConcurrentBuilds = builderConcurrentBuilds;
  }

  /**
   * Where the build plane's builder container id comes from (qits-3739): asked only while a
   * builder-dialing lease is listed and the builder's cgroup is not known yet or has gone; null
   * answers "no builder".
   */
  synchronized void builder(Supplier<String> builderId) {
    this.builderId = builderId == null ? () -> null : builderId;
  }

  /**
   * Where the builder's cap and width come from now (qits-3957): the domain's current build plane,
   * whose budget follows the node's release memory. Asked at each read; a null answer reports the
   * constructor's figures.
   */
  synchronized void budget(Supplier<BuildkitSettings.Budget> budget) {
    this.budget = budget;
  }

  /** Docker's cgroup driver ({@code systemd}, {@code cgroupfs}), or null when docker did not say. */
  synchronized void driver(String driver) {
    this.driver = driver == null || driver.isBlank() ? null : driver.strip();
  }

  /**
   * Read the node's facts and every running lease container's; keep the last sample of a stopped
   * one, forget a lease that is no longer listed.
   */
  synchronized void sample(List<LeaseContainers.Seen> now) {
    NodeMemory previous = node;
    node = readNode();
    Set<String> vanished = new HashSet<>();
    Set<String> listed = new HashSet<>();
    Map<String, String> containers = new HashMap<>();
    for (LeaseContainers.Seen seen : now) {
      listed.add(seen.leaseId());
      if (seen.id() != null && seen.leaseId() != null) {
        containers.put(seen.id(), seen.leaseId());
      }
      Sample last = samples.get(seen.leaseId());
      if (last != null && !last.containerId().equals(seen.id())) {
        samples.remove(seen.leaseId());
        last = null;
      }
      Credit credit = credited.get(seen.leaseId());
      if (credit != null && !credit.containerId().equals(seen.id())) {
        credited.remove(seen.leaseId());
      }
      if (!seen.running()) {
        continue;
      }
      Path dir = last != null && isDirectory(last.dir()) ? last.dir() : resolve(seen.id());
      if (dir == null) {
        if (last != null) {
          // qits-4051: the cgroup an earlier look read is gone while docker still lists it running.
          vanished.add(seen.id());
        }
        continue;
      }
      CgroupMemory memory = new CgroupMemory(dir);
      CgroupMemory.Events events = memory.events();
      Long peak = memory.peakBytes();
      if (events == null && peak == null) {
        // The container stopped between the listing and the read: keep what the last look saw.
        if (last != null) {
          vanished.add(seen.id());
        }
        continue;
      }
      LeaseMemory before = last == null ? LeaseMemory.NONE : last.memory();
      samples.put(
          seen.leaseId(),
          new Sample(
              seen.id(),
              dir,
              new LeaseMemory(
                  events == null || events.oomKill() == null ? before.oomKills() : events.oomKill(),
                  events == null || events.oom() == null ? before.oomEvents() : events.oom(),
                  coarse(before.memoryPeakBytes(), peak))));
    }
    samples.keySet().retainAll(listed);
    credited.keySet().retainAll(listed);
    leaseByContainer = Map.copyOf(containers);
    sampleBuilder(now);
    holdKills(previous, vanished);
  }

  /**
   * The node's kill counters back at {@code previous}'s while a container in {@code vanished} has
   * held them fewer than {@value #HOLD_LOOKS} looks (qits-4051); a counter the last look did not
   * read is not held.
   */
  private void holdKills(NodeMemory previous, Set<String> vanished) {
    holding.keySet().retainAll(vanished);
    boolean hold = false;
    for (String id : vanished) {
      if (holding.merge(id, 1, Integer::sum) <= HOLD_LOOKS) {
        hold = true;
      }
    }
    if (!hold || previous == null || node == null) {
      return;
    }
    node =
        new NodeMemory(
            previous.nodeOomKills() != null ? previous.nodeOomKills() : node.nodeOomKills(),
            previous.kernelOomKills() != null ? previous.kernelOomKills() : node.kernelOomKills(),
            node.memoryMaxBytes(),
            node.memoryTotalBytes(),
            node.builderMemoryBytes(),
            node.builderConcurrentBuilds(),
            node.memoryAvailableBytes(),
            node.swapTotalBytes(),
            node.swapFreeBytes(),
            node.memoryPressureFullAvg300(),
            node.cpuCount(),
            node.cpuLoad1(),
            node.cpuPressureSomeAvg10(),
            node.ioPressureFullAvg60());
  }

  /**
   * The builder's {@code oom_kill}, its rise credited to every lease that may have had a build in
   * it (qits-3739): a builder-dialing lease running now or at the last look and still listed. With
   * no such lease the baseline is dropped, so a kill nobody's build could have suffered is never
   * credited to the next one.
   */
  private void sampleBuilder(List<LeaseContainers.Seen> now) {
    Set<String> users = new TreeSet<>();
    Map<String, String> listedIds = new HashMap<>();
    for (LeaseContainers.Seen seen : now) {
      if (seen.leaseId() == null || seen.id() == null) {
        continue;
      }
      listedIds.put(seen.leaseId(), seen.id());
      if (seen.running() && dialsBuilder(seen.slotType())) {
        users.add(seen.leaseId());
      }
    }
    Set<String> candidates = new TreeSet<>(users);
    for (String before : builderUsers) {
      if (listedIds.containsKey(before)) {
        candidates.add(before);
      }
    }
    builderUsers = Set.copyOf(users);
    if (candidates.isEmpty()) {
      builderKills = null;
      builderCandidates = List.of();
      return;
    }
    builderCandidates = List.copyOf(candidates);
    if (!isDirectory(builderDir)) {
      if (!isDirectory(root)) {
        // No tree to read it in: not worth a docker call.
        return;
      }
      String id = builderId.get();
      Path dir = resolve(id);
      if (dir == null) {
        builderDir = null;
        builderKills = null;
        return;
      }
      // A builder that replaced the one we knew started from nothing; the first one we see, from
      // whatever it had counted before this runner looked.
      boolean replaced = builderContainer != null && !builderContainer.equals(id);
      builderContainer = id;
      builderDir = dir;
      builderKills = replaced ? 0L : null;
    }
    CgroupMemory.Events events = new CgroupMemory(builderDir).events();
    Long kills = events == null ? null : events.oomKill();
    if (kills == null) {
      return;
    }
    if (builderKills != null && kills > builderKills) {
      long delta = kills - builderKills;
      for (String lease : candidates) {
        Credit before = credited.get(lease);
        long sofar = before == null ? 0 : before.kills();
        credited.put(lease, new Credit(listedIds.get(lease), sofar + delta));
      }
    }
    builderKills = kills;
  }

  /** Whether a lease of {@code slotType} sends builds to the builder: IMAGE_BUILD. */
  static boolean dialsBuilder(String slotType) {
    if (slotType == null) {
      return false;
    }
    try {
      return SlotPolicy.of(SlotType.valueOf(slotType)).injectsBuildkitHost;
    } catch (IllegalArgumentException unknown) {
      return false;
    }
  }

  /**
   * The lease whose container has the full id {@code containerId}, as the last sample's listing
   * had it (running or not), or empty (qits-3739). Not synchronized: the kernel log's thread asks
   * it while a sample may be reading the tree.
   */
  Optional<String> leaseOfContainer(String containerId) {
    return containerId == null
        ? Optional.empty()
        : Optional.ofNullable(leaseByContainer.get(containerId));
  }

  /**
   * The leases a kill in the container {@code containerId} is theirs: its own lease ({@link
   * #leaseOfContainer}), or — the builder's — every lease a kill there would be credited to now
   * (qits-3739); empty for any other container. Not synchronized, as {@link #leaseOfContainer}.
   */
  List<String> leasesOfContainer(String containerId) {
    Optional<String> lease = leaseOfContainer(containerId);
    if (lease.isPresent()) {
      return List.of(lease.get());
    }
    return containerId != null && containerId.equals(builderContainer)
        ? builderCandidates
        : List.of();
  }

  /**
   * The last sample of {@code leaseId}, or {@link LeaseMemory#NONE}; its {@code oomKills} with the
   * builder kills credited to it added (qits-3739).
   */
  synchronized LeaseMemory lease(String leaseId) {
    Sample sample = samples.get(leaseId);
    LeaseMemory own = sample == null ? LeaseMemory.NONE : sample.memory();
    Credit credit = credited.get(leaseId);
    if (credit == null || credit.kills() == 0) {
      return own;
    }
    long kills = (own.oomKills() == null ? 0 : own.oomKills()) + credit.kills();
    return new LeaseMemory(kills, own.oomEvents(), own.memoryPeakBytes());
  }

  /** The node's facts at the last sample, or null when none could be read. */
  synchronized NodeMemory node() {
    return node;
  }

  /** The peak to report: the read one only when it is the first or grew by {@link #PEAK_STEP}. */
  static Long coarse(Long reported, Long read) {
    if (read == null) {
      return reported;
    }
    if (reported == null || read - reported >= PEAK_STEP) {
      return read;
    }
    return reported;
  }

  /**
   * The load to report: null when none was read, else the read one rounded to one decimal when it
   * is the first or differs from the reported one by {@link #LOAD_STEP} or more.
   */
  static Double coarseLoad(Double reported, Double read) {
    return coarse(reported, read, LOAD_STEP);
  }

  /** {@link #coarseLoad} with another step. */
  private static Double coarse(Double reported, Double read, double step) {
    if (read == null) {
      return null;
    }
    if (reported == null || Math.abs(read - reported) >= step) {
      return Math.round(read * 10) / 10.0;
    }
    return reported;
  }

  /**
   * The node's online CPUs (qits-3958): the {@code online} file's count, else {@code processors};
   * null when the settings read no CPU count or neither answers.
   */
  static Integer cpuCount(Path online, IntSupplier processors) {
    if (online == null) {
      return null;
    }
    Integer count = CgroupMemory.onlineCpus(online);
    if (count != null && count > 0) {
      return count;
    }
    int jvm = processors.getAsInt();
    return jvm > 0 ? jvm : null;
  }

  private NodeMemory readNode() {
    Long nodeOomKills = null;
    Long memoryMax = null;
    if (isDirectory(root)) {
      CgroupMemory rootMemory = new CgroupMemory(root);
      CgroupMemory.Events events = rootMemory.events();
      nodeOomKills = events == null ? null : events.oomKill();
      memoryMax = rootMemory.maxBytes();
    }
    Long kernel = CgroupMemory.vmstatOomKills(vmstat);
    // qits-2362: a root cgroup that is max (localhost, a workstation) leaves memoryMax null, so
    // MemTotal is read unconditionally — it is the only figure left to size such a node by.
    Long memoryTotal = CgroupMemory.memTotalBytes(meminfo);
    // qits-2844: available memory, swap and pressure — the same meminfo and a sibling PSI file,
    // read the host's own figures from inside the runner's own container (CgroupMemory's class
    // doc), and null exactly like the readings above when unreadable.
    Long memoryAvailable = CgroupMemory.memAvailableBytes(meminfo);
    Long swapTotal = CgroupMemory.swapTotalBytes(meminfo);
    Long swapFree = CgroupMemory.swapFreeBytes(meminfo);
    Double pressure = CgroupMemory.pressureFullAvg300(pressureMemory);
    Integer cpuCount = cpuCount(cpuOnline, processors);
    Double cpuLoad1 =
        coarseLoad(node == null ? null : node.cpuLoad1(), CgroupMemory.load1(loadavg));
    Double cpuPressure =
        coarse(
            node == null ? null : node.cpuPressureSomeAvg10(),
            pressure("cpu.pressure", pressureCpu, "some", "avg10"),
            PRESSURE_STEP);
    Double ioPressure =
        coarse(
            node == null ? null : node.ioPressureFullAvg60(),
            pressure("io.pressure", pressureIo, "full", "avg60"),
            PRESSURE_STEP);
    Long builderMemoryBytes = this.builderMemoryBytes;
    Integer builderConcurrentBuilds = this.builderConcurrentBuilds;
    BuildkitSettings.Budget now = budget == null ? null : budget.get();
    if (now != null) {
      builderMemoryBytes = now.memoryBytes();
      builderConcurrentBuilds = now.width();
    }
    // qits-2503: the builder's cap counts as a figure too — a node that reads nothing else still
    // tells placement what its builder may take.
    if (nodeOomKills == null
        && kernel == null
        && memoryMax == null
        && memoryTotal == null
        && builderMemoryBytes == null
        && builderConcurrentBuilds == null
        && memoryAvailable == null
        && swapTotal == null
        && swapFree == null
        && pressure == null
        && cpuCount == null
        && cpuLoad1 == null
        && cpuPressure == null
        && ioPressure == null) {
      return null;
    }
    return new NodeMemory(
        nodeOomKills,
        kernel,
        memoryMax,
        memoryTotal,
        builderMemoryBytes,
        builderConcurrentBuilds,
        memoryAvailable,
        swapTotal,
        swapFree,
        pressure,
        cpuCount,
        cpuLoad1,
        cpuPressure,
        ioPressure);
  }

  /**
   * A pressure of the node (qits-4386): its own cgroup's file, else the host's. Inside an LXC the
   * host's also counts what waits for disks the node does not use.
   */
  private Double pressure(String own, Path host, String line, String window) {
    Double read = CgroupMemory.pressure(root.resolve(own), line, window);
    return read != null ? read : CgroupMemory.pressure(host, line, window);
  }

  /** Where the container's cgroup is: the driver's path, else a bounded search; null when absent. */
  Path resolve(String containerId) {
    if (containerId == null
        || containerId.isBlank()
        || containerId.contains("/")
        || containerId.contains("..")
        || !isDirectory(root)) {
      return null;
    }
    List<Path> candidates = new ArrayList<>();
    if (driver == null || "systemd".equals(driver)) {
      candidates.add(root.resolve("system.slice").resolve("docker-" + containerId + ".scope"));
    }
    if (driver == null || "cgroupfs".equals(driver)) {
      candidates.add(root.resolve("docker").resolve(containerId));
    }
    for (Path candidate : candidates) {
      if (isDirectory(candidate)) {
        return candidate;
      }
    }
    return search(root, containerId, SEARCH_DEPTH);
  }

  /** Breadth first, at most {@code depth} levels below {@code from}; an unreadable level is skipped. */
  private static Path search(Path from, String containerId, int depth) {
    List<Path> level = List.of(from);
    for (int d = 0; d < depth && !level.isEmpty(); d++) {
      List<Path> next = new ArrayList<>();
      for (Path dir : level) {
        try (DirectoryStream<Path> children = Files.newDirectoryStream(dir)) {
          for (Path child : children) {
            if (!isDirectory(child)) {
              continue;
            }
            if (child.getFileName().toString().contains(containerId)) {
              return child;
            }
            next.add(child);
          }
        } catch (IOException | RuntimeException unreadable) {
          // A directory the runner may not list is no answer, never a failure.
        }
      }
      level = next;
    }
    return null;
  }

  private static boolean isDirectory(Path path) {
    try {
      return path != null && Files.isDirectory(path);
    } catch (RuntimeException e) {
      return false;
    }
  }
}
