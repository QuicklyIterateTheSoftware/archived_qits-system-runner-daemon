package eu.wohlben.qits.systemrunner;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.systemrunner.protocol.NodeUsage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class HostUsageTest {

  @TempDir Path dir;

  private static final String MEMINFO =
      "MemTotal:       32768000 kB\nMemFree:         1000000 kB\nMemAvailable:   20480000 kB\n";

  private static String stat(long user, long system, long idle, long iowait) {
    return "cpu  "
        + user
        + " 0 "
        + system
        + " "
        + idle
        + " "
        + iowait
        + " 0 0 0 0 0\ncpu0 1 2 3 4 5 6 7 8 9 10\nintr 12345\n";
  }

  private HostUsage usage(Path stat, Path meminfo, Path online) {
    return new HostUsage(stat, meminfo, online, dir, () -> 99);
  }

  @Test
  void theCpuShareIsTheBusyTimeSinceTheLastSampleAndTheFirstHasNone() throws IOException {
    Path stat = Files.writeString(dir.resolve("stat"), stat(100, 100, 700, 100));
    Path meminfo = Files.writeString(dir.resolve("meminfo"), MEMINFO);
    Path online = Files.writeString(dir.resolve("online"), "0-15\n");
    HostUsage usage = usage(stat, meminfo, online);

    NodeUsage first = usage.sample();
    assertNull(first.cpuBusyPercent(), "nothing to compare the first sample with");
    assertEquals(16, first.cpuCount());
    assertEquals(32768000L * 1024, first.memoryTotalBytes());
    assertEquals(20480000L * 1024, first.memoryAvailableBytes());

    // 400 more ticks, of which 100 idle and 0 iowait: 75% busy.
    Files.writeString(stat, stat(250, 250, 800, 100));
    assertEquals(75.0, usage.sample().cpuBusyPercent());

    // No time passed: no share rather than a division by zero.
    assertNull(usage.sample().cpuBusyPercent());
  }

  @Test
  void theDiskIsTheFilesystemUnderTheStateDirectory() {
    NodeUsage sample = usage(dir.resolve("missing-stat"), dir.resolve("missing"), null).sample();
    assertNotNull(sample.diskTotalBytes());
    assertNotNull(sample.diskUsedBytes());
    assertTrue(sample.diskUsedBytes() <= sample.diskTotalBytes());
  }

  @Test
  void anUnreadableSourceReadsAsNullAndNeverThrows() {
    NodeUsage sample =
        new HostUsage(dir.resolve("no-stat"), dir.resolve("no-meminfo"), null, null, () -> 4)
            .sample();
    assertEquals(new NodeUsage(null, null, null, null, null, null), sample);
  }

  @Test
  void theCpuLineIsUserThroughStealAndIdleIsIdlePlusIowait() {
    assertArrayEquals(
        new long[] {1 + 2 + 3 + 4 + 5 + 6 + 7 + 8, 4 + 5},
        HostUsage.cpuTimes("cpu  1 2 3 4 5 6 7 8 9 10\n"));
    assertArrayEquals(new long[] {10, 4}, HostUsage.cpuTimes("cpu 1 2 3 4\n"));
    assertNull(HostUsage.cpuTimes("cpu0 1 2 3 4 5\n"));
    assertNull(HostUsage.cpuTimes("cpu 1 x 3 4 5\n"));
    assertNull(HostUsage.cpuTimes(null));
  }

  @Test
  void theShareIsRoundedToOneDecimal() {
    assertEquals(33.3, HostUsage.busyPercent(new long[] {0, 0}, new long[] {3, 2}));
    assertEquals(0.0, HostUsage.busyPercent(new long[] {0, 0}, new long[] {10, 10}));
    assertNull(HostUsage.busyPercent(new long[] {10, 5}, new long[] {10, 5}));
  }
}
