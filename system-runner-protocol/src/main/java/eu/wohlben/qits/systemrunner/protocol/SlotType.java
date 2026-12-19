package eu.wohlben.qits.systemrunner.protocol;

/**
 * What kind of work a lease is, and so which fixed policy the runner applies to its container
 * (mounts, user, networks, init, restart, capabilities, removal). Spelled on the wire as the
 * constant's name. A value this version does not know is a refusal, never a guess: the policy is
 * the boundary, and an unknown type has none. The exceptions are {@code CI}, removed with qits-ci
 * (qits-4010), and {@code AGENT}, removed with qits-agents (qits-4213): the codec drops a lease of
 * either from an {@code estate} ({@link SystemRunnerCodec}).
 */
public enum SlotType {
  /** A coding workspace: qits-workspaces' row, its work volume {@code ws-<rowId>}. */
  WORKSPACE,
  /** A project front desk: qits-projects' desk, its work volume {@code desk-<deskId>}. */
  DESK,
  /**
   * One step of a release request (qits-3372): qits-release's, its work volume {@code
   * rel-<request>}, the request's standing checkout. The container runs the step script in {@link
   * SystemRunnerProtocol#RELEASE_STEP} once and exits; its exit code is the step's result.
   */
  RELEASE,
  /**
   * A platform-owned image build (qits-3379): runs {@code buildctl} against the target's {@code
   * BuildPlane} under a release-memory lease, with no repository script and no push credential in
   * any {@code RUN} step.
   */
  IMAGE_BUILD
}
