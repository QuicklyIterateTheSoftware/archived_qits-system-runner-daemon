package eu.wohlben.qits.systemrunner;

import eu.wohlben.qits.runner.toolkit.RunnerIdentity;
import eu.wohlben.qits.systemrunner.protocol.SystemRunnerProtocol;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Every name the target runner gives a thing on its node, derived from its {@link RunnerIdentity}
 * and the target id — never taken from a frame whole — so no frame can point the runner at a
 * container or a volume it does not own. {@code <id8>} is the target id's first eight characters.
 *
 * <ul>
 *   <li>a lease's container: {@code qits-system-runner-lease-<leaseId>-<id8>};
 *   <li>a work volume: {@code qits-system-runner-work-<workKey>-<id8>}, {@code workKey} being
 *       {@code ws-<rowId>} or {@code desk-<deskId>};
 *   <li>the login probe's container: {@code qits-system-runner-login-probe-<id8>};
 *   <li>the first-run keys' container: {@code qits-system-runner-first-run-<id8>};
 *   <li>a sign-in's container: {@code qits-system-runner-sign-in-<harness>-<id8>}.
 * </ul>
 *
 * <p><b>Spelled here, not through {@code RunnerIdentity.nodeName}</b>, which caps its purpose at
 * 41 characters: {@code lease-<uuid>} is 42 and {@code work-desk-<uuid>} 46. The spelling is
 * {@code nodeName}'s exactly — {@code <namePrefix>-<purpose>-<id8>} — and every id that goes into a
 * name passes {@link #ID} first, so each name is a DNS label docker and the driver accept and starts
 * with the runner's own prefix, which every removal is held to.
 */
final class TargetNames {

  /** What a lease id or a work key may be: lowercase, digits and dashes, as a DNS label is. */
  static final Pattern ID = Pattern.compile("[a-z0-9][a-z0-9-]{0,99}");

  static final String LEASE = "lease";
  static final String WORK = "work";

  /** What {@link #workGitVolume} adds to a release work key (qits-3510). */
  static final String GIT_SUFFIX = "-git";
  static final String LOGIN_PROBE = "login-probe";
  static final String FIRST_RUN = "first-run";
  static final String SIGN_IN = "sign-in-";
  static final String CLAUDE_CREDENTIAL = "claude-credential";
  static final String CLAUDE_SIGN_IN_HOME = "claude-sign-in-home";

  private final RunnerIdentity identity;
  private final String targetId;

  TargetNames(RunnerIdentity identity, String targetId) {
    this.identity = identity;
    this.targetId = targetId;
  }

  /**
   * {@code qits-system-runner-lease-<leaseId>-<id8>}.
   *
   * @throws IllegalArgumentException when the lease id cannot be part of a name
   */
  String container(String leaseId) {
    return named(LEASE, require("lease id", leaseId));
  }

  /**
   * {@code qits-system-runner-work-<workKey>-<id8>}.
   *
   * @throws IllegalArgumentException when the work key cannot be part of a name
   */
  String workVolume(String workKey) {
    return named(WORK, require("work key", workKey));
  }

  /**
   * {@code qits-system-runner-work-<workKey>-git-<id8>} (qits-3510): a RELEASE request's git store,
   * read-only to its steps. Spelled like a work volume, so {@link #isWorkVolume} names it apart.
   *
   * @throws IllegalArgumentException when the work key cannot be part of a name
   */
  String workGitVolume(String workKey) {
    return named(WORK, require("work key", workKey) + GIT_SUFFIX);
  }

  /** {@code qits-system-runner-login-probe-<id8>}. */
  String loginProbe() {
    return identity.nodeName(targetId, LOGIN_PROBE);
  }

  /** {@code qits-system-runner-first-run-<id8>}: {@link ClaudeFirstRun}'s container. */
  String firstRun() {
    return identity.nodeName(targetId, FIRST_RUN);
  }

  /**
   * {@code qits-system-runner-claude-credential-<id8>}: {@link ClaudeHandOver}'s container, which
   * reads or rewrites a {@code .credentials.json} (qits-2665).
   */
  String claudeCredential() {
    return identity.nodeName(targetId, CLAUDE_CREDENTIAL);
  }

  /**
   * {@code qits-system-runner-claude-sign-in-home-<id8>}: the throwaway volume a Claude sign-in's
   * {@code auth login} writes into, never the credential volume (qits-2665).
   */
  String claudeSignInHome() {
    return identity.nodeName(targetId, CLAUDE_SIGN_IN_HOME);
  }

  /**
   * {@code qits-system-runner-sign-in-<harness>-<id8>}: the one sign-in a harness may have running.
   *
   * @throws IllegalArgumentException when the harness cannot be part of a name
   */
  String signIn(String harness) {
    return identity.nodeName(targetId, SIGN_IN + require("harness", harness));
  }

  /**
   * Whether {@code name} is one of this runner's work volumes, by its spelling. A release request's
   * git volume ({@link #workGitVolume}, qits-3510) is not one: it is never in the inventory, never
   * purged by name, and goes with its request's work volume. A release work key never ends in
   * {@code -git}: it is {@code rel-} and a request's qualified id, which ends in its number.
   */
  boolean isWorkVolume(String name) {
    String prefix = identity.namePrefix() + "-" + WORK + "-";
    String suffix = "-" + id8();
    if (name == null
        || !name.startsWith(prefix)
        || !name.endsWith(suffix)
        || name.length() <= prefix.length() + suffix.length()) {
      return false;
    }
    String key = name.substring(prefix.length(), name.length() - suffix.length());
    return ID.matcher(key).matches()
        && !(key.startsWith(SystemRunnerProtocol.RELEASE_WORK_KEY_PREFIX)
            && key.endsWith(GIT_SUFFIX));
  }

  /**
   * The lease id {@link #container} spelled into {@code name}, or empty when {@code name} is not
   * one of this runner's lease containers — another target's, a builder, anybody's (qits-3206: a
   * docker event names the container, and the record says which lease it was). The reverse by the
   * same spelling, so there is no second pattern of the name to drift from this one.
   */
  Optional<String> leaseOf(String name) {
    String prefix = identity.namePrefix() + "-" + LEASE + "-";
    String suffix = "-" + id8();
    if (name == null
        || !name.startsWith(prefix)
        || !name.endsWith(suffix)
        || name.length() <= prefix.length() + suffix.length()) {
      return Optional.empty();
    }
    String leaseId = name.substring(prefix.length(), name.length() - suffix.length());
    return ID.matcher(leaseId).matches() ? Optional.of(leaseId) : Optional.empty();
  }

  /** The work key of a name {@link #isWorkVolume} accepts, else empty (qits-3601). */
  Optional<String> workKeyOf(String name) {
    if (!isWorkVolume(name)) {
      return Optional.empty();
    }
    String prefix = identity.namePrefix() + "-" + WORK + "-";
    return Optional.of(name.substring(prefix.length(), name.length() - id8().length() - 1));
  }

  String id8() {
    return targetId.substring(0, Math.min(8, targetId.length()));
  }

  private String named(String purpose, String id) {
    return identity.namePrefix() + "-" + purpose + "-" + id + "-" + id8();
  }

  private static String require(String what, String value) {
    if (value == null || !ID.matcher(value).matches()) {
      throw new IllegalArgumentException(
          what + " '" + value + "' cannot be part of a name (" + ID.pattern() + ")");
    }
    return value;
  }
}
