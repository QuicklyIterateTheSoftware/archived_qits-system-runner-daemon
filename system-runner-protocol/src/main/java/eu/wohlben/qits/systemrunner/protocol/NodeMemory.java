package eu.wohlben.qits.systemrunner.protocol;

/**
 * The node's memory facts in an {@link Inventory} (qits-1818), each null when the runner cannot
 * read it.
 *
 * @param nodeOomKills processes the OOM killer took in the node's cgroup tree: its root {@code
 *     memory.events}' {@code oom_kill}. Inside an LXC that is the container's own counter; on a bare
 *     host the root cgroup has no {@code memory.events}, and this is null
 * @param kernelOomKills the kernel's own count ({@code /proc/vmstat}'s {@code oom_kill}): every OOM
 *     kill on the physical host, not only this node's
 * @param memoryMaxBytes the node's memory limit (its root {@code memory.max}), null when there is
 *     none ({@code max}) or it is unreadable
 * @param memoryTotalBytes the node's physical memory ({@code /proc/meminfo}'s {@code MemTotal}),
 *     null when it is unreadable (qits-2362): a root cgroup that is {@code max} — localhost, a
 *     workstation — leaves {@code memoryMaxBytes} null too, and without this placement has nothing
 *     left to size the node by at all. Appended last so the wire stays additive: an old reader
 *     ignores it, and a message encoded before it existed decodes it as null.
 * @param builderMemoryBytes the memory cap of the target's shared buildkitd (qits-2503), which the
 *     runner derives as {@code …_BUILDER_CONCURRENT_BUILDS} × 8 GiB and starts the builder under
 *     ({@code --memory}): the image builds an IMAGE_BUILD lease sends there run in the builder's cgroup, not
 *     the lease's, so placement has to count this beside the leases. Null from a runner without a
 *     build plane or older than qits-2503. Appended last, additive on the wire like {@code
 *     memoryTotalBytes}.
 * @param builderConcurrentBuilds how many image builds the target's builder gate lets onto that
 *     buildkitd at once ({@code …_BUILDER_CONCURRENT_BUILDS}, qits-1807): placement caps the image-building leases on the target
 *     at this plus one (qits-2568), because a lease past that only waits at the gate holding its
 *     memory. Null from a runner without a build plane or older than qits-2568. Appended last,
 *     additive on the wire like {@code builderMemoryBytes}.
 * @param memoryAvailableBytes the node's available memory ({@code /proc/meminfo}'s {@code
 *     MemAvailable}, its kB value × 1024, qits-2844): the kernel's own estimate of what could be
 *     given to a new workload without swapping, closer to "how much headroom is left" than {@code
 *     memoryTotalBytes} minus what merely sits in a reclaimable cache. Null when it is unreadable.
 *     Appended last so the wire stays additive, like {@code memoryTotalBytes}.
 * @param swapTotalBytes the node's configured swap ({@code /proc/meminfo}'s {@code SwapTotal}, kB
 *     × 1024, qits-2844), null when it is unreadable; {@code 0} is a real answer — no swap
 *     configured — not an absence. Appended last, additive on the wire like the rest.
 * @param swapFreeBytes the swap not currently in use ({@code /proc/meminfo}'s {@code SwapFree}, kB
 *     × 1024, qits-2844), null when it is unreadable. Appended last, additive on the wire like the
 *     rest.
 * @param memoryPressureFullAvg300 the node's memory pressure ({@code /proc/pressure/memory}'s
 *     {@code full} line, its {@code avg300=} value, qits-2844): the share of the last 300 s during
 *     which every task on the node was stalled on memory at once, 0–100. Null when PSI is not
 *     compiled into the kernel (the file does not exist), the {@code full} line is missing, or the
 *     value is otherwise unreadable. Appended last, additive on the wire like the rest.
 * @param cpuCount the node's online CPUs ({@code /sys/devices/system/cpu/online}, qits-3958), else
 *     what the JVM sees; null when neither answers. Release admission counts CPU by it. Appended
 *     last, additive on the wire like the rest.
 * @param cpuLoad1 the host's 1-minute load average ({@code /proc/loadavg}'s first field, not
 *     namespaced, qits-3958), rounded to one decimal; it moves only by 0.5 or more, so a node's
 *     load does not cost a frame every look. Null when unreadable. Appended last, additive on the
 *     wire like the rest.
 * @param cpuPressureSomeAvg10 the share of the last 10 s, 0–100, in which some process of the node
 *     waited for a CPU (PSI, {@code cpu}'s {@code some avg10}, qits-4386). Unlike the load it does
 *     not count processes that wait for a disk. One decimal, and it moves only by 5 or more. Null
 *     where the kernel has no PSI. Appended last, additive on the wire like the rest
 * @param ioPressureFullAvg60 the share of the last 60 s, 0–100, in which every process of the node
 *     that had work waited for a disk (PSI, {@code io}'s {@code full avg60}, qits-4386), as above
 */
public record NodeMemory(
    Long nodeOomKills,
    Long kernelOomKills,
    Long memoryMaxBytes,
    Long memoryTotalBytes,
    Long builderMemoryBytes,
    Integer builderConcurrentBuilds,
    Long memoryAvailableBytes,
    Long swapTotalBytes,
    Long swapFreeBytes,
    Double memoryPressureFullAvg300,
    Integer cpuCount,
    Double cpuLoad1,
    Double cpuPressureSomeAvg10,
    Double ioPressureFullAvg60) {

  /** The facts of a runner older than qits-4386: no CPU or disk pressure. */
  public NodeMemory(
      Long nodeOomKills,
      Long kernelOomKills,
      Long memoryMaxBytes,
      Long memoryTotalBytes,
      Long builderMemoryBytes,
      Integer builderConcurrentBuilds,
      Long memoryAvailableBytes,
      Long swapTotalBytes,
      Long swapFreeBytes,
      Double memoryPressureFullAvg300,
      Integer cpuCount,
      Double cpuLoad1) {
    this(
        nodeOomKills,
        kernelOomKills,
        memoryMaxBytes,
        memoryTotalBytes,
        builderMemoryBytes,
        builderConcurrentBuilds,
        memoryAvailableBytes,
        swapTotalBytes,
        swapFreeBytes,
        memoryPressureFullAvg300,
        cpuCount,
        cpuLoad1,
        null,
        null);
  }

  /** The facts of a runner older than qits-3958: no CPU count or load. */
  public NodeMemory(
      Long nodeOomKills,
      Long kernelOomKills,
      Long memoryMaxBytes,
      Long memoryTotalBytes,
      Long builderMemoryBytes,
      Integer builderConcurrentBuilds,
      Long memoryAvailableBytes,
      Long swapTotalBytes,
      Long swapFreeBytes,
      Double memoryPressureFullAvg300) {
    this(
        nodeOomKills,
        kernelOomKills,
        memoryMaxBytes,
        memoryTotalBytes,
        builderMemoryBytes,
        builderConcurrentBuilds,
        memoryAvailableBytes,
        swapTotalBytes,
        swapFreeBytes,
        memoryPressureFullAvg300,
        null,
        null);
  }

  /** The facts of a runner older than qits-2844: no available memory, swap or pressure figures. */
  public NodeMemory(
      Long nodeOomKills,
      Long kernelOomKills,
      Long memoryMaxBytes,
      Long memoryTotalBytes,
      Long builderMemoryBytes,
      Integer builderConcurrentBuilds) {
    this(
        nodeOomKills,
        kernelOomKills,
        memoryMaxBytes,
        memoryTotalBytes,
        builderMemoryBytes,
        builderConcurrentBuilds,
        null,
        null,
        null,
        null);
  }

  /** The facts of a runner that reports no builder width (older than qits-2568). */
  public NodeMemory(
      Long nodeOomKills,
      Long kernelOomKills,
      Long memoryMaxBytes,
      Long memoryTotalBytes,
      Long builderMemoryBytes) {
    this(nodeOomKills, kernelOomKills, memoryMaxBytes, memoryTotalBytes, builderMemoryBytes, null);
  }
}
