package eu.wohlben.qits.systemrunner.protocol;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What a lease's container is, as its owning service composes it and qits-system relays it.
 *
 * <p><b>The shape is the boundary.</b> This arrives over a socket and becomes an argv to a
 * root-equivalent daemon, so it can express only an image, an environment, a user and limits.
 * Mounts, networks, capabilities, init and restart are <b>not</b> here: they are the slot type's
 * policy, fixed in the runner. A capability this record cannot express is a change to it, reviewed
 * as one.
 *
 * <p>The environment keeps its arrival order (never {@code Map.copyOf}, whose iteration order is
 * salted per JVM), so a hash over the canonical spec is the same in every process. It carries the
 * lease's own token ({@code QITS_TOKEN}) and is never logged.
 *
 * @param image the image reference; must start with the slot type's {@code Ack.slotImages} entry
 * @param env the container's environment
 * @param user {@code --user}; the runner refuses none, blank and {@code 0}
 * @param limits the resource limits; never null on a decoded spec
 * @param mountPolicy how the container sees its mounts beyond the slot type's policy (qits-3510);
 *     null for the policy as it always was. On the wire only when set, so a spec without one is
 *     the same document, and hashes the same, as before it existed
 * @param requires the capabilities its target must report (qits-4172), as qits-system stores them
 *     in the lease's spec: today only {@code kvm}, which gives the container the node's {@code
 *     /dev/kvm} and its group. Never null, empty for none; on the wire only when not empty, so a
 *     spec without any is the same document as before it existed. The runner refuses a lease that
 *     names one it does not know rather than run it with less than asked
 */
public record LeaseSpec(
    String image,
    Map<String, String> env,
    String user,
    Limits limits,
    MountPolicy mountPolicy,
    List<String> requires) {

  /** A spec with no mount policy: the slot type's policy as it always was. */
  public LeaseSpec(String image, Map<String, String> env, String user, Limits limits) {
    this(image, env, user, limits, null);
  }

  /** A spec that requires no capability of its target: every spec before qits-4172. */
  public LeaseSpec(
      String image, Map<String, String> env, String user, Limits limits, MountPolicy mountPolicy) {
    this(image, env, user, limits, mountPolicy, List.of());
  }

  public LeaseSpec {
    if (image == null || image.isBlank()) {
      throw new IllegalArgumentException("a lease spec names no image");
    }
    env =
        env == null || env.isEmpty()
            ? Map.of()
            : Collections.unmodifiableMap(new LinkedHashMap<>(env));
    limits = limits == null ? Limits.NONE : limits;
    requires = requires == null ? List.of() : List.copyOf(requires);
  }
}
