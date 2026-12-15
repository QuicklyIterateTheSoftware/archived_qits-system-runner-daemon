package eu.wohlben.qits.systemrunner;

import eu.wohlben.qits.systemrunner.protocol.NodeUsage;
import java.io.IOException;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.IntSupplier;

/**
 * The node's live use for the {@code usage} frame (qits-3963): CPU busy share, memory and the disk
 * docker keeps its data on, read every few seconds so the owner sees whether a node is busy.
 *
 * <ul>
 *   <li><b>CPU</b> is the {@code cpu} line of {@code /proc/stat}, beside {@link CgroupSettings#vmstat}:
 *       busy is every field but {@code idle} and {@code iowait}, over the time since the last
 *       sample. {@code /proc/stat} is not namespaced, so the runner's container reads the host's.
 *       The first sample has nothing to compare with and reports no share.
 *   <li><b>Memory</b> is {@code MemTotal} and {@code MemAvailable}, as {@link MemorySampler} reads
 *       them.
 *   <li><b>Disk</b> is the filesystem under the runner's state directory: the state volume, which
 *       docker keeps in its data root. Used is size less free blocks, as {@code df} counts it.
 * </ul>
 *
 * <p>Nothing here throws: an unreadable source reads as null.
 */
final class HostUsage {

  private final Path stat;
  private final Path meminfo;
  private final Path cpuOnline;
  private final Path disk;
  private final IntSupplier processors;

  /** The {@code cpu} line's totals at the last sample, or null before one. */
  private long[] lastCpu;

  HostUsage(CgroupSettings settings, Path disk) {
    this(
        settings.vmstat().resolveSibling("stat"),
        settings.meminfo(),
        settings.cpuOnline(),
        disk,
        () -> Runtime.getRuntime().availableProcessors());
  }

  HostUsage(Path stat, Path meminfo, Path cpuOnline, Path disk, IntSupplier processors) {
    this.stat = stat;
    this.meminfo = meminfo;
    this.cpuOnline = cpuOnline;
    this.disk = disk;
    this.processors = processors;
  }

  /** One sample of every reading; the CPU share is the one since the last call. */
  synchronized NodeUsage sample() {
    Long diskTotal = null;
    Long diskUsed = null;
    if (disk != null) {
      try {
        FileStore store = Files.getFileStore(disk);
        long total = store.getTotalSpace();
        long free = store.getUnallocatedSpace();
        if (total > 0) {
          diskTotal = total;
          diskUsed = Math.max(0, total - free);
        }
      } catch (IOException | RuntimeException unreadable) {
        // No disk figure: the rest is still worth sending.
      }
    }
    return new NodeUsage(
        cpuBusyPercent(),
        MemorySampler.cpuCount(cpuOnline, processors),
        CgroupMemory.memTotalBytes(meminfo),
        CgroupMemory.memAvailableBytes(meminfo),
        diskTotal,
        diskUsed);
  }

  /** The busy share since the last sample, one decimal; null on the first or an unreadable one. */
  private Double cpuBusyPercent() {
    long[] now = cpuTimes(read(stat));
    if (now == null) {
      return null;
    }
    long[] before = lastCpu;
    lastCpu = now;
    if (before == null) {
      return null;
    }
    return busyPercent(before, now);
  }

  /** {@code {total, idle}} between two samples as a share, one decimal; null when no time passed. */
  static Double busyPercent(long[] before, long[] now) {
    long total = now[0] - before[0];
    long idle = now[1] - before[1];
    if (total <= 0 || idle < 0) {
      return null;
    }
    double busy = 100.0 * (total - Math.min(idle, total)) / total;
    return Math.round(busy * 10) / 10.0;
  }

  /**
   * {@code {total, idle}} of a {@code /proc/stat}-shaped text's {@code cpu} line: total is {@code
   * user} through {@code steal} (guest time is already in {@code user}), idle is {@code idle} plus
   * {@code iowait}. Null when there is no such line or it is malformed.
   */
  static long[] cpuTimes(String text) {
    if (text == null) {
      return null;
    }
    for (String line : text.split("\n")) {
      String[] parts = line.strip().split("\\s+");
      if (parts.length < 5 || !"cpu".equals(parts[0])) {
        continue;
      }
      long total = 0;
      long idle = 0;
      int fields = Math.min(parts.length - 1, 8);
      for (int i = 1; i <= fields; i++) {
        long value;
        try {
          value = Long.parseLong(parts[i]);
        } catch (NumberFormatException malformed) {
          return null;
        }
        if (value < 0) {
          return null;
        }
        total += value;
        if (i == 4 || i == 5) {
          idle += value;
        }
      }
      return new long[] {total, idle};
    }
    return null;
  }

  private static String read(Path path) {
    try {
      return path == null ? null : Files.readString(path);
    } catch (IOException | RuntimeException unreadable) {
      return null;
    }
  }
}
