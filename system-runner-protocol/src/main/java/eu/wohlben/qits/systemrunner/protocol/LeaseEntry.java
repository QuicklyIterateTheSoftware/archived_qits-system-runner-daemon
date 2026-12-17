package eu.wohlben.qits.systemrunner.protocol;

/**
 * One lease qits-system has placed on this target: an {@link Estate} entry.
 *
 * @param leaseId the lease's id; the container's name and work label are keyed on it
 * @param slotType which policy its container runs under
 * @param desired whether its container should run, or the lease is over
 * @param spec what the container is; may be null on an {@code ENDED} entry
 * @param specHash the server's hash of the canonical spec. The runner labels the container with it
 *     and recreates the container when an entry carries a different one; may be null on an {@code
 *     ENDED} entry
 * @param workVolume the lease's <b>work key</b> — {@code ws-<rowId>} or {@code desk-<deskId>} —
 *     from which the runner derives the work volume {@code
 *     qits-system-runner-work-<workKey>-<id8>}; never a volume name, so no frame can point the
 *     runner at a volume it does not own. Null for a type without one
 * @param adopt the retired runner's container and volume to take over, or null
 * @param generation the owner's refresh counter (qits-2091): the runner labels the container with
 *     it and recreates the container — keeping its volume — when an entry carries a different one,
 *     so a lease is made to pick up what the runner decides only at create (its resolvers) without
 *     a spec change. {@code 0} is none, and a container without the label reads as {@code 0}, so
 *     nothing is recreated until the owner raises it; never negative
 * @param memory the memory limit the container should have now, in docker's size format ({@code
 *     512m}), or null for the spec's own (qits-3601). It is not part of the spec hash: the runner
 *     applies a change with {@code docker update} and never recreates the container for it. Left
 *     out of the wire when null
 * @param role what the lease is for beyond its slot type, or null for an ordinary lease
 *     (qits-3601). {@link SystemRunnerProtocol#ROLE_PREPARER} is a target's standing release
 *     preparer. Left out of the wire when null; a runner that does not know a role ignores it
 * @param repository the repository a RELEASE lease is for, or null (qits-3545). qits-system sends
 *     one only on a RELEASE lease, and only of the lease's own project. The runner then mounts that
 *     repository's object store from the node git mirror read-only at {@link
 *     LeaseRepository#objectsPath()} when the mirror holds it. Not part of the spec hash, like
 *     {@code memory}. Left out of the wire when null; a runner that does not know it ignores it
 * @param imageBuild the structured build specification of an {@link SlotType#IMAGE_BUILD} lease,
 *     or null for every other slot type (qits-3379). Left out of the wire when null
 * @param memoryGeneration the owner's counter of {@code memory} (qits-3983): raised each time it
 *     changes the memory it grants the lease. The runner echoes the generation whose memory it last
 *     applied as {@link LeaseReport#memoryLimitGeneration}, because a bare limit cannot tell a
 *     resize that happened from one that has not yet: a grant back to the limit the container still
 *     has before an earlier shrink reached it reads as applied. {@code 0} is none; left out of the
 *     wire when {@code 0}, and absent reads as {@code 0}; never negative
 */
public record LeaseEntry(
    String leaseId,
    SlotType slotType,
    DesiredState desired,
    LeaseSpec spec,
    String specHash,
    String workVolume,
    Adopt adopt,
    long generation,
    String memory,
    String role,
    LeaseRepository repository,
    ImageBuild imageBuild,
    long memoryGeneration) {

  public LeaseEntry {
    if (leaseId == null || leaseId.isBlank()) {
      throw new IllegalArgumentException("a lease entry names no lease");
    }
    if (slotType == null) {
      throw new IllegalArgumentException("a lease entry has no slot type");
    }
    if (desired == null) {
      throw new IllegalArgumentException("a lease entry has no desired state");
    }
    if (desired == DesiredState.RUNNING) {
      if (spec == null) {
        throw new IllegalArgumentException("a running lease entry has no spec");
      }
      if (specHash == null || specHash.isBlank()) {
        throw new IllegalArgumentException("a running lease entry has no spec hash");
      }
    }
    if (generation < 0) {
      throw new IllegalArgumentException("a lease entry's generation is negative: " + generation);
    }
    if (memoryGeneration < 0) {
      throw new IllegalArgumentException(
          "a lease entry's memory generation is negative: " + memoryGeneration);
    }
    memory = memory == null || memory.isBlank() ? null : memory;
    role = role == null || role.isBlank() ? null : role;
  }

  /** An entry without a memory generation: the shape before qits-3983, generation {@code 0}. */
  public LeaseEntry(
      String leaseId,
      SlotType slotType,
      DesiredState desired,
      LeaseSpec spec,
      String specHash,
      String workVolume,
      Adopt adopt,
      long generation,
      String memory,
      String role,
      LeaseRepository repository,
      ImageBuild imageBuild) {
    this(
        leaseId,
        slotType,
        desired,
        spec,
        specHash,
        workVolume,
        adopt,
        generation,
        memory,
        role,
        repository,
        imageBuild,
        0);
  }

  /** An entry without an image build: the shape before qits-3379. */
  public LeaseEntry(
      String leaseId,
      SlotType slotType,
      DesiredState desired,
      LeaseSpec spec,
      String specHash,
      String workVolume,
      Adopt adopt,
      long generation,
      String memory,
      String role,
      LeaseRepository repository) {
    this(
        leaseId,
        slotType,
        desired,
        spec,
        specHash,
        workVolume,
        adopt,
        generation,
        memory,
        role,
        repository,
        null);
  }

  /** An entry without a repository: the shape before qits-3545. */
  public LeaseEntry(
      String leaseId,
      SlotType slotType,
      DesiredState desired,
      LeaseSpec spec,
      String specHash,
      String workVolume,
      Adopt adopt,
      long generation,
      String memory,
      String role) {
    this(leaseId, slotType, desired, spec, specHash, workVolume, adopt, generation, memory, role, null);
  }

  /** An entry without a memory override or a role: the shape before qits-3601. */
  public LeaseEntry(
      String leaseId,
      SlotType slotType,
      DesiredState desired,
      LeaseSpec spec,
      String specHash,
      String workVolume,
      Adopt adopt,
      long generation) {
    this(leaseId, slotType, desired, spec, specHash, workVolume, adopt, generation, null, null);
  }

  /** Whether this entry is a target's standing release preparer (qits-3601). */
  public boolean preparer() {
    return SystemRunnerProtocol.ROLE_PREPARER.equals(role);
  }

  /** An entry without a generation: the shape before qits-2091, generation {@code 0}. */
  public LeaseEntry(
      String leaseId,
      SlotType slotType,
      DesiredState desired,
      LeaseSpec spec,
      String specHash,
      String workVolume,
      Adopt adopt) {
    this(leaseId, slotType, desired, spec, specHash, workVolume, adopt, 0);
  }
}
