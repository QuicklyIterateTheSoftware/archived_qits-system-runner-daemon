package eu.wohlben.qits.systemrunner;

import eu.wohlben.qits.containers.driver.ContainersDriver;
import eu.wohlben.qits.containers.driver.docker.DockerArgv;
import eu.wohlben.qits.containers.driver.spec.ContainerSpec;
import eu.wohlben.qits.containers.driver.spec.LabelNamespace;
import eu.wohlben.qits.containers.driver.spec.LifecyclePolicy;
import eu.wohlben.qits.containers.driver.spec.UserNamespaces;
import eu.wohlben.qits.containers.driver.spec.VolumeView;
import eu.wohlben.qits.runner.toolkit.RunnerDocker;
import eu.wohlben.qits.runner.toolkit.RunnerIdentity;
import eu.wohlben.qits.runner.toolkit.RunnerSession;
import eu.wohlben.qits.systemrunner.protocol.Adopt;
import eu.wohlben.qits.systemrunner.protocol.DesiredState;
import eu.wohlben.qits.systemrunner.protocol.LeaseEntry;
import eu.wohlben.qits.systemrunner.protocol.LeaseSpec;
import eu.wohlben.qits.systemrunner.protocol.LeaseState;
import eu.wohlben.qits.systemrunner.protocol.Limits;
import eu.wohlben.qits.systemrunner.protocol.MountPolicy;
import eu.wohlben.qits.systemrunner.protocol.SlotImages;
import eu.wohlben.qits.systemrunner.protocol.SystemRunnerProtocol;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import org.jboss.logging.Logger;

/**
 * One lease of an {@code estate}, converged on the node through qits-containers-driver under the
 * runner's label namespace — qits-projects-desk-runner-daemon's {@code DeskLauncher} ladder, with
 * the slot type's {@link SlotPolicy} in place of the desk's fixed one:
 *
 * <ul>
 *   <li><b>RUNNING</b>, refused by its policy or its {@code adopt} ({@link SlotPolicy#refusal},
 *       {@link LegacyAdoption#refusal}) → {@code FAILED}, the node untouched;
 *   <li><b>RUNNING</b>, no container, its image (or an IMAGE_BUILD lease's builder image) not on the node →
 *       {@code STARTING}, {@code pulling <image> since <instant>}: the pull is started on {@link
 *       ImagePulls}, off the converge lock, and the convergence returns at once; the pull's end
 *       converges the estate again. A failed pull is {@code FAILED} with docker's words;
 *   <li><b>RUNNING</b>, no container, a release container that would see the node git mirror's
 *       objects while the mirror's git is on but not routed yet → {@code STARTING}, naming the
 *       mirror ({@link NodeGitObjectsView#waits}, qits-4030); the mirror's routing converges the
 *       estate again;
 *   <li><b>RUNNING</b>, no container, the images here → every external node volume asked after, the adopted container stopped and removed and the
 *       adopted volume asked after — or the work volume and the runner's own node volumes made
 *       labelled — then, for a WORKSPACE or DESK lease, Claude Code's first-run keys made
 *       sure of on the credential volume ({@link ClaudeFirstRun}), then {@code create}, each network join and
 *       {@code start} ({@link #launch});
 *   <li><b>RUNNING</b>, a container whose {@code spec-hash}, {@code mounts} and {@code generation}
 *       labels are the entry's — an absent generation label is {@code 0}, an entry's absent
 *       generation too, so a container from before qits-2091 matches — → nothing: {@code
 *       RUNNING}, or {@code EXITED} with its exit code — an exited lease is the owner's to end,
 *       never the runner's to restart (its token may already be gone). One docker only has {@code
 *       created} never ran, and is finished or made again ({@link #resume});
 *   <li><b>RUNNING</b>, a container of another hash, other volumes or another generation → {@code
 *       stop}, {@code rm} the container — <b>never its volume</b>, which holds the work — then
 *       create and start the new spec, asking {@link PlatformDns} and {@link NodeTunnel} again. Another
 *       generation is the owner's refresh (qits-2091): nothing of the spec changed, the lease is
 *       recreated to pick up the resolvers the node offers now;
 *   <li><b>ENDED</b> → {@code stop}, {@code rm}; the work volume stays until a purge names it.
 * </ul>
 *
 * <p><b>A docker that does not answer fails no lease</b> (qits-4383). qits-system takes a {@code
 * FAILED} lease as over, and its container is then removed, so {@code FAILED} means that docker
 * answered that the lease cannot run, or that the runner refuses it. Where docker is silent, or
 * still busy with an earlier call ({@link DockerSilence}), the lease is {@code RUNNING} as last
 * seen, else {@code STARTING} with the reason, and every convergence tries again. What docker may
 * have done meanwhile is found by the next inspect. So this ends with docker's answer, and for a
 * lease that has no container, or one that does not run and is to be started or replaced, after
 * {@link #SILENT_MAX}: docker then answers what is there but never makes it, and nothing is lost by
 * saying so. A lease whose container runs is never failed because docker did not remove it. An
 * image's pull has a deadline of its own, as long, and fails the lease at it.
 *
 * <p><b>Every lease runs on the lease network</b> ({@link LeaseNetwork}, qits-2269), made sure of
 * before each {@code docker create} and named as the create's {@code --network} — one that cannot
 * be made fails the lease with docker's words, never falling back to {@code bridge}. Where the node's daemon has
 * the {@code qits-private} overlay (the platform host), a lease is also on it with qits-dns's VIP as
 * its first resolver ({@link PlatformDns}, qits-3261): asked just before each create, and joined
 * ({@code ContainerSpec.extraNetworks}, {@code --dns}) after the {@code docker create} and before
 * the {@code docker start}, so no process runs before the join (qits-2270). A join that fails
 * removes the container and fails the lease. When the node has the overlay but the qits-dns list
 * cannot be made, the lease fails with that reason and nothing is created. Off the platform host
 * there is no overlay and the lease runs on its create's network with the node's resolvers — unless
 * the node runs the node tunnel: where the tunnel's DNS at {@code 100.96.0.1} answers, the lease
 * stays on that network alone and gets that address as its first resolver, followed by the runner's
 * own ({@link NodeTunnel}, qits-2068), so private names resolve through the tunnel — on the lease
 * network through docker's embedded DNS, which asks them in that order. Nothing of either is
 * hashed, still: the runner does not recreate a running lease when qits-dns's VIP moves, or
 * the tunnel comes or goes. Each lease's resolvers are reported instead, with whether they are
 * stale against the node's choice now ({@link NodeResolvers}), and refreshed only by the owner
 * through the lease's generation (qits-2091).
 *
 * <p><b>An IMAGE_BUILD lease</b> starts the target's {@link BuildPlane} first (on the first one,
 * and re-checked on every later one), runs with {@code BUILDKIT_HOST} injected, and is joined to
 * the build network with a {@code docker network connect} of the runner's own ({@link
 * BuildPlane#connect}) — the build network is the runner's, created and checked by it, so its
 * membership stays beside it. The join comes after the {@code docker create} and before the {@code
 * docker start} (qits-2270). A connect that fails removes the container again and fails the lease,
 * so such a container never runs without its builder. It mounts no external node volume, so none
 * is asked after.
 *
 * <p>The hash is the server's, carried on the frame and written to the label as is: the runner
 * never computes one, so the two can never disagree about a canonical form.
 *
 * <p>The spec's environment carries the lease's own token and is never logged, here or anywhere
 * the runner writes.
 */
final class LeaseLauncher {

  private static final Logger LOG = Logger.getLogger(LeaseLauncher.class);

  /**
   * What a convergence left.
   *
   * @param silent whether docker did not say, so that the state is not docker's answer
   */
  record Outcome(LeaseState state, Integer exitCode, String detail, boolean silent) {

    Outcome(LeaseState state, Integer exitCode, String detail) {
      this(state, exitCode, detail, false);
    }

    static Outcome of(LeaseState state) {
      return new Outcome(state, null, null);
    }

    /** {@code STARTING}, saying what it waits on: {@code pulling <image> since <instant>}. */
    static Outcome starting(String detail) {
      return new Outcome(LeaseState.STARTING, null, detail);
    }

    static Outcome exited(int exitCode) {
      return new Outcome(LeaseState.EXITED, exitCode, null);
    }

    static Outcome failed(String detail) {
      return new Outcome(LeaseState.FAILED, null, detail);
    }

    boolean running() {
      return state == LeaseState.RUNNING;
    }

    boolean failed() {
      return state == LeaseState.FAILED;
    }
  }

  private final RunnerIdentity identity;
  private final RunnerDocker docker;
  private final TargetNames names;
  private final TargetVolumes volumes;
  private final LeaseContainers containers;
  private final Supplier<BuildPlane> buildPlane;
  private final ImagePulls pulls;
  private final PlatformDns platformDns;
  private final NodeTunnel nodeTunnel;
  private final LeaseNetwork leaseNetwork;
  private final ClaudeFirstRun firstRun;
  private final Supplier<String> probeImage;
  private final Function<SlotPolicy.NodeArtifacts, Map<String, String>> nodeArtifacts;
  private final ReleaseWork releaseWork;
  private final NodeGitObjectsView nodeGit;

  /**
   * @param leaseNetwork the network WORKSPACE and DESK leases run on (qits-2269)
   * @param firstRun the login probe's: the same volume, container name and deadline, one run at a
   *     time with the probe's own
   * @param probeImage the latest {@code Ack.probeImage}, null when the host named none
   * @param nodeArtifacts the node mirror's artifacts values a lease created now gets in place of its
   *     spec's, by its type's {@link SlotPolicy.NodeArtifacts} (qits-3004, qits-3377, {@link
   *     NodeMirrorPlane#artifactsFor}); empty while not routed and for a type that reads them
   *     itself
   * @param releaseWork the target's release work (qits-3601): the preparer's volume, and the
   *     request volumes bound into it while the estate has a preparer
   * @param nodeGit what of the node git mirror a release container sees (qits-3545), decided at
   *     each create; null gives none
   */
  /** The image builder's seccomp profile (qits-3959). */
  private final UserNamespaceProfile userNamespaces;

  /** Leases whose create waits for the node mirror's git (qits-4030), each logged once. */
  private final Set<String> awaitingMirror = ConcurrentHashMap.newKeySet();

  /**
   * The memory an entry had, and its {@link LeaseEntry#memoryGeneration}, once docker held its
   * container at that memory (qits-3983): written only after the {@code docker update} for that
   * same entry came back ok, or the container already had it, or a create made it with it — never
   * when a newer entry merely arrived, and a failed update leaves the record before it in place.
   *
   * <p>Also the larger limit a held shrink keeps, as the entry's generation (qits-4348): the owner
   * then knows this limit as its answer to the current entry, not one from before it. Whether the
   * shrink is done is never read from here: {@link #resize} compares docker's own limit, and
   * {@link #heldShrinks} says what is tried again.
   */
  record AppliedMemory(long generation, long bytes) {}

  /**
   * Per lease, the last {@link AppliedMemory} (qits-3983). Written by the convergence and read by
   * the inventory, which run under different locks, so a concurrent map; dropped when the lease's
   * container goes.
   */
  private final Map<String, AppliedMemory> appliedMemory = new ConcurrentHashMap<>();

  /**
   * Why a smaller memory limit waits (qits-4348).
   *
   * @param byWork whether it waits only for a command that runs or starts, which is no fault
   */
  record ShrinkWait(String why, boolean byWork) {}

  /** Sets a container's smaller memory limit once it may ({@link LeaseExecs}). */
  interface ShrinkCheck {
    /**
     * Whether {@code container} may be limited to {@code wanted} bytes now. {@code kept}: the
     * container may have kept a larger limit than it was granted, so a command that started under
     * more than {@code wanted} is a reason as well. {@code clear}: also end or write out what holds
     * the memory, which takes longer: never under the converge lock.
     */
    LeaseExecs.Look look(
        String leaseId, String container, long wanted, boolean kept, boolean clear);

    /** Runs {@code set} when {@code look} still allows it, else answers why not. */
    Optional<ShrinkWait> set(String leaseId, LeaseExecs.Look look, Runnable set);

    /**
     * Runs {@code act} while no command runs in {@code container} and none starts, else answers
     * why not (qits-4734).
     */
    Optional<ShrinkWait> whenIdle(String leaseId, String container, Runnable act);
  }

  private final ShrinkCheck shrinkCheck;

  /**
   * How many tries of a held shrink follow each other within seconds, so that a short reason does
   * not keep the limit until the next command's end; later ones come at the look's 15 s.
   */
  static final int SHRINK_QUICK_TRIES = 3;

  /** The attempt at a held shrink that is warned of: with the quick ones, most of a minute. */
  static final int SHRINK_WARN_ATTEMPT = SHRINK_QUICK_TRIES + 4;

  /** How long a shrink may wait for running commands alone before that is warned of too. */
  static final Duration SHRINK_WARN_AFTER = Duration.ofMinutes(10);

  /**
   * A smaller limit that waits (qits-4348).
   *
   * @param since when it was first held
   * @param tries how often it was held
   * @param faults how often by something else than a running command
   */
  private record HeldShrink(Instant since, int tries, int faults, boolean warned) {}

  /**
   * How long a preparer that cannot be looked into is kept (qits-4734): nothing can run in one that
   * is broken, so it is then replaced.
   */
  static final Duration UNREAD_MAX = Duration.ofMinutes(5);

  /**
   * The preparers that keep running although the estate names another spec (qits-4734), and since
   * when each could not be looked into. Changed under the converge lock alone.
   */
  private final Map<String, Optional<Instant>> kept = new ConcurrentHashMap<>();

  /** Per lease, its smaller limit that waits. Changed under the converge lock alone. */
  private final Map<String, HeldShrink> heldShrinks = new ConcurrentHashMap<>();

  /**
   * How long docker may leave a lease without a container unmade, or its container unstarted, while
   * it answers that this is so (qits-4383): well past the minutes a node was seen to stall for.
   */
  static final Duration SILENT_MAX = Duration.ofMinutes(30);

  /** Per lease, since when docker does not make or start its container; under the converge lock. */
  private final Map<String, Instant> silentSince = new ConcurrentHashMap<>();

  /**
   * The networks to join of a container this process made, or may have made, and did not see
   * started, per lease (qits-4383). Under the converge lock.
   */
  private final Map<String, List<String>> unstarted = new ConcurrentHashMap<>();

  /** A container in {@code created} this process did not make, and when it was first seen so. */
  private record Found(String id, Instant since) {}

  /** Per lease, such a container. Under the converge lock. */
  private final Map<String, Found> found = new ConcurrentHashMap<>();

  /**
   * The leases whose container was stopped to be replaced and that docker has not said is gone
   * (qits-4383): exited as it may be, its lease is not over.
   */
  private final Set<String> replacing = ConcurrentHashMap.newKeySet();

  private final Clock clock;

  /** The node's kvm device (qits-4172), asked at the create of a lease that requires it. */
  private final KvmProbe kvm;

  LeaseLauncher(
      RunnerIdentity identity,
      RunnerDocker docker,
      TargetNames names,
      TargetVolumes volumes,
      LeaseContainers containers,
      Supplier<BuildPlane> buildPlane,
      ImagePulls pulls,
      PlatformDns platformDns,
      NodeTunnel nodeTunnel,
      LeaseNetwork leaseNetwork,
      ClaudeFirstRun firstRun,
      Supplier<String> probeImage,
      Function<SlotPolicy.NodeArtifacts, Map<String, String>> nodeArtifacts,
      ReleaseWork releaseWork,
      NodeGitObjectsView nodeGit,
      UserNamespaceProfile userNamespaces,
      KvmProbe kvm,
      ShrinkCheck shrinkCheck,
      Clock clock) {
    this.clock = clock;
    this.shrinkCheck = shrinkCheck;
    this.kvm = kvm;
    this.userNamespaces = userNamespaces;
    this.releaseWork = releaseWork;
    this.nodeGit = nodeGit;
    this.identity = identity;
    this.docker = docker;
    this.names = names;
    this.volumes = volumes;
    this.containers = containers;
    this.buildPlane = buildPlane;
    this.pulls = pulls;
    this.platformDns = platformDns;
    this.nodeTunnel = nodeTunnel;
    this.leaseNetwork = leaseNetwork;
    this.firstRun = firstRun;
    this.probeImage = probeImage;
    this.nodeArtifacts = nodeArtifacts;
  }

  /**
   * The volume a lease's {@code /workspace} is: the adopted one when it takes one over, else its
   * derived work volume, else none (a type without one).
   */
  String workVolumeOf(LeaseEntry entry) {
    if (entry.adopt() != null) {
      return entry.adopt().volume();
    }
    SlotPolicy policy = SlotPolicy.of(entry);
    if (policy.preparer()) {
      return releaseWork.volume();
    }
    return policy.workVolume ? volumes.work(entry.workVolume()) : null;
  }

  /**
   * Whether a create waited for the node mirror's git since the last ask (qits-4030), which clears
   * it: the domain converges the estate again once git is routed, and a lease that still waits is
   * recorded again.
   */
  boolean mirrorWaited() {
    boolean any = !awaitingMirror.isEmpty();
    awaitingMirror.clear();
    return any;
  }

  /**
   * The memory generation a lease's container has {@code limitBytes} as (qits-3983): the recorded
   * {@link AppliedMemory}'s generation when its memory is that limit, else null — so a limit the
   * runner did not set for the entry the owner raised, or one docker moved since, never reports a
   * generation. Null when {@code limitBytes} is.
   */
  Long memoryGeneration(String leaseId, Long limitBytes) {
    if (limitBytes == null) {
      return null;
    }
    AppliedMemory applied = appliedMemory.get(leaseId);
    return applied != null && applied.bytes() == limitBytes ? applied.generation() : null;
  }

  /** Forgets the applied memory of every lease not in {@code leaseIds} (qits-3983). */
  void retainAppliedMemory(Set<String> leaseIds) {
    appliedMemory.keySet().retainAll(leaseIds);
    heldShrinks.keySet().retainAll(leaseIds);
    silentSince.keySet().retainAll(leaseIds);
    unstarted.keySet().retainAll(leaseIds);
    found.keySet().retainAll(leaseIds);
    replacing.retainAll(leaseIds);
    kept.keySet().retainAll(leaseIds);
  }

  /** Whether the lease's old container still runs in the place of a new one (qits-4734). */
  boolean kept(String leaseId) {
    return kept.containsKey(leaseId);
  }

  /** Whether the lease's container is being replaced, so that its exit is not the lease's. */
  boolean replacing(String leaseId) {
    return replacing.contains(leaseId);
  }

  /** Records that docker holds the entry's container at the entry's memory (qits-3983). */
  private void applied(LeaseEntry entry, long bytes) {
    appliedMemory.put(entry.leaseId(), new AppliedMemory(entry.memoryGeneration(), bytes));
    HeldShrink held = heldShrinks.remove(entry.leaseId());
    if (held != null) {
      LOG.infof(
          "system-runner's lease %s has its memory of %s after %d s of waiting",
          entry.leaseId(), entry.memory(), Duration.between(held.since(), clock.instant()).toSeconds());
    }
  }

  /** The leases whose smaller memory limit waits (qits-4348). */
  Set<String> heldShrinks() {
    return Set.copyOf(heldShrinks.keySet());
  }

  /** Those of {@link #heldShrinks()} that are still tried within seconds. */
  Set<String> quickShrinks() {
    Set<String> quick = new HashSet<>();
    heldShrinks.forEach(
        (leaseId, held) -> {
          if (held.tries() <= SHRINK_QUICK_TRIES) {
            quick.add(leaseId);
          }
        });
    return quick;
  }

  /**
   * What {@link #lookAgain} found in {@code containerId} for {@code entry}'s memory; both null when
   * nothing ran to look into.
   */
  record ShrinkRetry(LeaseEntry entry, String containerId, LeaseExecs.Look look) {}

  /**
   * The slow half of another try of a held shrink (qits-4348): the look, with what clears the way
   * for it. Outside the converge lock, so it changes nothing here; {@link #settle} does. No look
   * when the container does not run; empty when docker did not say. Never throws.
   */
  Optional<ShrinkRetry> lookAgain(LeaseEntry entry) {
    try {
      Long wanted = bytes(entry.memory());
      String name = names.container(entry.leaseId());
      Optional<LeaseContainers.Seen> seen =
          containers.inspect(name).filter(LeaseContainers.Seen::running);
      if (wanted == null || seen.isEmpty()) {
        return Optional.of(new ShrinkRetry(entry, null, null));
      }
      return Optional.of(
          new ShrinkRetry(
              entry, seen.get().id(), shrinkCheck.look(entry.leaseId(), name, wanted, true, true)));
    } catch (RuntimeException e) {
      LOG.debugf("system-runner could not look into lease %s: %s", entry.leaseId(), e.getMessage());
      return Optional.empty();
    }
  }

  /**
   * The other half, under the converge lock: the limit is set, or held on. {@code now} is the
   * latest estate's entry; nothing is done when it asks for another memory than the look was for,
   * when the shrink no longer waits, or when the container is another one. Never throws.
   */
  void settle(ShrinkRetry retry, LeaseEntry now) {
    String leaseId = now.leaseId();
    if (!heldShrinks.containsKey(leaseId)
        || !Objects.equals(now.memory(), retry.entry().memory())
        || now.memoryGeneration() != retry.entry().memoryGeneration()) {
      return;
    }
    try {
      String name = names.container(leaseId);
      Optional<LeaseContainers.Seen> found = containers.inspect(name);
      if (found.isEmpty() || !found.get().running() || bytes(now.memory()) == null) {
        heldShrinks.remove(leaseId);
        return;
      }
      if (!found.get().id().equals(retry.containerId())) {
        return;
      }
      LeaseContainers.Seen seen = found.get();
      long wanted = bytes(now.memory());
      if (seen.memoryBytes() != null && wanted >= seen.memoryBytes()) {
        resize(now, seen, name);
        return;
      }
      shrinkCheck
          .set(leaseId, retry.look(), () -> update(now, seen, name, wanted))
          .ifPresent(waits -> holdShrink(now, seen, waits));
    } catch (RuntimeException e) {
      LOG.debugf("system-runner could not retry lease %s's memory: %s", leaseId, e.getMessage());
    }
  }

  /** Bring the node to the entry's desired state. Never throws: a failure is the outcome's. */
  Outcome converge(LeaseEntry entry, RunnerSession session, SlotImages images) {
    Outcome outcome =
        entry.desired() == DesiredState.ENDED
            ? end(entry.leaseId(), session)
            : run(entry, session, images);
    if (!outcome.silent()) {
      silentSince.remove(entry.leaseId());
    }
    return outcome;
  }

  private Outcome run(LeaseEntry entry, RunnerSession session, SlotImages images) {
    String leaseId = entry.leaseId();
    SlotPolicy policy = SlotPolicy.of(entry);
    Optional<String> refused =
        policy.refusal(entry, images).or(() -> LegacyAdoption.refusal(entry));
    if (refused.isPresent()) {
      return failed(leaseId, refused.get());
    }
    String name;
    String workVolume;
    Optional<LeaseContainers.Seen> seen;
    try {
      name = names.container(leaseId);
      workVolume = workVolumeOf(entry);
      seen = containers.inspect(name);
    } catch (RuntimeException e) {
      if (e instanceof IllegalStateException && containers.lastSeenRunning(leaseId)) {
        // qits-4383: a failed lease is over for its owner, and its container would then be removed
        LOG.warnf(
            "system-runner takes lease %s as running, as last seen: %s", leaseId, e.getMessage());
        return new Outcome(LeaseState.RUNNING, null, null, true);
      }
      // docker did not say whether there is a container, let alone that the lease cannot run
      return e instanceof IllegalStateException
          ? silent(leaseId, e.getMessage(), false)
          : failed(leaseId, e.getMessage());
    }
    // qits-3510: the spec's mount policy is in the mounts label too, only when it has one
    String mounts = volumes.mountsHash(policy, workVolume, entry.spec().mountPolicy());
    // one that is being replaced or removed goes, even when the entry is its own again
    if (seen.isPresent()
        && !replacing.contains(leaseId)
        && !seen.get().goes()
        && entry.specHash().equals(seen.get().specHash())
        && mounts.equals(seen.get().mounts())
        && entry.generation() == seen.get().generation()) {
      LeaseContainers.Seen s = seen.get();
      kept.remove(leaseId);
      if (!"created".equals(s.status())) {
        unstarted.remove(leaseId);
        found.remove(leaseId);
        if (s.running()) {
          resize(entry, s, name);
          return Outcome.of(LeaseState.RUNNING);
        }
        return s.starting() ? Outcome.of(LeaseState.STARTING) : Outcome.exited(s.exitCode());
      }
      Optional<Outcome> resumed = resume(entry, policy, s, name, session);
      if (resumed.isPresent()) {
        return resumed.get();
      }
    }
    // An external node volume is the operator's: asked after, never made — a -v naming one that is
    // not there would create it empty, unlabelled, and the lease would run with no login. Asked
    // before an old container goes, so a missing one never costs a lease that still runs.
    Optional<String> missing = Optional.empty();
    try {
      if (policy.agentVolumes()) {
        missing = volumes.missing(docker);
      }
    } catch (RuntimeException e) {
      return unable(leaseId, e.getMessage(), seen.isEmpty());
    }
    if (missing.isPresent()) {
      return unable(leaseId, missing.get(), seen.isEmpty());
    }
    ContainersDriver driver = session.driver();
    Duration deadline = docker.deadline();
    if (seen.isPresent()) {
      // Another spec, or one never started: the container goes, its volume stays — the work lives
      // there, not here. A graceful stop first, because rm -f is a SIGKILL.
      Optional<String> gone;
      if (policy.preparer()
          && seen.get().running()
          && !seen.get().goes()
          && !replacing.contains(leaseId)) {
        AtomicReference<Optional<String>> stopped = new AtomicReference<>();
        if (keeps(
            entry,
            name,
            session,
            () -> {
              replacing.add(leaseId);
              stopped.set(stopAndRemove(driver, name, deadline));
            })) {
          resize(entry, seen.get(), name);
          return Outcome.of(LeaseState.RUNNING);
        }
        gone = stopped.get();
      } else {
        replacing.add(leaseId);
        gone = stopAndRemove(driver, name, deadline);
      }
      if (gone.isPresent()) {
        // whatever docker's words: it is still there, and may run
        return silent(leaseId, gone.get(), seen.get().stopped());
      }
      removed(leaseId);
      LOG.infof("system-runner recreates lease %s: %s", leaseId, why(entry, seen.get(), mounts));
    } else {
      // also one whose removal docker did not confirm when it was asked to replace it
      removed(leaseId);
      if (entry.adopt() != null) {
        Optional<String> adopted = takeOver(leaseId, entry.adopt(), driver, deadline);
        if (adopted.isPresent()) {
          // the retired container may still run: never given up while docker does not say
          return unable(leaseId, adopted.get(), false);
        }
      }
    }
    return create(entry, policy, name, workVolume, mounts, session);
  }

  /**
   * Whether the preparer's old container keeps running for now (qits-4734), else {@code replace} was
   * run. Every release request of the node needs it, so it goes only once the new image is here —
   * gigabytes, minutes on a slow line — and no command runs in it. A pull that fails is tried again
   * from a later estate, as {@link ImagePulls} says.
   */
  private boolean keeps(LeaseEntry entry, String name, RunnerSession session, Runnable replace) {
    String leaseId = entry.leaseId();
    String image = entry.spec().image();
    boolean first = !kept.containsKey(leaseId);
    Optional<Outcome> waits = awaitingImages(leaseId, image, null, session);
    if (waits.isPresent()) {
      kept.put(leaseId, Optional.empty());
      if (waits.get().failed()) {
        LOG.warnf("system-runner keeps lease %s's old container: %s", leaseId, waits.get().detail());
      } else if (first) {
        LOG.infof(
            "system-runner keeps lease %s's old container until %s is pulled", leaseId, image);
      }
      return true;
    }
    Optional<ShrinkWait> busy = shrinkCheck.whenIdle(leaseId, name, replace);
    if (busy.isEmpty()) {
      return false;
    }
    Instant now = clock.instant();
    Instant unread =
        busy.get().byWork() ? null : kept.getOrDefault(leaseId, Optional.empty()).orElse(now);
    if (unread != null && !now.isBefore(unread.plus(UNREAD_MAX))) {
      LOG.warnf("system-runner replaces lease %s's container: %s", leaseId, busy.get().why());
      replace.run();
      return false;
    }
    kept.put(leaseId, Optional.ofNullable(unread));
    if (first) {
      LOG.infof("system-runner keeps lease %s's old container: %s", leaseId, busy.get().why());
    }
    return true;
  }

  /** Forgets what was kept of a lease's container that is gone. */
  private void removed(String leaseId) {
    kept.remove(leaseId);
    appliedMemory.remove(leaseId);
    heldShrinks.remove(leaseId);
    unstarted.remove(leaseId);
    found.remove(leaseId);
    replacing.remove(leaseId);
  }

  /**
   * A container of the entry's own spec that docker made and never started (qits-4383). One this
   * process made, by a call that did not answer, is joined to its networks and started: made again,
   * it would never start on a docker that takes longer than the deadline for each. Of any other one
   * nobody knows which networks it still lacks; it is replaced (empty), having run nothing, but only
   * after docker's deadline, as the runner before this one may just be starting it.
   */
  private Optional<Outcome> resume(
      LeaseEntry entry,
      SlotPolicy policy,
      LeaseContainers.Seen seen,
      String name,
      RunnerSession session) {
    String leaseId = entry.leaseId();
    if (unstarted.containsKey(leaseId)) {
      Optional<String> notUp =
          start(
              leaseId,
              name,
              policy.buildNetwork ? buildPlane.get() : null,
              session.driver(),
              docker.deadline());
      if (notUp.isPresent()) {
        return Optional.of(unable(leaseId, notUp.get(), true));
      }
      LOG.infof("system-runner started lease %s, whose container it had made before", leaseId);
      // made with the memory of the entry of then
      resize(entry, seen, name);
      return Optional.of(Outcome.of(LeaseState.RUNNING));
    }
    Found first = found.get(leaseId);
    if (first == null || !first.id().equals(seen.id())) {
      first = new Found(seen.id(), clock.instant());
      found.put(leaseId, first);
    }
    if (clock.instant().isBefore(first.since().plus(docker.deadline()))) {
      return Optional.of(Outcome.starting("its container is made and not started yet"));
    }
    return Optional.empty();
  }

  /**
   * The entry's {@link LeaseEntry#memory} applied to its running container with {@code docker
   * update} when docker reports another limit (qits-3601): swap at twice the memory, as docker
   * gives a container created with a memory limit alone. Never recreates the container; a failure
   * is logged and tried again at the next convergence, and the inventory keeps reporting the limit
   * the container has.
   *
   * <p>The entry's memory generation is recorded once docker holds the container at the entry's
   * memory — the update came back ok, or the limit already was it — and only then (qits-3983); a
   * failed update records nothing, so the inventory keeps the generation it had, and only while
   * the container's limit is still that generation's.
   *
   * <p><b>A smaller limit waits</b> while {@link ShrinkCheck} names a reason (qits-4348): the
   * kernel kills processes inside the {@code docker update} itself when the new limit is below
   * what it can reclaim. The container keeps the limit it has, the inventory reports that limit as
   * this entry's generation, so the owner may start a command that needs no more, and the shrink
   * is tried again within seconds at first, then at every look, after every convergence and when a
   * command ends ({@link #lookAgain}, {@link #settle}). Only the first look is made here: a
   * convergence of a lease whose shrink waits already just notes the entry. A shrink that was held
   * also waits for each command that started under more than the new limit, as a JVM sizes its heap
   * from the limit it starts under. So does the first one of a lease this process has no record
   * of: a runner before a restart may have held it. A larger limit never waits.
   */
  private void resize(LeaseEntry entry, LeaseContainers.Seen seen, String name) {
    Long wanted = bytes(entry.memory());
    if (wanted == null) {
      return;
    }
    if (wanted.equals(seen.memoryBytes())) {
      applied(entry, wanted);
      return;
    }
    if (seen.memoryBytes() == null || wanted < seen.memoryBytes()) {
      if (heldShrinks.containsKey(entry.leaseId())) {
        keeps(entry, seen);
        return;
      }
      boolean kept = !appliedMemory.containsKey(entry.leaseId());
      LeaseExecs.Look look = shrinkCheck.look(entry.leaseId(), name, wanted, kept, false);
      shrinkCheck
          .set(entry.leaseId(), look, () -> update(entry, seen, name, wanted))
          .ifPresent(waits -> holdShrink(entry, seen, waits));
      return;
    }
    heldShrinks.remove(entry.leaseId());
    update(entry, seen, name, wanted);
  }

  /** The {@code docker update} of {@link #resize}. */
  private void update(LeaseEntry entry, LeaseContainers.Seen seen, String name, long wanted) {
    RunnerDocker.Result updated =
        docker.run(DockerArgv.updateMemory(docker.binary(), name, wanted, wanted * 2));
    if (updated.ok()) {
      applied(entry, wanted);
      LOG.infof(
          "system-runner set lease %s's memory to %s (was %s bytes)",
          entry.leaseId(), entry.memory(), seen.memoryBytes());
    } else {
      LOG.warnf(
          "system-runner could not set lease %s's memory to %s: %s",
          entry.leaseId(), entry.memory(), brief(updated.detail()));
    }
  }

  /** Records the larger limit a held shrink keeps as the entry's generation ({@link AppliedMemory}). */
  private void keeps(LeaseEntry entry, LeaseContainers.Seen seen) {
    if (seen.memoryBytes() != null) {
      appliedMemory.put(
          entry.leaseId(), new AppliedMemory(entry.memoryGeneration(), seen.memoryBytes()));
    }
  }

  /**
   * Keeps a shrink that waits: the limit the container has is recorded ({@link #keeps}), and the
   * shrink stays in {@link #heldShrinks} to be tried again. Logged at its first attempt, and once
   * as a warning when it goes on: at {@link #SHRINK_WARN_ATTEMPT}, not counting an attempt that
   * waits only for a command that runs, or after {@link #SHRINK_WARN_AFTER} whatever it waits for.
   */
  private void holdShrink(LeaseEntry entry, LeaseContainers.Seen seen, ShrinkWait wait) {
    keeps(entry, seen);
    HeldShrink before = heldShrinks.get(entry.leaseId());
    Instant now = clock.instant();
    Instant since = before == null ? now : before.since();
    int faults = (before == null ? 0 : before.faults()) + (wait.byWork() ? 0 : 1);
    Duration held = Duration.between(since, now);
    boolean warned = before != null && before.warned();
    boolean warn =
        !warned
            && ((!wait.byWork() && faults >= SHRINK_WARN_ATTEMPT)
                || held.compareTo(SHRINK_WARN_AFTER) >= 0);
    heldShrinks.put(
        entry.leaseId(),
        new HeldShrink(since, (before == null ? 0 : before.tries()) + 1, faults, warned || warn));
    if (before != null && !warn) {
      return;
    }
    LOG.logf(
        warn ? Logger.Level.WARN : Logger.Level.INFO,
        "system-runner keeps lease %s's memory at %s bytes and does not set %s yet, for %d s now: %s",
        entry.leaseId(),
        seen.memoryBytes(),
        entry.memory(),
        held.toSeconds(),
        wait.why());
  }

  /**
   * Docker's size format in bytes: a whole number with an optional {@code b}, {@code k}, {@code
   * m} or {@code g}, in either case. Null for null or anything else.
   */
  static Long bytes(String size) {
    if (size == null) {
      return null;
    }
    String s = size.strip().toLowerCase(Locale.ROOT);
    long unit = 1;
    if (!s.isEmpty()) {
      switch (s.charAt(s.length() - 1)) {
        case 'b' -> s = s.substring(0, s.length() - 1);
        case 'k' -> {
          unit = 1L << 10;
          s = s.substring(0, s.length() - 1);
        }
        case 'm' -> {
          unit = 1L << 20;
          s = s.substring(0, s.length() - 1);
        }
        case 'g' -> {
          unit = 1L << 30;
          s = s.substring(0, s.length() - 1);
        }
        default -> {
          // bytes
        }
      }
    }
    try {
      long n = Long.parseLong(s);
      return n > 0 && n <= Long.MAX_VALUE / unit / 2 ? n * unit : null;
    } catch (NumberFormatException notASize) {
      return null;
    }
  }

  /** Why a lease's container is recreated, for the log line: the spec first, then its volumes. */
  private static String why(LeaseEntry entry, LeaseContainers.Seen seen, String mounts) {
    if (!entry.specHash().equals(seen.specHash())) {
      return "its spec changed";
    }
    if (!mounts.equals(seen.mounts())) {
      return "its volumes changed";
    }
    if (entry.generation() == seen.generation()) {
      return "its container was " + seen.status();
    }
    return "refreshed (generation " + entry.generation() + ")";
  }

  /**
   * Empty when the lease's image — and an IMAGE_BUILD lease's builder image — are on the node; else {@code
   * STARTING} while a pull runs — {@code pulling <image> since <instant>}, the lease image's pull
   * before the builder's — or {@code FAILED} with docker's words. Never waits on a pull: both are
   * started together, on {@link ImagePulls}, and the convergence moves on.
   */
  private Optional<Outcome> awaitingImages(
      String leaseId, String image, BuildPlane plane, RunnerSession session) {
    ImagePulls.Status lease =
        NodeImages.present(docker, image)
            ? ImagePulls.Status.READY
            : pulls.status(image, () -> session.registry().pull(image));
    ImagePulls.Status builder =
        plane == null || plane.imagePresent()
            ? ImagePulls.Status.READY
            : pulls.status(plane.image(), plane::pullImage);
    if (lease.failed()) {
      return Optional.of(
          notPulled(leaseId, "could not pull " + image + ": " + brief(lease.detail())));
    }
    if (builder.failed()) {
      return Optional.of(
          notPulled(leaseId, "the build plane is not up: " + brief(builder.detail())));
    }
    if (lease.pulling() || builder.pulling()) {
      LOG.debugf("system-runner's lease %s is STARTING: its image is being pulled", leaseId);
      // a pull tried again after docker was silent is no answer yet: SILENT_MAX goes on
      return Optional.of(
          new Outcome(
              LeaseState.STARTING,
              null,
              (lease.pulling() ? lease : builder).detail(),
              silentSince.containsKey(leaseId)));
    }
    return Optional.empty();
  }

  /** A pull that failed: at its own long deadline (30 min) the lease is not tried for ever. */
  private Outcome notPulled(String leaseId, String detail) {
    return detail.contains("did not answer within")
        ? failed(leaseId, detail)
        : unable(leaseId, detail, true);
  }

  /**
   * Start pulling a lease's image ahead of its convergence, when it is not on the node and {@code
   * room} admits it (qits-4266: the disk keeps its reserve): the pre-pull at the {@code Ack}. Never
   * waits.
   */
  void prefetch(String image, RunnerSession session, Predicate<String> room) {
    if (image != null
        && !image.isBlank()
        && !NodeImages.present(docker, image)
        && (pulls.pullingSince(image).isPresent() || room.test(image))) {
      pulls.prefetch(image, () -> session.registry().pull(image));
    }
  }

  /**
   * Keep {@code image} warm: pull it in the background when it is not on the node and {@code room}
   * admits it (qits-4266: the disk keeps its reserve), nobody waiting on it ({@link
   * ImagePulls#warm}). A pull of it already running is never asked again. Never waits and never
   * fails a lease.
   */
  void warm(String image, RunnerSession session, Predicate<String> room) {
    if (!NodeImages.present(docker, image)
        && (pulls.pullingSince(image).isPresent() || room.test(image))) {
      pulls.warm(image, () -> session.registry().pull(image));
    }
  }

  /**
   * Whether a RELEASE lease's work volume is made bound into the release work volume: while the
   * estate has a preparer, or on a node where one ran ({@link ReleaseWork#binds}, qits-3601,
   * qits-3956).
   */
  private boolean bound(LeaseEntry entry) {
    return entry.workVolume() != null
        && entry.workVolume().startsWith(SystemRunnerProtocol.RELEASE_WORK_KEY_PREFIX)
        && releaseWork.binds();
  }

  /**
   * Stop and remove the lease's container, if there is one: the lease is over. Never {@code ENDED}
   * before docker said that it is gone; what docker did not answer is asked at the next estate.
   */
  Outcome end(String leaseId, RunnerSession session) {
    String name;
    try {
      name = names.container(leaseId);
    } catch (IllegalArgumentException notAName) {
      // No container of this runner can carry a name it cannot derive: nothing is there to end.
      return Outcome.of(LeaseState.ENDED);
    }
    try {
      if (containers.inspect(name).isEmpty()) {
        removed(leaseId);
        return Outcome.of(LeaseState.ENDED);
      }
    } catch (RuntimeException e) {
      // it goes whatever its state is: waiting for that would keep its memory, which nobody counts
      LOG.debugf("system-runner ends lease %s without a look at it: %s", leaseId, e.getMessage());
    }
    Optional<String> gone = stopAndRemove(session.driver(), name, docker.deadline());
    if (gone.isPresent()) {
      return silent(leaseId, gone.get(), false);
    }
    removed(leaseId);
    return Outcome.of(LeaseState.ENDED);
  }

  /**
   * The retired runner's container stopped and removed when it is there — its name passed {@link
   * LegacyAdoption} — and its volume asked after: an adopted volume is never created, so one that is
   * not there fails the lease rather than letting {@code -v} make it empty.
   */
  private Optional<String> takeOver(
      String leaseId, Adopt adopt, ContainersDriver driver, Duration deadline) {
    try {
      if (containers.exists(adopt.container())) {
        Optional<String> gone = stopAndRemove(driver, adopt.container(), deadline);
        if (gone.isPresent()) {
          return gone;
        }
        LOG.infof(
            "system-runner removed the retired runner's %s for lease %s", adopt.container(), leaseId);
      }
      return volumes.adoptedMissing(docker, adopt.volume());
    } catch (RuntimeException e) {
      return Optional.of(e.getMessage());
    }
  }

  private Outcome create(
      LeaseEntry entry,
      SlotPolicy policy,
      String name,
      String workVolume,
      String mounts,
      RunnerSession session) {
    String leaseId = entry.leaseId();
    ContainersDriver driver = session.driver();
    Duration deadline = docker.deadline();
    BuildPlane plane = null;
    SlotPolicy.Build build = null;
    if (policy.buildNetwork) {
      plane = buildPlane.get();
      build =
          new SlotPolicy.Build(plane.names().network(), plane.names().address());
    }
    // qits-3601: the entry's memory, when it has one, replaces the spec's, so a recreate keeps a
    // resize; swap is docker's default for it, twice the memory, as docker update sets it
    LeaseSpec spec = entry.spec();
    if (entry.memory() != null) {
      Limits l = spec.limits();
      spec =
          new LeaseSpec(
              spec.image(),
              spec.env(),
              spec.user(),
              new Limits(entry.memory(), null, l.pidsLimit(), l.cpus(), l.oomScoreAdj()),
              spec.mountPolicy(),
              spec.requires());
    }
    // qits-3959: a request lease that builds its images itself, with user namespaces of its own
    // (apparmor=unconfined on a host with AppArmor). Should none be given, it runs as a plain
    // RELEASE lease: its builds then take the shared builder.
    UserNamespaces nested = null;
    String builderRegistries = null;
    if (policy.imageBuilder(spec)) {
      try {
        nested = userNamespaces.get(Integer.parseInt(spec.user())).orElse(null);
      } catch (java.io.UncheckedIOException e) {
        return failed(leaseId, "its image builder cannot be given user namespaces: " + e.getMessage());
      }
      if (nested == null) {
        LOG.warnf(
            "system-runner runs lease %s without its own image builder", leaseId);
        Map<String, String> env = new java.util.LinkedHashMap<>(spec.env());
        env.remove(SystemRunnerProtocol.RELEASE_IMAGE_BUILDER);
        spec =
            new LeaseSpec(
                spec.image(), env, spec.user(), spec.limits(), spec.mountPolicy(), spec.requires());
      } else {
        // qits-3959: the registry tables the shared builder pulls with now — the node cache first
        // while it serves — so the request's own buildkitd pulls as a shared build does. Decided
        // here, never hashed, like the node's artifacts values.
        builderRegistries = buildPlane.get().registryToml();
      }
    }
    // qits-4030: never made while the mirror's git is on but not routed: it could miss the objects
    // the preparer's checkout makes its store borrow, for its whole life
    Optional<String> mirrorWaits =
        nodeGit == null ? Optional.empty() : nodeGit.waits(policy, entry);
    if (mirrorWaits.isPresent()) {
      if (awaitingMirror.add(leaseId)) {
        LOG.infof("system-runner makes lease %s later: %s", leaseId, mirrorWaits.get());
      }
      return Outcome.starting(mirrorWaits.get());
    }
    awaitingMirror.remove(leaseId);
    // qits-3545: decided here, never hashed, so a running lease keeps what it was created with
    NodeGitObjectsView.Seen mirrorObjects =
        nodeGit == null ? NodeGitObjectsView.Seen.NONE : nodeGit.of(policy, entry);
    ContainerSpec container;
    try {
      container =
          policy.containerSpec(
              name,
              spec,
              (policy.step || policy.type == eu.wohlben.qits.systemrunner.protocol.SlotType.IMAGE_BUILD)
                      && !policy.preparer()
                  ? volumes.mounts(workVolume).withWorkKey(entry.workVolume())
                  : volumes.mounts(workVolume),
              build,
              leaseNetwork.name(),
              nodeArtifacts.apply(policy.nodeArtifacts),
              mirrorObjects.env(),
              entry.imageBuild(),
              builderRegistries,
              spec.requires().isEmpty() ? null : kvm.probe().orElse(null));
    } catch (IllegalArgumentException | IllegalStateException refused) {
      return failed(leaseId, "the lease spec was refused: " + refused.getMessage());
    }
    // qits-3510: the request's git store read-only over its work volume. Only a work volume bound
    // into the release work volume has a git directory the preparer's checkout fills; a plain or
    // adopted one has none, and is refused rather than run with a writable store.
    boolean gitReadOnly = policy.gitReadOnly(entry);
    boolean bound = policy.workVolume && !policy.preparer() && bound(entry);
    if (policy.workVolume && !policy.preparer() && !bound && releaseWork.unsure().isPresent()) {
      // a plain volume would stay plain: the preparer never sees it (qits-3956)
      return silent(leaseId, releaseWork.unsure().get(), true);
    }
    List<VolumeView> views = new ArrayList<>(mirrorObjects.views());
    if (gitReadOnly) {
      if (entry.adopt() != null || !bound) {
        return failed(
            leaseId,
            "mount policy "
                + MountPolicy.GIT_READ_ONLY
                + " needs the request's work volume bound into the release work volume, and this"
                + " target runs no release preparer");
      }
      try {
        views.addAll(
            SlotPolicy.gitViews(volumes.workGit(entry.workVolume()), entry.workVolume()));
      } catch (IllegalArgumentException refused) {
        return failed(leaseId, "the lease spec was refused: " + refused.getMessage());
      }
    }
    Optional<Outcome> notYet = awaitingImages(leaseId, entry.spec().image(), plane, session);
    if (notYet.isPresent()) {
      return notYet.get();
    }
    if (policy.preparer()) {
      ContainersDriver.OpResult root = releaseWork.ensureRoot(driver, deadline);
      if (!root.ok()) {
        return unable(
            leaseId,
            "docker could not create the volume " + workVolume + ": " + brief(root.detail()),
            true);
      }
    } else if (policy.workVolume && entry.adopt() == null) {
      if (bound) {
        Optional<String> notBound = releaseWork.ensure(driver, entry.workVolume(), deadline);
        if (notBound.isPresent()) {
          return unable(leaseId, notBound.get(), true);
        }
        if (gitReadOnly) {
          // qits-3510: <key>/git made, and its volume bound to it, before the container exists
          Optional<String> noGit = releaseWork.ensureGit(driver, entry.workVolume(), deadline);
          if (noGit.isPresent()) {
            return unable(leaseId, noGit.get(), true);
          }
        }
      } else {
        ContainersDriver.OpResult work = volumes.ensureWork(driver, entry.workVolume(), deadline);
        if (!work.ok()) {
          return unable(
              leaseId,
              "docker could not create the volume " + workVolume + ": " + brief(work.detail()),
              true);
        }
      }
    }
    if (plane != null) {
      Optional<String> notUp = plane.ensure();
      if (notUp.isPresent()) {
        return unable(leaseId, "the build plane is not up: " + brief(notUp.get()), true);
      }
    }
    // Made sure of at every create, so one removed by hand is made again; no bridge fallback,
    // which would bring back the resolv.conf the lease network exists to avoid (qits-2269).
    Optional<String> noNetwork = leaseNetwork.ensure();
    if (noNetwork.isPresent()) {
      return unable(leaseId, brief(noNetwork.get()), true);
    }
    // A RELEASE lease (qits-3372) mounts no node volume: its work volume is all it has.
    List<String> nodeVolumes =
        new ArrayList<>(policy.agentVolumes() ? volumes.owned() : List.of());
    if (policy.nodeGit) {
      // qits-3003: made here too, labelled, so the -v never makes it unlabelled
      nodeVolumes.add(volumes.nodeGit());
    }
    for (String node : nodeVolumes) {
      ContainersDriver.OpResult made = volumes.ensureNode(driver, node, deadline);
      if (!made.ok()) {
        return unable(
            leaseId,
            "docker could not create the volume " + node + ": " + brief(made.detail()),
            true);
      }
    }
    if (policy.agentVolumes()) {
      seedFirstRunKeys(leaseId, entry.spec().image(), driver);
    }
    Map<String, String> labels = new LinkedHashMap<>(session.own().labels(leaseId));
    labels.put(LeaseContainers.slotTypeLabel(identity), entry.slotType().name());
    labels.put(LeaseContainers.specHashLabel(identity), entry.specHash());
    labels.put(LeaseContainers.mountsLabel(identity), mounts);
    if (entry.generation() > 0) {
      // Only above 0: a lease the owner never refreshed keeps the labels it had before qits-2091.
      labels.put(LeaseContainers.generationLabel(identity), Long.toString(entry.generation()));
    }
    // Both asked at every create and still never hashed: the labels above are the server's spec,
    // the runner's mounts and the owner's generation, so the runner does not recreate a lease when
    // qits-dns's VIP moves or the node tunnel comes or goes (qits-2068) — it reports a lease whose
    // resolvers went stale, and the owner refreshes it through the generation (qits-2091). The
    // tunnel only off the platform host; on it, no qits-dns list is no lease (qits-3261).
    PlatformDns.Applied platform = platformDns.apply(container, name);
    if (platform.refused()) {
      return unable(leaseId, platform.refusal(), true);
    }
    ContainerSpec run = nodeTunnel.apply(platform.spec(), name);
    boolean onOverlay = run.extraNetworks().contains(PlatformDns.NETWORK);
    Optional<String> notUp =
        launch(
            leaseId, run, name, labels, policy.lifecycle(), views, nested, plane, driver, deadline);
    if (notUp.isPresent()) {
      return unable(leaseId, notUp.get(), true);
    }
    // qits-3983: created with the entry's memory, so docker holds it at that entry's generation
    Long createdWith = bytes(entry.memory());
    if (createdWith != null) {
      applied(entry, createdWith);
    }
    LOG.infof(
        "system-runner runs %s lease %s as %s on %s%s",
        entry.slotType(),
        leaseId,
        name,
        run.network(),
        onOverlay
            ? " and " + PlatformDns.NETWORK + ", resolvers " + run.dns()
            : NodeTunnel.on(run) ? " via the node tunnel, resolvers " + run.dns() : "");
    return Outcome.of(LeaseState.RUNNING);
  }

  /**
   * Make the lease's container, join it to each further network, and only then start it
   * (qits-2270). Empty on success, else the lease's failure detail.
   *
   * <p>The order is the fix. A container on {@code bridge} alone has the {@code --dns} servers in
   * its {@code /etc/resolv.conf} as they are. Once it is on a second, user-defined network, docker
   * writes {@code 127.0.0.11} there: its embedded DNS, which asks the servers in order. A container
   * started before the join runs with the raw list for a moment. musl asks all
   * servers at once and takes the first answer, so a public upstream could answer a private name
   * with the public edge. Joined before the start, the process only ever sees the embedded DNS.
   *
   * <p>So no {@code docker run}: the driver's run starts the container before its {@code
   * extraNetworks} join. The create argv is the driver's own ({@link DockerArgv#create}: its run
   * argv, flag for flag, as a {@code docker create}), so the container's shape stays the driver's.
   * The joins are {@code qits-private} first, then the build network. Any failure docker answers
   * removes the container, which never started. Where docker does not answer, it may have done what
   * it was asked, or still do it, so the container stays for {@link #resume} (qits-4383).
   */
  private Optional<String> launch(
      String leaseId,
      ContainerSpec run,
      String name,
      Map<String, String> labels,
      LifecyclePolicy lifecycle,
      List<VolumeView> views,
      UserNamespaces userNamespaces,
      BuildPlane plane,
      ContainersDriver driver,
      Duration deadline) {
    List<String> create;
    try {
      create =
          DockerArgv.create(
              docker.binary(),
              new LabelNamespace(identity.driverNamespace()),
              name,
              run,
              labels,
              lifecycle,
              "",
              views,
              userNamespaces);
    } catch (RuntimeException refused) {
      return Optional.of("docker could not run " + name + ": " + refused.getMessage());
    }
    unstarted.put(leaseId, List.copyOf(run.extraNetworks()));
    RunnerDocker.Result created = docker.run(create, deadline);
    if (!created.ok()) {
      if (DockerSilence.unsettled(created.detail())) {
        return Optional.of("docker could not run " + name + ": " + brief(created.detail()));
      }
      unstarted.remove(leaseId);
      // A create that failed half way can leave the container behind.
      discard(driver, name, deadline);
      return Optional.of("docker could not run " + name + ": " + brief(created.detail()));
    }
    return start(leaseId, name, plane, driver, deadline);
  }

  /**
   * The rest of {@link #launch} for a container that is made: the joins, where one made before
   * counts, and the start.
   */
  private Optional<String> start(
      String leaseId, String name, BuildPlane plane, ContainersDriver driver, Duration deadline) {
    for (String network : unstarted.getOrDefault(leaseId, List.of())) {
      RunnerDocker.Result joined =
          docker.run(DockerArgv.networkConnect(docker.binary(), network, name), deadline);
      if (!joined.ok() && !joined.detail().contains("already exists in network")) {
        return notStarted(
            leaseId,
            name,
            "docker could not run " + name + " and join it to " + network + ": "
                + brief(joined.detail()),
            driver,
            deadline);
      }
    }
    if (plane != null) {
      Optional<String> joined = plane.connect(name);
      if (joined.isPresent()) {
        return notStarted(leaseId, name, brief(joined.get()), driver, deadline);
      }
    }
    ContainersDriver.OpResult started =
        DockerSilence.worded(driver.start(name, deadline), "start", deadline);
    if (!started.ok()) {
      return notStarted(
          leaseId,
          name,
          "docker could not start " + name + ": " + brief(started.detail()),
          driver,
          deadline);
    }
    unstarted.remove(leaseId);
    return Optional.empty();
  }

  /** {@code why}, the container removed first when it is docker's answer. */
  private Optional<String> notStarted(
      String leaseId, String name, String why, ContainersDriver driver, Duration deadline) {
    if (!DockerSilence.unsettled(why)) {
      unstarted.remove(leaseId);
      discard(driver, name, deadline);
    }
    return Optional.of(why);
  }

  /** Remove a container that never started; one already gone counts as gone. */
  private static void discard(ContainersDriver driver, String name, Duration deadline) {
    ContainersDriver.OpResult gone = remove(driver, name, deadline);
    if (!gone.ok() && !TargetVolumes.absent(gone.detail())) {
      LOG.warnf("system-runner could not remove %s after a failed start: %s", name, gone.detail());
    }
  }

  /**
   * Claude Code's first-run keys on the credential volume an agent lease is about to mount
   * (qits-2088): they are not login state, so a volume nobody signed in on yet — a new target, or
   * one whose probe has not run — gets them before the lease's CLI could stop at its onboarding
   * screen. {@link ClaudeFirstRun#ensure} checks first, so a seeded volume costs one short {@code
   * docker run}, under the probe's deadline. Run in the probe image when it is on the node — never
   * pulled here, under the converge lock — else in the lease's own, which is. A merge that fails
   * never fails the lease: it is logged, and the next probe tries again.
   */
  private void seedFirstRunKeys(String leaseId, String leaseImage, ContainersDriver driver) {
    try {
      String probe = probeImage.get();
      String image =
          probe != null && !probe.isBlank() && NodeImages.present(docker, probe)
              ? probe
              : leaseImage;
      RunnerDocker.Result keys = firstRun.ensure(driver, image);
      if (!keys.ok()) {
        LOG.warnf(
            "system-runner could not write claude's first-run keys before lease %s (exit %d): %s",
            leaseId, keys.exitCode(), brief(keys.detail()));
      }
    } catch (RuntimeException e) {
      LOG.warnf(
          "system-runner could not write claude's first-run keys before lease %s: %s",
          leaseId, e.getMessage());
    }
  }

  /** A graceful stop, then the removal; either already gone counts as gone. Empty on success. */
  private static Optional<String> stopAndRemove(
      ContainersDriver driver, String name, Duration deadline) {
    ContainersDriver.OpResult stopped = driver.stop(name, deadline);
    if (!stopped.ok() && !TargetVolumes.absent(stopped.detail())) {
      LOG.warnf("system-runner could not stop %s before removing it: %s", name, stopped.detail());
    }
    ContainersDriver.OpResult gone = remove(driver, name, deadline);
    if (!gone.ok() && !TargetVolumes.absent(gone.detail())) {
      return Optional.of("docker could not remove " + name + ": " + brief(gone.detail()));
    }
    return Optional.empty();
  }

  private static ContainersDriver.OpResult remove(
      ContainersDriver driver, String name, Duration deadline) {
    return DockerSilence.worded(driver.remove(name, deadline), "rm", deadline);
  }

  /**
   * Something the lease needs is not there: {@link #silent} when {@code detail} holds no answer of
   * docker's, else {@link #failed}.
   */
  private Outcome unable(String leaseId, String detail, boolean idle) {
    return DockerSilence.unsettled(detail)
        ? silent(leaseId, detail, idle)
        : failed(leaseId, detail);
  }

  /**
   * Docker did not say, or did not remove what is there (qits-4383): the lease waits. {@code idle}:
   * docker answered in this very convergence that the lease has no container, or one that does not
   * run; only then is it given up, after {@link #SILENT_MAX} without a convergence that docker
   * answered.
   */
  private Outcome silent(String leaseId, String detail, boolean idle) {
    if (idle) {
      Instant since = silentSince.computeIfAbsent(leaseId, ignored -> clock.instant());
      if (!clock.instant().isBefore(since.plus(SILENT_MAX))) {
        return failed(
            leaseId,
            "docker did not start it within " + SILENT_MAX.toMinutes() + " min: " + detail);
      }
    }
    LOG.warnf("system-runner tries lease %s again at the next estate: %s", leaseId, detail);
    return new Outcome(
        LeaseState.STARTING, null, "waits for docker: " + detail, true);
  }

  private static Outcome failed(String leaseId, String detail) {
    LOG.warnf("system-runner could not converge lease %s: %s", leaseId, detail);
    return Outcome.failed(detail);
  }

  /** The tail of docker's words: the last 400 characters, where its error is. */
  static String brief(String text) {
    String s = text == null ? "" : text.strip();
    return s.length() > 400 ? "…" + s.substring(s.length() - 400) : s;
  }
}
