package eu.wohlben.qits.systemrunner;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * The memory facts one cgroup v2 directory tells (qits-1818): {@code memory.events}' {@code oom}
 * (this cgroup's own limit was hit) and {@code oom_kill} (processes the OOM killer took in it or
 * below it), {@code memory.peak} (kernel 5.19 and newer) and {@code memory.max} — and the kernel's
 * own {@code oom_kill} out of {@code /proc/vmstat} and {@code MemTotal} out of {@code
 * /proc/meminfo} (qits-2362) — as well as {@code MemAvailable}, {@code SwapTotal} and {@code
 * SwapFree} out of the same {@code /proc/meminfo}, and the {@code full} line's {@code avg300=} out
 * of {@code /proc/pressure/memory} (qits-2844). qits-workspace-daemon's {@code CgroupMemory},
 * pointed at any directory.
 *
 * <p><b>Every read is tolerant of the file not being there.</b> A cgroup v1 host, a bare host's root
 * cgroup (no {@code memory.events}), a lease whose container stopped (its cgroup is gone), an
 * unreadable file and a malformed value all answer null, never an exception.
 *
 * <p><b>Inside the runner's own container, {@code /proc/meminfo} and {@code /proc/pressure/memory}
 * report the HOST's figures, not the container's</b> (qits-2844): neither file is namespaced by the
 * kernel, so {@code cat} inside any container on the node already sees the physical host's
 * available memory, swap and pressure — which is exactly what placement needs to see, the same way
 * {@link #vmstatOomKills} already reads the host's kernel-wide {@code oom_kill} rather than this
 * container's.
 */
final class CgroupMemory {

  /** The two {@code memory.events} counters the inventory reports; either may be null. */
  record Events(Long oom, Long oomKill) {}

  private final Path dir;

  CgroupMemory(Path dir) {
    this.dir = dir;
  }

  /** {@code memory.events}, or null when it cannot be read. */
  Events events() {
    String events = read(dir.resolve("memory.events"));
    if (events == null) {
      return null;
    }
    return new Events(counter(events, "oom"), counter(events, "oom_kill"));
  }

  /** {@code memory.peak} in bytes, or null. */
  Long peakBytes() {
    String peak = read(dir.resolve("memory.peak"));
    return peak == null ? null : parse(peak.strip());
  }

  /** {@code memory.max} in bytes, or null when there is none ({@code max}) or it is unreadable. */
  Long maxBytes() {
    String max = read(dir.resolve("memory.max"));
    if (max == null || "max".equals(max.strip())) {
      return null;
    }
    return parse(max.strip());
  }

  /** {@code oom_kill} out of a {@code /proc/vmstat}-shaped file, or null. */
  static Long vmstatOomKills(Path vmstat) {
    String text = read(vmstat);
    return text == null ? null : counter(text, "oom_kill");
  }

  /**
   * {@code MemTotal} out of a {@code /proc/meminfo}-shaped file, in bytes (its kB value × 1024), or
   * null when it cannot be read (qits-2362): a root cgroup that is {@code max} — localhost, a
   * workstation — leaves {@link #maxBytes} null too, and without MemTotal placement has nothing
   * left to count the node's memory against at all.
   */
  static Long memTotalBytes(Path meminfo) {
    return meminfoKbField(meminfo, "MemTotal");
  }

  /**
   * {@code MemAvailable} out of a {@code /proc/meminfo}-shaped file, in bytes (its kB value ×
   * 1024, qits-2844): the kernel's own estimate of what a new workload could take without
   * swapping, or null when it cannot be read.
   */
  static Long memAvailableBytes(Path meminfo) {
    return meminfoKbField(meminfo, "MemAvailable");
  }

  /**
   * {@code SwapTotal} out of a {@code /proc/meminfo}-shaped file, in bytes (its kB value × 1024,
   * qits-2844), or null when it cannot be read; {@code 0} (no swap configured) is a real answer.
   */
  static Long swapTotalBytes(Path meminfo) {
    return meminfoKbField(meminfo, "SwapTotal");
  }

  /**
   * {@code SwapFree} out of a {@code /proc/meminfo}-shaped file, in bytes (its kB value × 1024,
   * qits-2844), or null when it cannot be read.
   */
  static Long swapFreeBytes(Path meminfo) {
    return meminfoKbField(meminfo, "SwapFree");
  }

  /** The kB value of {@code <field>: <n> kB}, converted to bytes, or null when it is not there. */
  private static Long meminfoKbField(Path meminfo, String field) {
    String text = read(meminfo);
    if (text == null) {
      return null;
    }
    String key = field + ":";
    for (String line : text.split("\n")) {
      String[] parts = line.strip().split("\\s+");
      if (parts.length >= 2 && key.equals(parts[0])) {
        Long kb = parse(parts[1]);
        return kb == null ? null : kb * 1024;
      }
    }
    return null;
  }

  /**
   * The {@code full} line's {@code avg300=} value out of a {@code /proc/pressure/memory}-shaped
   * file (qits-2844): the share of the last 300 s during which every task on the node was stalled
   * on memory at once, 0–100. Null when PSI is not compiled into the kernel (the file does not
   * exist), the {@code full} line is missing, or the value is malformed.
   */
  static Double pressureFullAvg300(Path pressureMemory) {
    return pressure(pressureMemory, "full", "avg300");
  }

  /**
   * One value of a PSI file (qits-4386): {@code line} is {@code some} or {@code full}, {@code
   * window} is {@code avg10}, {@code avg60} or {@code avg300}. Null as {@link #pressureFullAvg300}.
   */
  static Double pressure(Path file, String line, String window) {
    String text = read(file);
    if (text == null) {
      return null;
    }
    for (String candidate : text.split("\n")) {
      String[] parts = candidate.strip().split("\\s+");
      if (!parts[0].equals(line)) {
        continue;
      }
      for (String part : parts) {
        if (part.startsWith(window + "=")) {
          return measure(parseDouble(part.substring(window.length() + 1)));
        }
      }
      return null;
    }
    return null;
  }

  /**
   * How many CPUs a {@code /sys/devices/system/cpu/online}-shaped file names (qits-3958): a list
   * of ids and ranges, {@code 0-23} is 24 and {@code 0-3,8-11} is 8. Null when unreadable or
   * malformed.
   */
  static Integer onlineCpus(Path online) {
    String text = read(online);
    return text == null ? null : onlineCpus(text);
  }

  /** {@link #onlineCpus(Path)} of the file's text. */
  static Integer onlineCpus(String text) {
    String list = text.strip();
    if (list.isEmpty()) {
      return null;
    }
    int count = 0;
    for (String part : list.split(",")) {
      String[] range = part.strip().split("-", -1);
      if (range.length > 2) {
        return null;
      }
      Long from = parse(range[0]);
      Long to = range.length == 2 ? parse(range[1]) : from;
      if (from == null || to == null || from < 0 || to < from) {
        return null;
      }
      count += (int) (to - from + 1);
    }
    return count;
  }

  /**
   * The first field of a {@code /proc/loadavg}-shaped file (qits-3958): the 1-minute load
   * average. Null when unreadable or malformed.
   */
  static Double load1(Path loadavg) {
    String text = read(loadavg);
    if (text == null) {
      return null;
    }
    String[] fields = text.strip().split("\\s+");
    return measure(parseDouble(fields[0]));
  }

  /** {@code read}, or null for what is no measure, which would not encode either. */
  private static Double measure(Double read) {
    return read == null || read < 0 || read.isNaN() || read.isInfinite() ? null : read;
  }

  /** The value of the {@code <key> <n>} line, or null when there is none. */
  static Long counter(String text, String key) {
    for (String line : text.split("\n")) {
      String[] parts = line.strip().split("\\s+");
      if (parts.length == 2 && key.equals(parts[0])) {
        return parse(parts[1]);
      }
    }
    return null;
  }

  private static String read(Path file) {
    try {
      return Files.readString(file);
    } catch (IOException | RuntimeException e) {
      return null;
    }
  }

  private static Long parse(String value) {
    try {
      return Long.parseLong(value);
    } catch (NumberFormatException e) {
      return null;
    }
  }

  private static Double parseDouble(String value) {
    try {
      return Double.parseDouble(value);
    } catch (NumberFormatException e) {
      return null;
    }
  }
}
