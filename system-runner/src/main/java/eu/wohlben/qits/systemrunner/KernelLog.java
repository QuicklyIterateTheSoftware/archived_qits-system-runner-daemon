package eu.wohlben.qits.systemrunner;

import eu.wohlben.qits.runner.toolkit.NodeRecord;
import eu.wohlben.qits.runner.toolkit.NodeRecords;
import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jboss.logging.Logger;

/**
 * The node kernel's OOM-killer and fatal-fault lines, shipped to the target's own bucket in
 * qits-observability (qits-3206): the kernel's own account of which process it killed for memory,
 * in which docker cgroup, or which one segfaulted — what neither docker's {@code oom} event nor a
 * lease's exit code says. Only those lines: {@link #MATCHES}; the rest of the kernel log stays on
 * the node.
 *
 * <p><b>Best effort, by design.</b> The runner's container has {@code /dev/kmsg} only where the
 * node has the device and the toolkit handed it over; an unprivileged LXC often has none, and a runner
 * started before qits-3206 had none. A device that cannot be opened or read — no such file,
 * permission denied, operation not permitted — is one INFO line naming the path and the reason, and
 * another open every {@link #RETRY}, logged again only when the reason changes or it succeeds.
 * Docker events are another thread and never wait on this one.
 *
 * <p><b>The format</b>: each {@code read()} of {@code /dev/kmsg} returns one record, {@code
 * "<prio>,<seq>,<timestamp_us>,<flags>[,…];<message>\n"}, then continuation lines that start with a
 * space ({@code " SUBSYSTEM=…"}), which are ignored. The same parser reads a regular file holding
 * several records — every suite does — and on its end polls for appended data. {@code EPIPE} means
 * the ring buffer overran the reader, which keeps reading from the oldest record left.
 *
 * <p><b>Time.</b> The record's timestamp is microseconds since boot. Boot is now minus {@code
 * /proc/uptime}, taken at each open; a record that arrives after the reader had waited a second or
 * more is live, so it is stamped now and the boot offset re-derived from it — which corrects the
 * drift a suspended host's monotonic clock leaves. No record is stamped in the future.
 *
 * <p><b>Nothing twice across restarts.</b> An open of {@code /dev/kmsg} starts at the oldest record
 * in the ring, so the boot id and the sequence number of the last shipped record are kept in the
 * state directory ({@value #CURSOR}); with the same boot id, records up to that number are skipped,
 * and a new boot starts afresh.
 *
 * <p><b>The lease a kill hit</b> (qits-3739): a line whose cgroup is one of this runner's lease
 * containers also carries {@code qits.lease.id}, as that container's docker events do — so the
 * kernel's own account of a kill is found by the lease it hit, not only by a container id nobody
 * has at hand. The containers are the ones the last look listed ({@link
 * MemorySampler#leaseOfContainer}); a container made since is shipped without it. A line whose
 * cgroup is the target's builder — a {@code RUN} step of a lease's image build, {@code
 * …/docker-<builder>.scope/buildkit/<exec id>} — names the leases that may have had a build in it
 * ({@link MemorySampler#leasesOfContainer}): {@code qits.lease.id} when that is one lease, {@code
 * qits.lease.ids} (comma-separated) when it is several, and {@code buildkit.exec.id}, the step's
 * own id, whenever the cgroup is below a {@code buildkit} one.
 */
final class KernelLog {

  private static final Logger LOG = Logger.getLogger(KernelLog.class);

  /** What a shipped line contains: an OOM kill or a fatal fault, the kernel's own words. */
  static final List<String> MATCHES =
      List.of(
          "Out of memory",
          "oom-kill:",
          "Killed process",
          "invoked oom-killer",
          "segfault at",
          "general protection fault");

  static final String KIND = "kernel";

  /** The state directory's file: this boot's id and the last shipped sequence number. */
  static final String CURSOR = "kernel-log.cursor";

  /** How long an unreadable device waits before the next open. */
  static final Duration RETRY = Duration.ofMinutes(10);

  /** How often a regular file is asked again past its end. */
  static final Duration POLL = Duration.ofSeconds(1);

  /** A record arriving after this long a wait is live: stamped now. */
  static final Duration LIVE_AFTER = Duration.ofSeconds(1);

  /** One read: at least a whole record, whose text the kernel caps well below it. */
  static final int BUFFER = 16 * 1024;

  /** A partial line longer than this is not a record of a regular file, and is dropped. */
  private static final int PENDING_MAX = 64 * 1024;

  private static final Pattern DOCKER_CGROUP =
      Pattern.compile("(?:docker-([0-9a-f]{64})\\.scope|/docker/([0-9a-f]{64}))");

  /** A BuildKit step's cgroup below its builder's: {@code …/buildkit/<exec id>} (qits-3739). */
  private static final Pattern BUILDKIT_STEP = Pattern.compile("/buildkit/([0-9A-Za-z_-]+)");

  interface Sleeper {
    void sleep(Duration duration) throws InterruptedException;
  }

  private final Optional<Path> device;
  private final Path uptime;
  private final Path bootIdFile;
  private final StateFile cursor;
  private final NodeRecords records;
  private final Clock clock;
  private final Sleeper sleeper;
  private final Duration retry;
  private final Duration poll;
  private final Function<String, List<String>> leaseOf;

  private volatile boolean closed;
  private Thread thread;

  // The reader thread's alone.
  private String lastReason;
  private boolean cursorFailing;
  private String bootId = "";
  private long lastSeq = -1;
  private long bootNanos = -1;

  KernelLog(
      KernelLogSettings settings,
      Path stateDir,
      NodeRecords records,
      Clock clock,
      Sleeper sleeper,
      Duration retry,
      Duration poll) {
    this(settings, stateDir, records, clock, sleeper, retry, poll, id -> List.of());
  }

  /**
   * The same, naming the leases a kill in a line's container is theirs by {@code leaseOf}
   * (qits-3739): a lease container's own lease, the builder's possible ones.
   */
  KernelLog(
      KernelLogSettings settings,
      Path stateDir,
      NodeRecords records,
      Clock clock,
      Sleeper sleeper,
      Duration retry,
      Duration poll,
      Function<String, List<String>> leaseOf) {
    this.leaseOf = leaseOf;
    this.device = settings.device();
    this.uptime = settings.uptime();
    this.bootIdFile = settings.bootId();
    this.cursor = new StateFile(stateDir.resolve(CURSOR));
    this.records = records;
    this.clock = clock;
    this.sleeper = sleeper;
    this.retry = retry;
    this.poll = poll;
  }

  /** Start the reader on a daemon thread of its own unless it is off; once only. */
  synchronized void start() {
    if (thread != null || closed) {
      return;
    }
    if (device.isEmpty()) {
      LOG.infof(
          "system-runner does not read the kernel log: %s is empty",
          SystemRunnerIdentity.IDENTITY.env(KernelLogSettings.KMSG));
      return;
    }
    thread = new Thread(this::runSafely, "system-runner-kernel-log");
    thread.setDaemon(true);
    thread.start();
  }

  /**
   * Stop the reader. A read blocked on the device cannot be interrupted, so this waits only a
   * moment: the thread is a daemon and never holds the process.
   */
  void close() {
    closed = true;
    Thread t;
    synchronized (this) {
      t = thread;
    }
    if (t == null) {
      return;
    }
    t.interrupt();
    try {
      t.join(500);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private void runSafely() {
    try {
      run();
    } catch (InterruptedException e) {
      // closing
    } catch (RuntimeException | Error e) {
      LOG.warnf("system-runner stopped reading the kernel log: %s", e.toString());
    }
  }

  /** Open, read until it fails, wait {@link #retry}, again — until {@link #close}. */
  void run() throws InterruptedException {
    Path path = device.orElseThrow();
    while (!closed) {
      try (InputStream in = new FileInputStream(path.toFile())) {
        opened(path);
        readFrom(in);
        return;
      } catch (IOException e) {
        if (closed) {
          return;
        }
        String reason = reason(e);
        if (!reason.equals(lastReason)) {
          lastReason = reason;
          LOG.infof(
              "system-runner does not read the kernel log at %s: %s; it tries again every %d"
                  + " minutes",
              path, reason, retry.toMinutes());
        }
      }
      sleeper.sleep(retry);
    }
  }

  /** Boot time, boot id and the kept sequence number, taken at each open. */
  private void opened(Path path) {
    if (lastReason != null || bootId.isEmpty()) {
      LOG.infof("system-runner reads the kernel log at %s", path);
    }
    lastReason = null;
    bootNanos = bootNanos();
    String id = read(bootIdFile).orElse("");
    if (!id.equals(bootId)) {
      bootId = id;
      lastSeq = keptSeq(id);
    }
  }

  private long keptSeq(String id) {
    Optional<String> kept = cursor.read();
    if (id.isEmpty() || kept.isEmpty()) {
      return -1;
    }
    String[] f = kept.get().split("\\s+");
    if (f.length != 2 || !f[0].equals(id)) {
      return -1;
    }
    try {
      return Long.parseLong(f[1]);
    } catch (NumberFormatException e) {
      return -1;
    }
  }

  /** Now minus {@code /proc/uptime}'s first figure; -1 when it cannot be read. */
  private long bootNanos() {
    Optional<String> text = read(uptime);
    if (text.isEmpty()) {
      return -1;
    }
    try {
      double seconds = Double.parseDouble(text.get().split("\\s+")[0]);
      return nowNanos() - (long) (seconds * 1_000_000_000L);
    } catch (RuntimeException e) {
      return -1;
    }
  }

  /** Read records off an open device or file until {@link #close}; a failure but EPIPE throws. */
  void readFrom(InputStream in) throws IOException, InterruptedException {
    byte[] buffer = new byte[BUFFER];
    ByteArrayOutputStream pending = new ByteArrayOutputStream();
    long idleSince = -1;
    while (!closed) {
      long before = nowNanos();
      int n;
      try {
        n = in.read(buffer);
      } catch (IOException e) {
        if (brokenPipe(e)) {
          continue;
        }
        throw e;
      }
      if (n < 0) {
        if (idleSince < 0) {
          idleSince = before;
        }
        sleeper.sleep(poll);
        continue;
      }
      long waitedFrom = idleSince >= 0 ? idleSince : before;
      idleSince = -1;
      boolean live = nowNanos() - waitedFrom >= LIVE_AFTER.toNanos();
      pending.write(buffer, 0, n);
      live = lines(pending, live);
    }
  }

  /** Every whole line of {@code pending}, the first of them live if {@code live}; the rest kept. */
  private boolean lines(ByteArrayOutputStream pending, boolean live) {
    byte[] bytes = pending.toByteArray();
    int start = 0;
    for (int i = 0; i < bytes.length; i++) {
      if (bytes[i] == '\n') {
        String line = new String(bytes, start, i - start, StandardCharsets.UTF_8);
        if (record(line, live)) {
          live = false;
        }
        start = i + 1;
      }
    }
    pending.reset();
    if (bytes.length - start <= PENDING_MAX) {
      pending.write(bytes, start, bytes.length - start);
    }
    return live;
  }

  /** One line: a record handled (shipped or not) answers true; a continuation or junk, false. */
  boolean record(String line, boolean live) {
    Optional<Parsed> parsed = parse(line);
    if (parsed.isEmpty()) {
      return false;
    }
    Parsed p = parsed.get();
    long now = nowNanos();
    long at;
    if (live) {
      bootNanos = now - p.timestampMicros() * 1_000L;
      at = now;
    } else {
      at = bootNanos < 0 ? now : Math.min(now, bootNanos + p.timestampMicros() * 1_000L);
    }
    if (p.seq() <= lastSeq || !matches(p.message())) {
      return true;
    }
    records.ship(nodeRecord(p, at, leaseOf));
    lastSeq = p.seq();
    if (!bootId.isEmpty()) {
      keep();
    }
    return true;
  }

  private void keep() {
    Optional<String> failed = cursor.write(bootId + " " + lastSeq);
    if (failed.isPresent() && !cursorFailing) {
      cursorFailing = true;
      LOG.warnf(
          "system-runner could not keep its place in the kernel log in %s: %s",
          cursor.path(), failed.get());
    } else if (failed.isEmpty()) {
      cursorFailing = false;
    }
  }

  /** A record's header and text. */
  record Parsed(int priority, long seq, long timestampMicros, String message) {}

  /** A {@code /dev/kmsg} record line, or empty for a continuation line or anything else. */
  static Optional<Parsed> parse(String line) {
    if (line == null || line.isEmpty() || line.startsWith(" ")) {
      return Optional.empty();
    }
    int semi = line.indexOf(';');
    if (semi < 0) {
      return Optional.empty();
    }
    String[] header = line.substring(0, semi).split(",", -1);
    if (header.length < 3) {
      return Optional.empty();
    }
    try {
      int priority = Integer.parseInt(header[0].strip());
      long seq = Long.parseLong(header[1].strip());
      long timestamp = Long.parseLong(header[2].strip());
      if (priority < 0 || seq < 0 || timestamp < 0) {
        return Optional.empty();
      }
      return Optional.of(new Parsed(priority, seq, timestamp, line.substring(semi + 1)));
    } catch (NumberFormatException e) {
      return Optional.empty();
    }
  }

  static boolean matches(String message) {
    for (String match : MATCHES) {
      if (message.contains(match)) {
        return true;
      }
    }
    return false;
  }

  /** The docker container a message's cgroup names, or empty. */
  static Optional<String> containerId(String message) {
    Matcher m = DOCKER_CGROUP.matcher(message);
    if (!m.find()) {
      return Optional.empty();
    }
    return Optional.of(m.group(1) != null ? m.group(1) : m.group(2));
  }

  /** The BuildKit step a message's cgroup names ({@code …/buildkit/<exec id>}), or empty. */
  static Optional<String> buildkitExecId(String message) {
    Matcher m = BUILDKIT_STEP.matcher(message);
    return m.find() ? Optional.of(m.group(1)) : Optional.empty();
  }

  /**
   * WARN, the kernel's text, its sequence and priority, the container when it names one, the
   * BuildKit step when its cgroup is one, and the leases {@code leaseOf} names for that container
   * (qits-3739): {@code qits.lease.id} for one, {@code qits.lease.ids} for several.
   */
  static NodeRecord nodeRecord(Parsed p, long epochNanos, Function<String, List<String>> leaseOf) {
    Map<String, String> attributes = new LinkedHashMap<>();
    attributes.put(ContainerEvents.RECORD_KIND, KIND);
    attributes.put("kernel.seq", Long.toString(p.seq()));
    attributes.put("kernel.priority", Integer.toString(p.priority()));
    Optional<String> container = containerId(p.message());
    container.ifPresent(id -> attributes.put("container.id", id));
    if (container.isPresent()) {
      buildkitExecId(p.message()).ifPresent(id -> attributes.put("buildkit.exec.id", id));
    }
    List<String> leases = container.map(leaseOf).orElse(List.of());
    if (leases.size() == 1) {
      attributes.put("qits.lease.id", leases.get(0));
    } else if (leases.size() > 1) {
      attributes.put("qits.lease.ids", String.join(",", leases));
    }
    return new NodeRecord(epochNanos, NodeRecord.Level.WARN, p.message(), attributes);
  }

  /** Why an open or read failed, in the system's words: {@code No such file or directory}. */
  static String reason(IOException e) {
    String message = String.valueOf(e.getMessage());
    int open = message.lastIndexOf(" (");
    if (open >= 0 && message.endsWith(")")) {
      return message.substring(open + 2, message.length() - 1);
    }
    return message;
  }

  private static boolean brokenPipe(IOException e) {
    return e.getMessage() != null && e.getMessage().contains("Broken pipe");
  }

  private static Optional<String> read(Path file) {
    try {
      return Optional.of(Files.readString(file, StandardCharsets.UTF_8).strip());
    } catch (IOException | RuntimeException e) {
      return Optional.empty();
    }
  }

  private long nowNanos() {
    Instant now = clock.instant();
    return now.getEpochSecond() * 1_000_000_000L + now.getNano();
  }
}
