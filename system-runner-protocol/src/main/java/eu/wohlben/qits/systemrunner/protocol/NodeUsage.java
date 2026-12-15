package eu.wohlben.qits.systemrunner.protocol;

/**
 * Runner → qits-system: the node's live use (qits-3963), sent on its own short clock (every 5 s),
 * apart from the {@link Inventory}. The inventory is the leases' state and costs the server a
 * transaction each time; this frame is a reading only, which the server keeps in memory and shows.
 * Every field is null when the runner cannot read it, and left out of the frame then.
 *
 * <p>A server before this frame drops it as an unknown type, which both codecs do; so it needs no
 * capability bump.
 *
 * @param cpuBusyPercent the share of the node's CPU time that was not idle since the last sample,
 *     0–100, one decimal ({@code /proc/stat}'s {@code cpu} line: everything but {@code idle} and
 *     {@code iowait}). Not namespaced: inside the runner's container it is the host's. Null on the
 *     first sample, which has nothing to compare with
 * @param cpuCount the node's online CPUs, as {@link NodeMemory#cpuCount()}
 * @param memoryTotalBytes {@code /proc/meminfo}'s {@code MemTotal}
 * @param memoryAvailableBytes {@code /proc/meminfo}'s {@code MemAvailable}: used is total less this
 * @param diskTotalBytes the size of the filesystem docker keeps its data on: the one under the
 *     runner's state volume, which docker keeps in its data root
 * @param diskUsedBytes what of it is used (size less free blocks, as {@code df} counts it)
 */
public record NodeUsage(
    Double cpuBusyPercent,
    Integer cpuCount,
    Long memoryTotalBytes,
    Long memoryAvailableBytes,
    Long diskTotalBytes,
    Long diskUsedBytes)
    implements SystemRunnerMessage {}
