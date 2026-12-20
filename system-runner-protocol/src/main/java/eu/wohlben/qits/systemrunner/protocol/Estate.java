package eu.wohlben.qits.systemrunner.protocol;

import java.util.List;

/**
 * qits-system → runner: the <b>whole</b> desired state of this target. Sent after the {@code Ack},
 * on every change and every estate interval.
 *
 * <p><b>{@code leases} is the server's list, and it wins.</b> A lease it lists that the runner does
 * not hold is started; a held lease that is missing or {@code ENDED} is stopped and removed; a
 * {@code specHash} change recreates the container. So it is sent only from a successful read, never
 * as an empty list on error — and the codec refuses a frame that carries no list at all rather than
 * reading the absence as "holds nothing".
 *
 * @param leases every lease placed on this target
 * <p><b>{@code warmImages} is advice, never desired state</b> (qits-1692): full image references the
 * runner pulls in the background when they are not on the node, so the first lease of a newly
 * released slot image does not wait for a cold pull. A warm pull never blocks a convergence and
 * never fails a lease, and image cleanup keeps every one of them. Absent — every server before it —
 * reads as empty, so it is not a capability bump.
 *
 * @param leases every lease placed on this target
 * @param purges volume names to remove: a work volume of this runner, or an adopted legacy volume.
 *     A volume is removed only on such an entry
 * @param warmImages image references to keep pulled on this node; empty when the server names none
 * @param workVolumes the work keys of every work volume this target holds (qits-3371, qits-3372):
 *     the runner makes each one that is missing, so a volume held with no lease — a release
 *     request's — exists before its first lease. Absent reads as empty, which makes nothing; a
 *     volume still goes only on a {@code purges} entry
 * @param hostCleanup the target's host-cleanup scope (qits-4261): {@code NODE} lets the runner's
 *     cleanups remove unused tagged images (on demand only) and anonymous unused volumes node-wide;
 *     {@code OWN} — and null, absent or any other value — keeps them to dangling images and the
 *     build cache. The runner keeps the latest estate's. Left out of the frame while null
 */
public record Estate(
    List<LeaseEntry> leases,
    List<String> purges,
    List<String> warmImages,
    List<String> workVolumes,
    String hostCleanup)
    implements SystemRunnerMessage {

  public Estate {
    leases = List.copyOf(leases);
    purges = purges == null ? List.of() : List.copyOf(purges);
    warmImages = warmImages == null ? List.of() : List.copyOf(warmImages);
    workVolumes = workVolumes == null ? List.of() : List.copyOf(workVolumes);
  }

  /** An estate that names no host-cleanup scope: what every server before qits-4261 sends. */
  public Estate(
      List<LeaseEntry> leases,
      List<String> purges,
      List<String> warmImages,
      List<String> workVolumes) {
    this(leases, purges, warmImages, workVolumes, null);
  }

  /** An estate that names no work volume to hold: what every server before qits-3371 sends. */
  public Estate(List<LeaseEntry> leases, List<String> purges, List<String> warmImages) {
    this(leases, purges, warmImages, List.of(), null);
  }

  /** An estate that names no image to keep warm: what every server before qits-1692 sends. */
  public Estate(List<LeaseEntry> leases, List<String> purges) {
    this(leases, purges, List.of(), List.of(), null);
  }
}
