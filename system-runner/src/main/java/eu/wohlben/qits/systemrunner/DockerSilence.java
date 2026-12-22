package eu.wohlben.qits.systemrunner;

import eu.wohlben.qits.containers.driver.ContainersDriver;
import java.time.Duration;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Whether a docker call that failed says anything at all about what it was asked (qits-4383). A
 * docker that did not answer, or is still busy with an earlier call for the same thing, does not:
 * such a call is made again, and never fails a lease.
 *
 * <p>Read off the words, like {@link TargetVolumes#absent}, since a failure reaches the launcher as
 * the reason a volume, a network or the builder is not there, with docker's words at its end.
 */
final class DockerSilence {

  private DockerSilence() {}

  /**
   * The toolkit's words for a deadline and a docker that did not start, the docker CLI's, and {@link
   * ReleaseWork}'s: the runner runs in a container, so it always has an image, and only docker's
   * silence hides it.
   */
  private static final Pattern NO_ANSWER =
      Pattern.compile(
          "did not answer within \\d+s"
              + "|could not run \\S+: (cannot start |interrupted)"
              + "|cannot connect to the docker daemon"
              + "|failed to connect to the docker api"
              + "|trying to connect to the docker"
              + "|error during connect:"
              + "|knows no image of its own");

  /**
   * An earlier call that docker still works on: a removal, or a create that holds the name; and
   * {@link ReleaseWork}'s words for a purge at work.
   */
  private static final Pattern BUSY =
      Pattern.compile(
          "removal of container \\S+ is already in progress|name \\S+ is already in use"
              + "|still purges the release work directory");

  /** Whether docker did not answer: it may or may not have done what it was asked. */
  static boolean in(String detail) {
    return NO_ANSWER.matcher(lower(detail)).find();
  }

  /** {@link #in}, or docker answered that an earlier call for the same container is not over. */
  static boolean unsettled(String detail) {
    return in(detail) || BUSY.matcher(lower(detail)).find();
  }

  /**
   * {@code result} of the driver's {@code docker <call>}, saying so when it did not answer: the
   * driver answers a deadline that passed as a failure without words, and docker itself never fails
   * without any.
   */
  static ContainersDriver.OpResult worded(
      ContainersDriver.OpResult result, String call, Duration deadline) {
    if (result.ok() || (result.detail() != null && !result.detail().isBlank())) {
      return result;
    }
    return new ContainersDriver.OpResult(
        false, "docker " + call + " did not answer within " + deadline.toSeconds() + "s");
  }

  private static String lower(String detail) {
    return detail == null ? "" : detail.toLowerCase(Locale.ROOT);
  }
}
