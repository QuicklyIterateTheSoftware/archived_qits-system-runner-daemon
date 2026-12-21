package eu.wohlben.qits.systemrunner.protocol;

import java.util.List;

/**
 * One lease in an {@link Inventory}.
 *
 * <p>The four memory facts (qits-1818) are read from the lease container's cgroup v2 directory on
 * the node, through the node's cgroup tree the runner container sees read-only; each is null when
 * the runner cannot read it — no tree bound, a cgroup v1 host, a lease with no container yet. An
 * {@code EXITED} lease carries the last values read while its container ran, since its cgroup is
 * gone once it stops.
 *
 * @param leaseId the lease
 * @param state what it is on the node
 * @param specHash the spec-hash label of its container, or null when there is none
 * @param exitCode the container's exit code when it {@code EXITED}, else null
 * @param detail one line for a person — why it FAILED, for instance — or null
 * @param oomKills processes the OOM killer took in the lease's cgroup ({@code memory.events}'
 *     {@code oom_kill}), or null
 * @param oomEvents times the lease's own memory limit was hit ({@code memory.events}' {@code oom}),
 *     or null
 * @param memoryPeakBytes the lease's peak memory ({@code memory.peak}, kernel 5.19 and newer),
 *     reported coarsely — it moves only when the peak grew by {@code 64 MiB} or more — or null
 * @param oomKilled docker's {@code State.OOMKilled} of an {@code EXITED} lease's container, else
 *     null
 * @param resolvers the container's {@code --dns} servers in order, as docker's {@code
 *     HostConfig.Dns} says them (qits-2091); empty when it has none — the node's own resolvers — or
 *     no container. Never null
 * @param resolversStale whether the node now has a resolver choice — the private edge's VIP, else
 *     the node tunnel's {@code 100.96.0.1} — that is not this container's first resolver: a lease
 *     created before the overlay existed or while the tunnel did not answer. Only reported: the
 *     runner never recreates a lease for it, the owner does, by raising the entry's {@link
 *     LeaseEntry#generation}
 * @param memoryLimitBytes the memory limit the container has now, as docker's {@code
 *     HostConfig.Memory} says it (qits-3601); null when unknown or there is no container. Left out
 *     of the wire when null
 * @param digest the image digest an {@link SlotType#IMAGE_BUILD} lease built/pushed (qits-3379),
 *     or null. Left out of the wire when null
 * @param memoryLimitGeneration the {@link LeaseEntry#memoryGeneration} of the last entry whose
 *     {@code memory} the runner applied to the container — its {@code docker update} succeeded, or
 *     the container already had it, or the runner keeps the container's larger limit because the
 *     smaller one cannot be set yet (qits-4348) — when that memory is the {@code memoryLimitBytes} of this same
 *     report (qits-3983); null otherwise, and whenever {@code memoryLimitBytes} is. It is what
 *     tells the owner a limit no smaller than its grant is its runner's answer to that grant, not a value left over from
 *     before a resize the runner has not reached yet. Left out of the wire when null
 */
public record LeaseReport(
    String leaseId,
    LeaseState state,
    String specHash,
    Integer exitCode,
    String detail,
    Long oomKills,
    Long oomEvents,
    Long memoryPeakBytes,
    Boolean oomKilled,
    List<String> resolvers,
    boolean resolversStale,
    Long memoryLimitBytes,
    String digest,
    Long memoryLimitGeneration) {

  public LeaseReport {
    if (leaseId == null || leaseId.isBlank()) {
      throw new IllegalArgumentException("a lease report names no lease");
    }
    if (state == null) {
      throw new IllegalArgumentException("a lease report has no state");
    }
    resolvers = resolvers == null ? List.of() : List.copyOf(resolvers);
    digest = digest == null || digest.isBlank() ? null : digest.strip();
  }

  /** A report without a memory limit generation: the shape before qits-3983. */
  public LeaseReport(
      String leaseId,
      LeaseState state,
      String specHash,
      Integer exitCode,
      String detail,
      Long oomKills,
      Long oomEvents,
      Long memoryPeakBytes,
      Boolean oomKilled,
      List<String> resolvers,
      boolean resolversStale,
      Long memoryLimitBytes,
      String digest) {
    this(
        leaseId,
        state,
        specHash,
        exitCode,
        detail,
        oomKills,
        oomEvents,
        memoryPeakBytes,
        oomKilled,
        resolvers,
        resolversStale,
        memoryLimitBytes,
        digest,
        null);
  }

  /** A report without a digest: the shape before qits-3379. */
  public LeaseReport(
      String leaseId,
      LeaseState state,
      String specHash,
      Integer exitCode,
      String detail,
      Long oomKills,
      Long oomEvents,
      Long memoryPeakBytes,
      Boolean oomKilled,
      List<String> resolvers,
      boolean resolversStale,
      Long memoryLimitBytes) {
    this(
        leaseId,
        state,
        specHash,
        exitCode,
        detail,
        oomKills,
        oomEvents,
        memoryPeakBytes,
        oomKilled,
        resolvers,
        resolversStale,
        memoryLimitBytes,
        null);
  }

  /** A report without the memory limit: the shape before qits-3601. */
  public LeaseReport(
      String leaseId,
      LeaseState state,
      String specHash,
      Integer exitCode,
      String detail,
      Long oomKills,
      Long oomEvents,
      Long memoryPeakBytes,
      Boolean oomKilled,
      List<String> resolvers,
      boolean resolversStale) {
    this(
        leaseId,
        state,
        specHash,
        exitCode,
        detail,
        oomKills,
        oomEvents,
        memoryPeakBytes,
        oomKilled,
        resolvers,
        resolversStale,
        null);
  }

  /** A report without the resolvers: the shape before qits-2091 — none, and not stale. */
  public LeaseReport(
      String leaseId,
      LeaseState state,
      String specHash,
      Integer exitCode,
      String detail,
      Long oomKills,
      Long oomEvents,
      Long memoryPeakBytes,
      Boolean oomKilled) {
    this(
        leaseId,
        state,
        specHash,
        exitCode,
        detail,
        oomKills,
        oomEvents,
        memoryPeakBytes,
        oomKilled,
        List.of(),
        false);
  }

  /** A report without the memory facts: the shape before qits-1818. */
  public LeaseReport(
      String leaseId, LeaseState state, String specHash, Integer exitCode, String detail) {
    this(leaseId, state, specHash, exitCode, detail, null, null, null, null);
  }
}
