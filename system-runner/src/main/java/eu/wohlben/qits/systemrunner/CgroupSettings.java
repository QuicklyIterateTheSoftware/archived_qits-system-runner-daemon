package eu.wohlben.qits.systemrunner;

import eu.wohlben.qits.runner.toolkit.RunnerIdentity;
import java.nio.file.Path;
import java.util.function.Function;

/**
 * Where the runner reads the node's memory facts from (qits-1818), parsed by {@link Main} beside
 * {@link ExternalVolumes} from the same environment:
 *
 * <ul>
 *   <li>{@code QITS_SYSTEM_RUNNER_HOST_CGROUP}: the node's cgroup v2 tree, bound read-only into the
 *       runner's container by its install line, {@value #DEFAULT_HOST_CGROUP} when unset. Its root
 *       {@code memory.events} is the node's OOM counter inside an LXC; the lease containers'
 *       cgroups are below it. Not there — an install line from before the bind — and every
 *       cgroup-derived fact is null;
 *   <li>{@code QITS_SYSTEM_RUNNER_VMSTAT}: the kernel's counters, {@value #DEFAULT_VMSTAT} when
 *       unset. Not namespaced, so any container reads the host kernel's {@code oom_kill}.
 * </ul>
 *
 * <p>Neither is validated: a path that is not there is the same answer as no tree, never a refusal
 * to start.
 *
 * <p>{@code cpuOnline} is where the node's online CPUs are read (qits-3958), {@value
 * #DEFAULT_CPU_ONLINE}; it has no env var. Null means "do not read a CPU count", not even the
 * JVM's: the two-path constructor, for a test that compares the node's facts exactly.
 */
record CgroupSettings(Path hostCgroup, Path vmstat, Path cpuOnline) {

  static final String HOST_CGROUP = "HOST_CGROUP";
  static final String VMSTAT = "VMSTAT";

  static final String DEFAULT_HOST_CGROUP = "/qits/host-cgroup";
  static final String DEFAULT_VMSTAT = "/proc/vmstat";
  static final String DEFAULT_CPU_ONLINE = "/sys/devices/system/cpu/online";

  static final CgroupSettings DEFAULTS =
      new CgroupSettings(
          Path.of(DEFAULT_HOST_CGROUP), Path.of(DEFAULT_VMSTAT), Path.of(DEFAULT_CPU_ONLINE));

  /** Settings that read no CPU count (see the class doc). */
  CgroupSettings(Path hostCgroup, Path vmstat) {
    this(hostCgroup, vmstat, null);
  }

  /** The two out of {@code env}; {@code null} and blank both mean the default. */
  static CgroupSettings parse(RunnerIdentity identity, Function<String, String> env) {
    return new CgroupSettings(
        path(env.apply(identity.env(HOST_CGROUP)), DEFAULT_HOST_CGROUP),
        path(env.apply(identity.env(VMSTAT)), DEFAULT_VMSTAT),
        Path.of(DEFAULT_CPU_ONLINE));
  }

  private static Path path(String raw, String fallback) {
    return Path.of(raw == null || raw.isBlank() ? fallback : raw.strip());
  }

  /**
   * {@code meminfo}, read from {@link #vmstat}'s own directory (qits-2362): both are the kernel's
   * counters under the same proc root ({@code /proc} by default), and {@code MemTotal} needs no
   * env var of its own to say where it lives.
   */
  Path meminfo() {
    return vmstat.resolveSibling("meminfo");
  }

  /**
   * {@code pressure/memory}, below {@link #vmstat}'s own directory (qits-2844): PSI lives at
   * {@code /proc/pressure/memory} by default, needing no env var of its own either. Read from
   * inside the runner's own container it still answers the physical host's pressure, because
   * {@code /proc/pressure} is not namespaced.
   */
  Path pressureMemory() {
    return pressure("memory");
  }

  /** The physical host's PSI file of {@code resource}: {@code memory}, {@code cpu} or {@code io}. */
  Path pressure(String resource) {
    return vmstat.resolveSibling("pressure").resolve(resource);
  }

  /**
   * {@code loadavg}, read from {@link #vmstat}'s own directory (qits-3958), {@code /proc/loadavg}
   * by default. Not namespaced: inside the runner's own container it is the host's load.
   */
  Path loadavg() {
    return vmstat.resolveSibling("loadavg");
  }
}
