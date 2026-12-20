package eu.wohlben.qits.systemrunner;

import eu.wohlben.qits.containers.driver.docker.DockerArgv;
import eu.wohlben.qits.runner.toolkit.RunnerDocker;
import eu.wohlben.qits.runner.toolkit.RunnerIdentity;
import java.io.IOException;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Locale;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jboss.logging.Logger;

/**
 * Whether a <b>speculative</b> pull still fits on the node's disk (qits-4266): a warm pull ({@code
 * estate.warmImages}) or the pre-pull at the {@code Ack}, which nobody waits on. On 2026-12-20 the
 * platform host's docker store took the last free gigabytes and every Postgres there refused
 * writes; a pull that would leave less than the <b>reserve</b> free is not started.
 *
 * <ul>
 *   <li><b>Free</b> is the filesystem under the runner's state directory — the state volume in
 *       docker's data root, the same reading the {@code usage} frame reports ({@link HostUsage}).
 *   <li><b>The image's size</b> is estimated from the node itself: the largest image of the same
 *       repository already here ({@code docker image inspect --format {{.Size}}}), since a slot
 *       image's next version is about the size of its last. With none here, {@link
 *       #UNKNOWN_IMAGE_BYTES}. A layer the node already holds is counted again: the estimate errs
 *       on the side of the disk.
 *   <li><b>The reserve</b> is the larger of a byte figure and a share of the disk: {@code
 *       QITS_SYSTEM_RUNNER_PULL_RESERVE}, for example {@code 20GiB,15%} (the default), {@code
 *       30GiB}, {@code 10%} or {@code 0} (off). A value that cannot be read is the default, with
 *       one WARN.
 * </ul>
 *
 * <p>A refused pull is logged once per image with the figures, WARN, and once more, INFO, when the
 * image fits again. A disk that cannot be read refuses nothing: the guard is a belt, never a reason
 * to stop warming a node whose disk it cannot see. A lease's own pull is never asked here: the
 * lease needs the image, and refusing it would fail the lease instead of the disk.
 */
final class PullRoom {

  private static final Logger LOG = Logger.getLogger(PullRoom.class);

  /** The variable's suffix: {@code QITS_SYSTEM_RUNNER_PULL_RESERVE}. */
  static final String PULL_RESERVE = "PULL_RESERVE";

  static final long GIB = 1024L * 1024 * 1024;

  /** What an image is taken to be when none of its repository is on the node. */
  static final long UNKNOWN_IMAGE_BYTES = 5 * GIB;

  /** The reserve when nothing is set: 20 GiB or 15 % of the disk, whichever is larger. */
  static final Reserve DEFAULT_RESERVE = new Reserve(20 * GIB, 15);

  private static final Pattern BYTES =
      Pattern.compile("(\\d+(?:\\.\\d+)?)\\s*(b|k|kb|kib|m|mb|mib|g|gb|gib|t|tb|tib)?");
  private static final Pattern PERCENT = Pattern.compile("(\\d+(?:\\.\\d+)?)\\s*%");

  /**
   * The free space a speculative pull must leave: the larger of {@code bytes} and {@code percent}
   * of the disk. Both 0 is off.
   */
  record Reserve(long bytes, double percent) {

    static final Reserve OFF = new Reserve(0, 0);

    /** The reserve on a disk of {@code totalBytes}. */
    long of(long totalBytes) {
      return Math.max(bytes, (long) (totalBytes * (percent / 100.0)));
    }

    boolean off() {
      return bytes <= 0 && percent <= 0;
    }

    /** {@code 20.0 GiB or 15%}, as the log line says it. */
    String spelled() {
      return gib(bytes) + " or " + trim(percent) + "%";
    }

    /** {@code …_PULL_RESERVE} out of {@code env}: unset or unreadable is the default. */
    static Reserve parse(RunnerIdentity identity, Function<String, String> env) {
      String raw = env.apply(identity.env(PULL_RESERVE));
      if (raw == null || raw.isBlank()) {
        return DEFAULT_RESERVE;
      }
      Optional<Reserve> parsed = read(raw);
      if (parsed.isEmpty()) {
        LOG.warnf(
            "system-runner cannot read %s=%s (for example 20GiB,15%%): the pull reserve is %s",
            identity.env(PULL_RESERVE), raw, DEFAULT_RESERVE.spelled());
        return DEFAULT_RESERVE;
      }
      return parsed.get();
    }

    /** {@code 20GiB,15%}, {@code 30GiB}, {@code 10%}, {@code 0}; empty when unreadable. */
    static Optional<Reserve> read(String raw) {
      long bytes = 0;
      double percent = 0;
      for (String part : raw.split(",", -1)) {
        String p = part.strip().toLowerCase(Locale.ROOT);
        if (p.isEmpty()) {
          return Optional.empty();
        }
        Matcher share = PERCENT.matcher(p);
        if (share.matches()) {
          percent = Double.parseDouble(share.group(1));
          if (percent > 100) {
            return Optional.empty();
          }
          continue;
        }
        Matcher size = BYTES.matcher(p);
        if (!size.matches()) {
          return Optional.empty();
        }
        bytes = (long) (Double.parseDouble(size.group(1)) * unit(size.group(2)));
      }
      return Optional.of(new Reserve(bytes, percent));
    }

    private static long unit(String unit) {
      if (unit == null) {
        return 1;
      }
      return switch (unit) {
        case "k", "kb", "kib" -> 1024L;
        case "m", "mb", "mib" -> 1024L * 1024;
        case "g", "gb", "gib" -> GIB;
        case "t", "tb", "tib" -> GIB * 1024;
        default -> 1;
      };
    }
  }

  /** The disk the pulls land on: free and total bytes, empty when unreadable. */
  interface Disk {
    OptionalLong free();

    OptionalLong total();

    /** The filesystem under {@code path}, as {@link HostUsage} reads it. */
    static Disk under(Path path) {
      return new Disk() {
        @Override
        public OptionalLong free() {
          return read(path, true);
        }

        @Override
        public OptionalLong total() {
          return read(path, false);
        }
      };
    }

    private static OptionalLong read(Path path, boolean free) {
      if (path == null) {
        return OptionalLong.empty();
      }
      try {
        FileStore store = Files.getFileStore(path);
        long total = store.getTotalSpace();
        if (total <= 0) {
          return OptionalLong.empty();
        }
        return OptionalLong.of(free ? store.getUnallocatedSpace() : total);
      } catch (IOException | RuntimeException unreadable) {
        return OptionalLong.empty();
      }
    }
  }

  private final Disk disk;
  private final Function<String, OptionalLong> sizeOf;
  private final Reserve reserve;

  /** The images refused since they last fitted, so each is logged once. */
  private final Set<String> refused = new HashSet<>();

  /**
   * @param sizeOf the estimated size of an image not on the node; empty when nothing says
   */
  PullRoom(Disk disk, Function<String, OptionalLong> sizeOf, Reserve reserve) {
    this.disk = disk;
    this.sizeOf = sizeOf;
    this.reserve = reserve;
  }

  /** The node's room: the disk under {@code stateDir}, sizes from {@code docker}'s images. */
  static PullRoom of(RunnerDocker docker, Path stateDir, Reserve reserve) {
    return new PullRoom(Disk.under(stateDir), image -> sizeOfRepository(docker, image), reserve);
  }

  Reserve reserve() {
    return reserve;
  }

  /**
   * Whether a speculative pull of {@code image} may start: true unless the free disk less the
   * image's estimated size would fall below the reserve. Logs a refusal once, and the image fitting
   * again once.
   */
  boolean admits(String image) {
    Optional<String> why = refusal(image);
    synchronized (refused) {
      if (why.isPresent()) {
        if (refused.add(image)) {
          LOG.warnf("system-runner does not pull %s ahead of need: %s", image, why.get());
        }
        return false;
      }
      if (refused.remove(image)) {
        LOG.infof("system-runner pulls %s ahead of need again: the disk has room for it", image);
      }
      return true;
    }
  }

  /** Why a speculative pull of {@code image} would cut into the reserve; empty when it fits. */
  Optional<String> refusal(String image) {
    if (reserve.off()) {
      return Optional.empty();
    }
    OptionalLong free = disk.free();
    OptionalLong total = disk.total();
    if (free.isEmpty() || total.isEmpty()) {
      return Optional.empty();
    }
    long size = sizeOf.apply(image).orElse(UNKNOWN_IMAGE_BYTES);
    long keep = reserve.of(total.getAsLong());
    long after = free.getAsLong() - size;
    if (after >= keep) {
      return Optional.empty();
    }
    return Optional.of(
        gib(free.getAsLong())
            + " free of "
            + gib(total.getAsLong())
            + ", less about "
            + gib(size)
            + " for the image, leaves "
            + gib(Math.max(0, after))
            + ", below the pull reserve of "
            + gib(keep)
            + " ("
            + reserve.spelled()
            + ")");
  }

  /**
   * The largest image of {@code image}'s repository on the node, by {@code docker image inspect
   * --format {{.Size}}}; empty when there is none or docker cannot say.
   */
  static OptionalLong sizeOfRepository(RunnerDocker docker, String image) {
    String repository = LeaseImagesPass.repository(image.strip());
    RunnerDocker.Result listed;
    try {
      listed = docker.run(DockerArgv.imageLs(docker.binary(), "{{.Repository}}:{{.Tag}}"));
    } catch (IllegalArgumentException refused) {
      return OptionalLong.empty();
    }
    if (!listed.ok()) {
      return OptionalLong.empty();
    }
    long largest = -1;
    for (String line : listed.stdout().split("\\R")) {
      String ref = line.strip();
      int colon = ref.lastIndexOf(':');
      if (colon <= 0 || ref.endsWith(":<none>") || !ref.substring(0, colon).equals(repository)) {
        continue;
      }
      try {
        RunnerDocker.Result size =
            docker.run(DockerArgv.imageInspectFormat(docker.binary(), ref, "{{.Size}}"));
        if (size.ok()) {
          largest = Math.max(largest, Long.parseLong(size.stdout().strip()));
        }
      } catch (IllegalArgumentException unreadable) {
        // a refused reference, or docker answered no number: the next tag may say
      }
    }
    return largest < 0 ? OptionalLong.empty() : OptionalLong.of(largest);
  }

  /** {@code 22.5 GiB}. */
  static String gib(long bytes) {
    return String.format(Locale.ROOT, "%.1f GiB", bytes / (double) GIB);
  }

  private static String trim(double value) {
    return value == Math.rint(value)
        ? Long.toString((long) value)
        : String.format(Locale.ROOT, "%s", value);
  }
}
