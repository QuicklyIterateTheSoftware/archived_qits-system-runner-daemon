package eu.wohlben.qits.systemrunner.protocol;

/**
 * How a lease's container sees what it mounts, beyond its slot type's policy (qits-3510): a
 * {@link LeaseSpec#mountPolicy()}. Closed: a value this version does not know is a refusal, never
 * ignored, so a runner can never run a container with less isolation than its owner asked for.
 * Absent is the slot type's policy as it always was.
 */
public enum MountPolicy {
  /**
   * A RELEASE request's own lease only: its work volume stays read-write at {@code /workspace} and
   * {@code /work/<work key>}, and the request's git store, {@code <work key>/git} in the target's
   * release work volume, is mounted <b>read-only</b> over both at {@code /workspace/git} and {@code
   * /work/<work key>/git}. Steps that run repository code then cannot rewrite the store the
   * preparer's checkout made. Refused on the preparer, which writes that store, and on every other
   * slot type.
   */
  GIT_READ_ONLY
}
