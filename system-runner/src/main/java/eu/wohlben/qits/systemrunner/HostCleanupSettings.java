package eu.wohlben.qits.systemrunner;

import eu.wohlben.qits.runner.toolkit.RunnerIdentity;
import java.time.Duration;
import java.time.format.DateTimeParseException;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jboss.logging.Logger;

/**
 * How gently the host cleanup touches docker (qits-4367), parsed by {@link Main} beside the other
 * settings from the same environment. On 2026-12-22 a 13.4 GB image removal on ws-proof held
 * docker's image store for four minutes while a large image build ran on the same disk, and docker
 * answered nothing in that time:
 *
 * <ul>
 *   <li>{@code QITS_SYSTEM_RUNNER_GC_BUSY_IMAGE_SIZE}: an image larger than this is not removed by
 *       {@code GC_IMAGES} while an image build lease runs on the node; it is kept {@code BUSY} and
 *       the next pass takes it. {@value #DEFAULT_BUSY_IMAGE_SIZE} (decimal, as docker prints
 *       sizes) when unset; {@code 0} holds back every image while a build runs;
 *   <li>{@code QITS_SYSTEM_RUNNER_GC_REMOVAL_PAUSE}: the pause between two image removals of one
 *       pass, PT10S when unset;
 *   <li>{@code QITS_SYSTEM_RUNNER_DISK_USAGE_BACKOFF}: after a {@code docker system df} that timed
 *       out, how long {@code DISK_USAGE} answers at once without asking docker again. PT1H when
 *       unset; {@code PT0S} is off.
 * </ul>
 *
 * <p>A duration is ISO-8601 ({@code PT10S}) or whole seconds ({@code 10}); a size is bytes, with
 * an optional unit ({@code 1GB}, {@code 512MiB}). An unreadable value is the default with one WARN,
 * never a refusal to start: none of these makes the runner unsafe, only less gentle.
 */
record HostCleanupSettings(long busyImageBytes, Duration removalPause, Duration diskUsageBackoff) {

  private static final Logger LOG = Logger.getLogger(HostCleanupSettings.class);

  static final String GC_BUSY_IMAGE_SIZE = "GC_BUSY_IMAGE_SIZE";
  static final String GC_REMOVAL_PAUSE = "GC_REMOVAL_PAUSE";
  static final String DISK_USAGE_BACKOFF = "DISK_USAGE_BACKOFF";

  static final String DEFAULT_BUSY_IMAGE_SIZE = "1GB";

  static final HostCleanupSettings DEFAULTS =
      new HostCleanupSettings(1_000_000_000L, Duration.ofSeconds(10), Duration.ofHours(1));

  private static final Pattern SIZE =
      Pattern.compile("^([0-9]+(?:\\.[0-9]+)?)\\s*(b|kb|mb|gb|tb|kib|mib|gib|tib)?$");

  HostCleanupSettings {
    if (busyImageBytes < 0 || removalPause.isNegative() || diskUsageBackoff.isNegative()) {
      throw new IllegalArgumentException("host cleanup settings are never negative");
    }
  }

  /** The three out of {@code env}: unset, blank or unreadable is each one's default. */
  static HostCleanupSettings parse(RunnerIdentity identity, Function<String, String> env) {
    return new HostCleanupSettings(
        read(identity, env, GC_BUSY_IMAGE_SIZE, HostCleanupSettings::size, DEFAULTS.busyImageBytes),
        read(identity, env, GC_REMOVAL_PAUSE, HostCleanupSettings::duration, DEFAULTS.removalPause),
        read(
            identity,
            env,
            DISK_USAGE_BACKOFF,
            HostCleanupSettings::duration,
            DEFAULTS.diskUsageBackoff));
  }

  private static <T> T read(
      RunnerIdentity identity,
      Function<String, String> env,
      String key,
      Function<String, Optional<T>> reader,
      T fallback) {
    String raw = env.apply(identity.env(key));
    if (raw == null || raw.isBlank()) {
      return fallback;
    }
    Optional<T> parsed = reader.apply(raw.strip());
    if (parsed.isEmpty()) {
      LOG.warnf(
          "system-runner cannot read %s=%s: it is %s", identity.env(key), raw, fallback);
    }
    return parsed.orElse(fallback);
  }

  /** {@code 1GB}, {@code 512MiB}, {@code 2000000000}; empty when unreadable or negative. */
  static Optional<Long> size(String raw) {
    Matcher matcher = SIZE.matcher(raw.strip().toLowerCase(Locale.ROOT));
    if (!matcher.matches()) {
      return Optional.empty();
    }
    String unit = matcher.group(2) == null ? "b" : matcher.group(2);
    double factor =
        switch (unit) {
          case "kb" -> 1e3;
          case "mb" -> 1e6;
          case "gb" -> 1e9;
          case "tb" -> 1e12;
          case "kib" -> 1024d;
          case "mib" -> 1024d * 1024;
          case "gib" -> 1024d * 1024 * 1024;
          case "tib" -> 1024d * 1024 * 1024 * 1024;
          default -> 1d;
        };
    return Optional.of(Math.round(Double.parseDouble(matcher.group(1)) * factor));
  }

  /** {@code PT10S}, {@code PT1H} or whole seconds; empty when unreadable or negative. */
  static Optional<Duration> duration(String raw) {
    String value = raw.strip();
    try {
      Duration parsed =
          value.chars().allMatch(Character::isDigit)
              ? Duration.ofSeconds(Long.parseLong(value))
              : Duration.parse(value.toUpperCase(Locale.ROOT));
      return parsed.isNegative() ? Optional.empty() : Optional.of(parsed);
    } catch (DateTimeParseException | NumberFormatException unreadable) {
      return Optional.empty();
    }
  }
}
