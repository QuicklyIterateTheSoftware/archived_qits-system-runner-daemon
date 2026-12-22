package eu.wohlben.qits.systemrunner;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.LongPredicate;
import java.util.stream.Stream;
import org.jboss.logging.Logger;

/**
 * Logs every docker call that takes long, once, when it is over: its verb and how long it took
 * (qits-4386). The calls are forked in several places, most of them in the toolkit and the driver,
 * so this does not time each call but watches the runner's own child processes, once a second; a
 * time is therefore exact to about a second. An event stream, a sign-in and the watcher of a lease's
 * command ({@code quiet}) are open for as long as they are wanted and are never logged. Only the verb is
 * read off a command line, as its arguments may hold secrets.
 */
final class SlowDockerCalls implements AutoCloseable {

  private static final Logger LOG = Logger.getLogger(SlowDockerCalls.class);

  static final Duration SLOW = Duration.ofSeconds(5);
  static final Duration EVERY = Duration.ofSeconds(1);

  /** The commands whose second word is part of the verb. */
  private static final Set<String> GROUPS =
      Set.of("image", "volume", "network", "container", "system", "builder", "buildx", "service");

  /** A child process: its verb, null for one that is not logged, and when it was first seen. */
  private record Call(String verb, long since) {}

  private final String binary;
  private final LongPredicate quiet;
  private final Duration slow;
  private final Map<Long, Call> calls = new HashMap<>();
  private final ScheduledExecutorService thread =
      Executors.newSingleThreadScheduledExecutor(
          r -> {
            Thread t = new Thread(r, "system-runner-slow-docker");
            t.setDaemon(true);
            return t;
          });

  SlowDockerCalls(String binary, LongPredicate quiet, Duration slow, Duration every) {
    this.binary = binary;
    this.quiet = quiet;
    this.slow = slow;
    thread.scheduleWithFixedDelay(
        this::look, every.toMillis(), every.toMillis(), TimeUnit.MILLISECONDS);
  }

  private void look() {
    try {
      long now = System.nanoTime();
      Set<Long> alive = new HashSet<>();
      try (Stream<ProcessHandle> children = ProcessHandle.current().children()) {
        children.forEach(child -> alive.add(child.pid()));
      }
      for (long pid : alive) {
        Call call = calls.computeIfAbsent(pid, ignored -> new Call(verbOf(pid), now));
        // asked at every look: a watcher is only known to be one a moment after it was started
        if (call.verb() != null && quiet.test(pid)) {
          calls.put(pid, new Call(null, call.since()));
        }
      }
      calls.entrySet().removeIf(
          e -> {
            if (alive.contains(e.getKey())) {
              return false;
            }
            Duration took = Duration.ofNanos(now - e.getValue().since());
            if (e.getValue().verb() != null && took.compareTo(slow) >= 0) {
              LOG.infof(
                  "system-runner's docker %s took %d s", e.getValue().verb(), took.toSeconds());
            }
            return true;
          });
    } catch (RuntimeException | LinkageError e) {
      // A log line is not worth more than this: the watch ends, the runner goes on.
      LOG.infof("system-runner does not log slow docker calls: %s", e);
      thread.shutdown();
    }
  }

  private String verbOf(long pid) {
    try {
      byte[] line = Files.readAllBytes(Path.of("/proc", Long.toString(pid), "cmdline"));
      return verb(binary, new String(line, StandardCharsets.UTF_8).split("\0"));
    } catch (java.io.IOException gone) {
      return null;
    }
  }

  /** {@code run}, {@code volume create}, ...; null when {@code argv} is no docker call to log. */
  static String verb(String binary, String[] argv) {
    int at = 0;
    // a script that stands in for docker has its interpreter before it
    while (at < argv.length && at < 2 && !argv[at].equals(binary) && !argv[at].endsWith("/docker")) {
      at++;
    }
    if (at >= argv.length || at == 2) {
      return null;
    }
    at++;
    if (at < argv.length && argv[at].equals("--config")) {
      at += 2;
    }
    if (at >= argv.length || !argv[at].matches("[a-z]+") || argv[at].equals("events")) {
      return null;
    }
    if (argv[at].equals("run") && Arrays.asList(argv).contains("-i")) {
      return null; // a sign-in: it waits for a person
    }
    boolean two =
        GROUPS.contains(argv[at]) && at + 1 < argv.length && argv[at + 1].matches("[a-z]+");
    return two ? argv[at] + " " + argv[at + 1] : argv[at];
  }

  @Override
  public void close() {
    thread.shutdown();
  }
}
