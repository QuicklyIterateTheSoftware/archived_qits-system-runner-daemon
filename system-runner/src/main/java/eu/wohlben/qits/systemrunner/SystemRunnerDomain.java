package eu.wohlben.qits.systemrunner;

import eu.wohlben.qits.containers.driver.ContainersDriver;
import eu.wohlben.qits.containers.driver.docker.DockerArgv;
import eu.wohlben.qits.containers.driver.docker.SwarmArgv;
import eu.wohlben.qits.runner.protocol.Ack;
import eu.wohlben.qits.runner.protocol.DomainCodec;
import eu.wohlben.qits.runner.protocol.RunnerCapabilities;
import eu.wohlben.qits.runner.protocol.UpgradeReady;
import eu.wohlben.qits.runner.toolkit.HostFacts;
import eu.wohlben.qits.runner.toolkit.HousekeepingPass;
import eu.wohlben.qits.runner.toolkit.NodeRecords;
import eu.wohlben.qits.runner.toolkit.RunnerDocker;
import eu.wohlben.qits.runner.toolkit.RunnerDomain;
import eu.wohlben.qits.runner.toolkit.RunnerIdentity;
import eu.wohlben.qits.runner.toolkit.RunnerSession;
import eu.wohlben.qits.runner.toolkit.RunnerSettings;
import eu.wohlben.qits.runner.toolkit.SuccessorNetworking;
import eu.wohlben.qits.runner.toolkit.TeardownItem;
import eu.wohlben.qits.runner.toolkit.health.HealthChecks;
import eu.wohlben.qits.runner.toolkit.health.HealthContext;
import eu.wohlben.qits.runner.toolkit.health.RunnerHealthCheck;
import eu.wohlben.qits.runner.toolkit.health.SessionFacts;
import eu.wohlben.qits.systemrunner.protocol.DesiredState;
import eu.wohlben.qits.systemrunner.protocol.Docker;
import eu.wohlben.qits.systemrunner.protocol.DockerResult;
import eu.wohlben.qits.systemrunner.protocol.DockerStatus;
import eu.wohlben.qits.systemrunner.protocol.Estate;
import eu.wohlben.qits.systemrunner.protocol.Exec;
import eu.wohlben.qits.systemrunner.protocol.ExecExited;
import eu.wohlben.qits.systemrunner.protocol.ExecOp;
import eu.wohlben.qits.systemrunner.protocol.ExecReport;
import eu.wohlben.qits.systemrunner.protocol.ExecResult;
import eu.wohlben.qits.systemrunner.protocol.HealthCheck;
import eu.wohlben.qits.systemrunner.protocol.HealthChecked;
import eu.wohlben.qits.systemrunner.protocol.Inventory;
import eu.wohlben.qits.systemrunner.protocol.LeaseEntry;
import eu.wohlben.qits.systemrunner.protocol.LeaseReport;
import eu.wohlben.qits.systemrunner.protocol.LeaseState;
import eu.wohlben.qits.systemrunner.protocol.LoginPresence;
import eu.wohlben.qits.systemrunner.protocol.LoginState;
import eu.wohlben.qits.systemrunner.protocol.ProbeLogin;
import eu.wohlben.qits.systemrunner.protocol.SignIn;
import eu.wohlben.qits.systemrunner.protocol.SignInCancel;
import eu.wohlben.qits.systemrunner.protocol.SignInCode;
import eu.wohlben.qits.systemrunner.protocol.SignInProgress;
import eu.wohlben.qits.systemrunner.protocol.SignInState;
import eu.wohlben.qits.systemrunner.protocol.SlotType;
import eu.wohlben.qits.systemrunner.protocol.SystemRunnerAck;
import eu.wohlben.qits.systemrunner.protocol.SystemRunnerCapabilities;
import eu.wohlben.qits.systemrunner.protocol.SystemRunnerCodec;
import eu.wohlben.qits.systemrunner.protocol.SystemRunnerMessage;
import eu.wohlben.qits.systemrunner.protocol.SystemRunnerProtocol;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import org.jboss.logging.Logger;

/**
 * <b>What the target runner is for</b>, as qits-runner-toolkit's {@link RunnerDomain}: the toolkit
 * owns registration, the bearer, the socket, the slot ledger, self-update, decommission, the
 * heartbeat and housekeeping; this class owns the target frames and the lease containers. Its shape
 * is qits-projects-desk-runner-daemon's {@code DeskRunnerDomain}: the server pushes an {@code
 * estate}, the runner answers with an {@code inventory}. There is no pull: qits-system allocates,
 * and never sends a {@code backlog}, so the ledger never sends a {@code reserve}.
 *
 * <p><b>The {@code estate} is the whole desired state</b>: every lease placed on this target, each
 * converged by {@link LeaseLauncher} under its slot type's {@link SlotPolicy}. A lease the runner
 * does not hold is started; a held lease that is missing is stopped and removed ({@link
 * #removeOutside}, never before an {@code estate} on the current connection), one that is
 * {@code ENDED} likewise; a {@code specHash} change recreates the container. A work volume is never
 * removed with its lease, only on an {@code estate.purges} entry ({@link #purge}).
 *
 * <p><b>A slot is a running lease</b>, counted by the toolkit's slot ledger and fed from docker, so
 * the {@code Hello}'s {@code heldLeases} names what a reconnecting runner still runs. Nothing here
 * decides placement: the server records {@code capabilities.slots} as the reported figure only —
 * the target's total is the server's own, decided from the target's memory and an operator's
 * setting, and sent back as {@code ack.slots()} in every {@code Ack} ({@code 0} while the target is
 * quarantined), re-sent whenever it changes.
 *
 * <p><b>No pull runs under the converge lock</b> (qits-1543): a lease whose image, or whose
 * builder's image, is not on the node is reported {@code STARTING}, {@code pulling <image> since
 * <instant>}, while {@link ImagePulls} pulls it on its own threads, and the convergence goes on to
 * the next entry — so an end, a lease whose image is here and the {@code inventory} never wait
 * behind a multi-gigabyte cold pull. The pull's end converges the latest {@code estate} again. A
 * running pull is logged once a minute with how long it has run.
 *
 * <p><b>Rollover never drains.</b> {@link #quiescent()} is "no convergence in flight", never "holds
 * nothing": a lease container is node state that outlives the runner process, and its successor
 * adopts it by label at its session start.
 *
 * <p><b>The {@code inventory}</b> goes out at the {@code Ack}, around every convergence, and when
 * the periodic look sees a change; a listing docker did not answer is never sent — read as empty,
 * it would tell the server every lease is gone.
 *
 * <p><b>Each lease's resolvers are reported, never acted on</b> (qits-2091): a lease container's
 * {@code --dns} servers ride its report, with {@code resolversStale} when the node's resolver
 * choice ({@link NodeResolvers}, asked from the periodic look off the converge lock and kept a
 * minute) is not the container's first one — a lease created before qits-dns was its first
 * resolver (qits-3261: one created with a private edge's VIP), or while the node tunnel did not
 * answer. A WORKSPACE or DESK lease not on the lease network ({@link LeaseNetwork},
 * qits-2269) — one created on {@code bridge} before it — is stale whatever its
 * resolvers, so the owner's refresh moves it over. One WARN per lease that turns stale, none per
 * look; the runner never recreates a lease for it. The owner does, by raising the entry's {@code
 * generation}.
 */
public final class SystemRunnerDomain implements RunnerDomain<SystemRunnerMessage> {

  private static final Logger LOG = Logger.getLogger(SystemRunnerDomain.class);

  private static final SystemRunnerCodec CODEC = new SystemRunnerCodec();

  /** The node records' bucket is {@code _service/qits-target-<target id>} (qits-3206). */
  static final String NODE_RECORDS_PREFIX = "qits-target-";

  /** The node records' one resource attribute of their own: the target id. */
  static final String TARGET_ID = "qits.target.id";

  /**
   * The node's clocks: how often docker is looked at for a change to report, the login probe's —
   * every five minutes while either login is not PRESENT, hourly otherwise — and how often the
   * node's live use is sent ({@code usage}, qits-3963; zero sends none).
   */
  record Timing(
      Duration lookEvery,
      Duration loginAbsentEvery,
      Duration loginPresentEvery,
      Duration usageEvery) {

    /** The three clocks before qits-3963: no {@code usage} frame, as a suite wants by default. */
    Timing(Duration lookEvery, Duration loginAbsentEvery, Duration loginPresentEvery) {
      this(lookEvery, loginAbsentEvery, loginPresentEvery, Duration.ZERO);
    }

    static Timing defaults() {
      return new Timing(
          Duration.ofSeconds(15), Duration.ofMinutes(5), Duration.ofHours(1), Duration.ofSeconds(5));
    }
  }

  private final RunnerIdentity identity = SystemRunnerIdentity.IDENTITY;
  private final RunnerDocker docker;
  private final String targetId;
  private final int slots;

  /**
   * {@code QITS_SYSTEM_RUNNER_SELF_UPDATE} (qits-4786): a runner that rolls itself over pulls its
   * new image before it drains ({@link #pullsBeforeDrain}) and says so in its {@code Hello}; a
   * deployer-managed one ignores every {@code Upgrade}, so it announces nothing of the kind.
   */
  private final boolean selfUpdate;
  private final TargetNames names;
  private final TargetVolumes volumes;

  /** The estate's work keys already logged as unnameable, so each is logged once (qits-3372). */
  private final Set<String> unnameableWorkKeys = ConcurrentHashMap.newKeySet();
  private final LeaseContainers containers;
  private final LeaseLauncher launcher;
  private final LoginProbe loginProbe;
  private final SignIns signIns;

  /** The node's and the lease containers' memory facts, sampled before every inventory. */
  private final MemorySampler memory;

  /** The node's live CPU, memory and disk use, sampled for each {@code usage} frame (qits-3963). */
  private final HostUsage hostUsage;

  /** At most this many image pulls run at once; one per image reference ({@link ImagePulls}). */
  static final int PULL_THREADS = 2;

  /** How often every running pull is logged with how long it has run. */
  static final Duration PULL_PROGRESS_EVERY = Duration.ofMinutes(1);

  /** The image pulls' threads: bounded, off the converge lock. */
  private final ThreadPoolExecutor pullWork;

  /** The warm pulls' one thread (qits-1692): never the lease pulls', so a lease never waits. */
  private final ThreadPoolExecutor warmWork;

  /** The one thread a settled pull converges the latest estate again on. */
  private final ThreadPoolExecutor reconvergeWork;

  /** A re-convergence is queued: settled pulls coalesce into one. */
  private final AtomicBoolean reconvergeQueued = new AtomicBoolean();

  private final ImagePulls pulls;

  /**
   * Whether a speculative pull (warm, or the pre-pull at the {@code Ack}) leaves the disk its
   * reserve (qits-4266); {@link Main} sets the reserve read from the environment.
   */
  private volatile PullRoom pullRoom;

  /** The old platform images: the housekeeping's pass, and the sweep after a pull on NODE. */
  private final LeaseImagesPass leaseImages;

  /** The one thread the sweep after a pull runs on (qits-4266), never a pull's or a frame's. */
  private final ThreadPoolExecutor sweepWork;

  /** A sweep after a pull is queued: pulls that settle together coalesce into one. */
  private final AtomicBoolean sweepQueued = new AtomicBoolean();

  /** The sign-ins' slow steps: a thread each while one runs, so none waits on a probe or a tick. */
  private final ExecutorService signInWork;

  /**
   * How long {@link #close} waits for its threads once it has interrupted them; the toolkit's
   * {@code RunnerRuntime} waits as long for its own.
   */
  static final long INTERRUPTED_THREADS_MILLIS = 5_000;

  /** At most this many {@code docker} frames run at once; the rest wait their turn. */
  static final int DOCKER_THREADS = 4;

  /** The {@code docker} frames' threads: an exec may take minutes, so never the socket's. */
  private final ThreadPoolExecutor dockerWork;

  private final DockerOperations dockerOps;

  /** The host cleanups (qits-4261): the GC docker ops and {@link HostCleanupPass}. */
  private final HostCleanup hostCleanup;
  private final ReleaseWork releaseWork;
  private final LeaseExecs execs;

  /** The log of slow docker calls (qits-4386). */
  private final SlowDockerCalls slowCalls;

  /** The build plane under the environment's settings alone: what every {@code Ack} merges over. */
  private final BuildPlane basePlane;

  /**
   * Whether the node tunnel answers, and its resolvers: a lease's at its create ({@link
   * LeaseLauncher}), the builder's at each {@link BuildPlane#ensure} (through {@link
   * SteadyResolvers}, qits-2260) and the successor's at each
   * rollover ({@link #successorDns()}) — always asked afresh (qits-2068, qits-2090).
   */
  private final NodeTunnel nodeTunnel;

  /**
   * qits-dns on {@code qits-private}, where the node's daemon has the overlay: a lease's resolvers
   * at its create ({@link LeaseLauncher}) and the successor's at each rollover ({@link
   * #successorNetworking()}, qits-2775, qits-3261).
   */
  private final PlatformDns platformDns;

  /** Keeps the node's {@code qits-node-tunnel} at the served one (qits-2385). */
  private final NodeTunnelUpdate nodeTunnelUpdate;

  /** Clears stale UDP conntrack entries when a host-publishing container starts (qits-3554). */
  private final UdpConntrackSweep udpConntrack;

  /** The runner's own image, read once found ({@link NodeMirrorPlane#ownImage}). */
  private final Supplier<Optional<String>> selfImage;

  /** The image the node mirror's and the release work's helpers run: {@link #selfImage}, unless a suite names one. */
  private volatile Supplier<Optional<String>> mirrorHelperImage;

  /**
   * The build plane with the latest {@code Ack}'s registry mirrors merged in, and the node's image
   * cache while there is one (qits-3005).
   */
  private volatile BuildPlane buildPlane;

  /** Guards every write of {@link #buildPlane}: an {@code Ack}'s and a mirror convergence's. */
  private final Object planLock = new Object();

  /** The network WORKSPACE and DESK leases run on (qits-2269). */
  private final LeaseNetwork leaseNetwork;

  /** The node mirror and the git routing file (qits-3003), converged on {@link #mirrorWork}. */
  private final NodeMirrorPlane mirror;

  /** One thread: the mirror's convergence, which may pull its image, never on the converge lock. */
  private final ThreadPoolExecutor mirrorWork;

  /** A mirror convergence is queued and has not started: a second ask joins it. */
  private final AtomicBoolean mirrorQueued = new AtomicBoolean();

  /**
   * The removed CI slot type's caches are gone from the node (qits-3463, qits-4010): set once
   * {@link #retireCiCaches} saw them all gone; nothing makes them again. Only {@link #mirrorWork}
   * touches it.
   */
  private boolean ciCachesGone;

  /** One thread: another look at each smaller memory limit that waits (qits-4348). */
  private final ThreadPoolExecutor shrinkWork;

  /** A try of every shrink that waits is queued and has not started: a second ask joins it. */
  private final AtomicBoolean shrinksQueued = new AtomicBoolean();

  /** The next quick try ({@link #retryShrinksQuickly}) is scheduled. */
  private final AtomicBoolean quickQueued = new AtomicBoolean();

  /** How soon a shrink that was just held is tried again. */
  static final Duration SHRINK_RETRY_QUICK = Duration.ofMillis(2_500);

  private final HealthChecks healthChecks;
  private final Timing timing;
  private final Clock clock;

  /** The look tick and the login schedule; daemon threads, so they never hold the process. */
  private final ScheduledExecutorService timer;

  /** Estates under way or waiting: the rollover waits for zero, and only that. */
  private final AtomicInteger inFlight = new AtomicInteger();

  /** One convergence at a time: two frames never work on the node at once. */
  private final ReentrantLock converging = new ReentrantLock(true);

  /**
   * How long a container of this runner's that belongs to no lease is left alone (qits-4383): the
   * helpers carry its label too. The runner waits for one no longer than docker's deadline, but its
   * container may work on, as a purge of a large checkout does; past this it is taken as stuck.
   */
  static final Duration STRAY_AFTER = Duration.ofMinutes(10);

  /** Those containers, and when each was first seen; only under {@link #converging}. */
  private final Map<String, Instant> strays = new HashMap<>();

  /** The last convergence's failure per lease, for {@code inventory}'s FAILED; cleared by success. */
  private final Map<String, String> failures = new ConcurrentHashMap<>();

  /** The node's resolver choice, asked from the look tick and read by {@code inventory}. */
  private final NodeResolvers nodeResolvers;

  /**
   * The leases whose stale resolvers were warned of (qits-2091): one WARN when a lease turns stale,
   * forgotten when it clears or its container goes, so the look never repeats it.
   */
  private final Set<String> staleWarned = ConcurrentHashMap.newKeySet();

  /** The same for a WORKSPACE or DESK lease off the lease network, in its own words. */
  private final Set<String> offNetworkWarned = ConcurrentHashMap.newKeySet();

  /** The last convergence's STARTING words per lease for {@code inventory}: the pull it awaits. */
  private final Map<String, String> pullingDetails = new ConcurrentHashMap<>();
  private final Map<String, Optional<String>> imageDigests = new ConcurrentHashMap<>();

  /**
   * The finished image builds whose digest is not known, and since when (qits-4383): in the order
   * their logs were last asked for. Under {@link #inventoryLock}.
   */
  private final Map<String, Instant> undigested = new LinkedHashMap<>();

  /** The latest {@code estate}, kept across reconnects; null before the first. */
  private volatile Estate estate;

  /**
   * The newest {@code estate} to arrive, set as its frame is decoded on the socket's loop, so in
   * arrival order (qits-3678). The toolkit runs domain frames on a pool, concurrent and unordered,
   * so the order in which their threads reach {@link #onEstate} says nothing about which came last.
   * Kept across reconnects like {@link #estate}: every decoded frame is handed to the domain (one
   * parked on a session's Ack gate too), so this only ever names an estate whose own {@link
   * #onEstate} is still to come, and any later estate, on any connection, replaces it.
   */
  private volatile Estate newest;

  /** Held while {@link #onEstate} compares with {@link #newest} and stores {@link #estate}. */
  private final Object estateOrder = new Object();

  private final DomainCodec<SystemRunnerMessage> codec =
      new DomainCodec<>() {
        @Override
        public Class<SystemRunnerMessage> messageType() {
          return CODEC.messageType();
        }

        @Override
        public Set<String> types() {
          return CODEC.types();
        }

        @Override
        public Map<String, Object> encode(SystemRunnerMessage message) {
          return CODEC.encode(message);
        }

        @Override
        public SystemRunnerMessage decode(String type, Map<String, Object> map) {
          SystemRunnerMessage message = CODEC.decode(type, map);
          if (message instanceof Estate e) {
            newest = e;
          }
          return message;
        }
      };

  /** This connection's {@code estate} arrived: only then is anything removed. */
  private volatile boolean estateThisSession;

  /** The latest {@code Ack}'s keys: the slot images and the probe image. */
  private volatile SystemRunnerAck ack = new SystemRunnerAck(null, null, null);

  /** The docker engine's id and host name, once docker said them. */
  private volatile String engineId;

  private volatile String engineHost;

  /** The last login probe's answer, for the health check's {@code login}; null before one. */
  private volatile LoginState lastLogin;

  /** The last {@code inventory} sent, so the look reports only a change. */
  private volatile Inventory lastInventory;

  /** When this connection's {@code Ack} came, and its slots: the health check's session facts. */
  private volatile Instant connectedSince;

  private volatile Integer ackSlots;

  /**
   * The last positive total an {@code Ack} named (qits-2940): the builder's {@code max-parallelism}
   * falls back to it, so a quarantined target's {@code Ack} of {@code 0} does not move the stamp
   * back to the environment's own figure. 0 until one has.
   */
  private volatile int planSlots;

  /** Between this session's {@code Ack} and its loss. */
  private volatile boolean live;

  /** Set once this runner learns it was deleted: from then on it starts nothing. */
  private volatile boolean decommissioning;

  /**
   * Set first thing in {@link #close}: from then on no pool of this domain starts another docker
   * call, so the ones in flight are the last.
   */
  private volatile boolean closing;

  /** The handle the toolkit gave: the same across reconnects, null before the first session. */
  private volatile RunnerSession session;

  /**
   * Run first in {@link #onAck}, before the {@code Ack}'s keys are taken: a no-op but for the
   * suite, which holds an {@code Ack} back until the estate converged without it — exercising the
   * out-of-order delivery that qits-runner-javalib's Ack gate (qits-2513) now rules out in
   * production (qits-2475).
   */
  private volatile Runnable beforeAck = () -> {};

  /**
   * The node's {@code /dev/kvm} (qits-4172): the {@code Hello}'s {@code kvm} and the device a lease
   * that requires it gets. The host's own but for the suite, whose node has none.
   */
  private volatile KvmProbe kvmProbe = KvmProbe.HOST;

  private final Object inventoryLock = new Object();

  private ScheduledFuture<?> tick;
  private ScheduledFuture<?> usageTick;
  private ScheduledFuture<?> nextProbe;

  /** Where the kernel log is read from (qits-3206). */
  private final KernelLogSettings kernelLogSettings;

  private final Path stateDir;

  /**
   * The node readers (qits-3206), made and started at the first session and never again: they are
   * the node's, not the connection's, so a lost socket stops neither. Guarded by {@link
   * #nodeRecordsLock}.
   */
  private ContainerEvents containerEvents;

  private KernelLog kernelLog;

  private final Object nodeRecordsLock = new Object();

  /** Built by {@code RunnerLauncher} from the parsed settings, as every embedder's domain is. */
  public SystemRunnerDomain(RunnerSettings settings) {
    this(settings, ExternalVolumes.NONE);
  }

  /** The same, with the external node volumes {@link Main} parsed beside the settings. */
  SystemRunnerDomain(RunnerSettings settings, ExternalVolumes external) {
    this(settings, external, BuildkitSettings.DEFAULTS);
  }

  /**
   * The same, with the external node volumes and the build plane's settings {@link Main} parsed.
   */
  SystemRunnerDomain(RunnerSettings settings, ExternalVolumes external, BuildkitSettings buildkit) {
    this(settings, external, buildkit, Timing.defaults(), Clock.systemUTC());
  }

  /** The same domain with external node volumes and the node's clocks a suite shrinks. */
  SystemRunnerDomain(
      RunnerSettings settings, ExternalVolumes external, Timing timing, Clock clock) {
    this(settings, external, BuildkitSettings.DEFAULTS, timing, clock);
  }

  SystemRunnerDomain(
      RunnerSettings settings,
      ExternalVolumes external,
      BuildkitSettings buildkit,
      Timing timing,
      Clock clock) {
    this(settings, external, buildkit, timing, clock, SignInProcesses.FORKED);
  }

  /** The same, with the sign-ins' process seam a suite replaces. */
  SystemRunnerDomain(
      RunnerSettings settings,
      ExternalVolumes external,
      BuildkitSettings buildkit,
      Timing timing,
      Clock clock,
      SignInProcesses processes) {
    this(settings, external, buildkit, CgroupSettings.DEFAULTS, timing, clock, processes);
  }

  /** The same, with where the node's memory facts are read from ({@link CgroupSettings}). */
  SystemRunnerDomain(
      RunnerSettings settings,
      ExternalVolumes external,
      BuildkitSettings buildkit,
      CgroupSettings cgroups) {
    this(settings, external, buildkit, cgroups, true);
  }

  /**
   * The same, with the Claude hand-over's kill switch ({@link ClaudeHandOver#enabled}, {@code
   * QITS_SYSTEM_RUNNER_CLAUDE_HANDOVER}) and no kernel log.
   */
  SystemRunnerDomain(
      RunnerSettings settings,
      ExternalVolumes external,
      BuildkitSettings buildkit,
      CgroupSettings cgroups,
      boolean claudeHandover) {
    this(settings, external, buildkit, cgroups, claudeHandover, KernelLogSettings.OFF);
  }

  /**
   * {@link Main}'s: the same, with where the node's kernel log is read ({@link KernelLogSettings},
   * {@code QITS_SYSTEM_RUNNER_KMSG}, qits-3206).
   */
  SystemRunnerDomain(
      RunnerSettings settings,
      ExternalVolumes external,
      BuildkitSettings buildkit,
      CgroupSettings cgroups,
      boolean claudeHandover,
      KernelLogSettings kernelLog) {
    this(
        settings,
        external,
        buildkit,
        cgroups,
        Timing.defaults(),
        Clock.systemUTC(),
        SignInProcesses.FORKED,
        PlatformDns.RESOLV_CONF,
        NodeTunnel.UDP,
        claudeHandover,
        kernelLog);
  }

  /** The same, with the runner's own resolv.conf, which {@link PlatformDns} reads. */
  SystemRunnerDomain(
      RunnerSettings settings,
      ExternalVolumes external,
      BuildkitSettings buildkit,
      CgroupSettings cgroups,
      Timing timing,
      Clock clock,
      SignInProcesses processes) {
    this(
        settings,
        external,
        buildkit,
        cgroups,
        timing,
        clock,
        processes,
        PlatformDns.RESOLV_CONF,
        NodeTunnel.UDP);
  }

  /**
   * The suite's: another resolv.conf, and a node without the node tunnel ({@link
   * NodeTunnel#NEVER}), so a lease off the platform host runs with the node's resolvers.
   */
  SystemRunnerDomain(
      RunnerSettings settings,
      ExternalVolumes external,
      BuildkitSettings buildkit,
      CgroupSettings cgroups,
      Timing timing,
      Clock clock,
      SignInProcesses processes,
      Path resolvConf) {
    this(
        settings,
        external,
        buildkit,
        cgroups,
        timing,
        clock,
        processes,
        resolvConf,
        NodeTunnel.NEVER);
  }

  /**
   * Every seam: the root every other constructor ends in. {@code resolvConf} is where {@link
   * PlatformDns} and {@link NodeTunnel} read the upstream resolvers a lease gets after qits-dns's
   * VIP or the tunnel's address, and {@code tunnelProbe} asks whether the node tunnel's DNS
   * answers — both another for the suite only.
   */
  SystemRunnerDomain(
      RunnerSettings settings,
      ExternalVolumes external,
      BuildkitSettings buildkit,
      CgroupSettings cgroups,
      Timing timing,
      Clock clock,
      SignInProcesses processes,
      Path resolvConf,
      NodeTunnel.Probe tunnelProbe) {
    this(
        settings,
        external,
        buildkit,
        cgroups,
        timing,
        clock,
        processes,
        resolvConf,
        tunnelProbe,
        true);
  }

  /**
   * The same, with the Claude hand-over's kill switch (qits-2665). On, and with a qits-egress URL
   * derived from the server's ({@code https://egress.qits.<domain>/egress}), the login probe hands
   * the node's Claude login to qits-egress and a sign-in sends its login there; otherwise both
   * keep the login on the credential volume, as before.
   */
  SystemRunnerDomain(
      RunnerSettings settings,
      ExternalVolumes external,
      BuildkitSettings buildkit,
      CgroupSettings cgroups,
      Timing timing,
      Clock clock,
      SignInProcesses processes,
      Path resolvConf,
      NodeTunnel.Probe tunnelProbe,
      boolean claudeHandover) {
    this(
        settings,
        external,
        buildkit,
        cgroups,
        timing,
        clock,
        processes,
        resolvConf,
        tunnelProbe,
        claudeHandover,
        KernelLogSettings.OFF);
  }

  /**
   * The root, with where the node's kernel log is read (qits-3206); every other constructor but
   * {@link Main}'s passes {@link KernelLogSettings#OFF}, so no suite reads this machine's.
   */
  SystemRunnerDomain(
      RunnerSettings settings,
      ExternalVolumes external,
      BuildkitSettings buildkit,
      CgroupSettings cgroups,
      Timing timing,
      Clock clock,
      SignInProcesses processes,
      Path resolvConf,
      NodeTunnel.Probe tunnelProbe,
      boolean claudeHandover,
      KernelLogSettings kernelLog) {
    this.kernelLogSettings = kernelLog;
    this.stateDir = settings.stateDir();
    // qits-2503: the node's facts carry the builder's cap; qits-2568: and the width of its gate,
    // which placement caps the image-building leases by. qits-3957: both are the current plane's,
    // which follow the node's release memory the latest Ack named (bound below, once it exists).
    BuildkitSettings.Budget environment = buildkit.budget(null);
    this.memory =
        new MemorySampler(cgroups, environment.memoryBytes(), environment.width());
    this.hostUsage = new HostUsage(cgroups, settings.stateDir());
    this.docker = RunnerDocker.of(identity, settings);
    this.selfImage = NodeMirrorPlane.ownImage(docker);
    this.mirrorHelperImage = selfImage;
    this.targetId = settings.runnerId();
    this.slots = settings.slots();
    this.selfUpdate = settings.selfUpdate();
    this.names = new TargetNames(identity, settings.runnerId());
    this.volumes = new TargetVolumes(identity, settings.runnerId(), external);
    this.containers = new LeaseContainers(identity, settings.runnerId(), docker);
    this.nodeTunnel = new NodeTunnel(tunnelProbe, NodeTunnel.hostOf(settings.url()), resolvConf);
    NodeTunnelUpdate.NodeHost nodeHost =
        NodeTunnelUpdate.dockerHost(identity, settings.runnerId(), docker);
    String networkAccess = NodeTunnelUpdate.networkAccessUrl(settings.url());
    this.nodeTunnelUpdate =
        new NodeTunnelUpdate(
                networkAccess,
                settings.stateDir(),
                nodeHost,
                NodeTunnelUpdate.http(),
                () -> session.bearer())
            .withFile(
                new NodeTunnelFile(
                    networkAccess,
                    settings.runnerId(),
                    settings.stateDir(),
                    nodeHost,
                    NodeTunnelUpdate.http("application/json"),
                    () -> session.bearer(),
                    tunnelProbe,
                    NodeTunnel.hostOf(settings.url()),
                    duration -> Thread.sleep(duration.toMillis())));
    this.udpConntrack =
        new UdpConntrackSweep(
            docker,
            ContainerEvents.FORKED,
            selfImage,
            identity,
            settings.runnerId());
    this.basePlane =
        new BuildPlane(
            identity,
            settings.runnerId(),
            docker,
            buildkit,
            this.slots,
            new SteadyResolvers(nodeTunnel::resolvers, clock));
    this.buildPlane = basePlane;
    memory.budget(
        () -> {
          BuildPlane plane = buildPlane;
          return plane == null
              ? environment
              : new BuildkitSettings.Budget(plane.memoryCapBytes(), plane.concurrentBuilds());
        });
    // qits-3739: a kill in a lease's image build is in the builder's cgroup, not the lease's
    memory.builder(
        () -> {
          BuildPlane plane = buildPlane;
          return plane == null ? null : plane.builderId().orElse(null);
        });
    this.leaseNetwork = new LeaseNetwork(identity, settings.runnerId(), docker);
    this.pullWork = daemonPool("system-runner-pull", PULL_THREADS);
    this.reconvergeWork = daemonPool("system-runner-reconverge", 1);
    this.warmWork = daemonPool("system-runner-warm", 1);
    this.pulls =
        new ImagePulls(
            unlessClosing(pullWork),
            unlessClosing(warmWork),
            this::reconvergeSoon,
            clock,
            ImagePulls.FIRST_PULL_RETRY,
            ImagePulls.MAX_PULL_RETRY);
    this.pullRoom = PullRoom.of(docker, settings.stateDir(), PullRoom.Reserve.OFF);
    this.leaseImages = new LeaseImagesPass(this::imageScope, docker);
    this.sweepWork = daemonPool("system-runner-sweep", 1);
    pulls.afterEveryPull(this::afterPull);
    this.dockerWork = daemonPool("system-runner-docker", DOCKER_THREADS);
    this.hostCleanup =
        new HostCleanup(
            settings.runnerId(),
            docker,
            this::hostCleanupScope,
            this::protectedImages,
            this::runningBuilder,
            clock,
            this::imageBuildRunning,
            duration -> Thread.sleep(duration.toMillis()));
    this.dockerOps = new DockerOperations(identity, settings.runnerId(), docker, hostCleanup);
    this.releaseWork =
        new ReleaseWork(
            identity, settings.runnerId(), docker, volumes, () -> mirrorHelperImage.get());
    this.platformDns = new PlatformDns(docker, resolvConf);
    this.mirror =
        new NodeMirrorPlane(
            identity,
            settings.runnerId(),
            docker,
            leaseNetwork,
            () -> mirrorHelperImage.get(),
            this::registryPull,
            settings.stateDir(),
            basePlane.names().network(),
            basePlane::ensureNetwork);
    this.execs =
        new LeaseExecs(
            docker,
            names,
            containers,
            this::entryOf,
            this::holdsReleaseWork,
            mirror::artifactsFor,
            LeaseExecs.BASE,
            this::sendExecExited)
            .nodeMirror(
                () -> mirror.releaseWaits(ack.nodeMirror()),
                () -> {
                  BuildPlane plane = buildPlane;
                  return plane == null ? null : plane.registryToml();
                });
    this.slowCalls =
        new SlowDockerCalls(
            docker.binary(), execs::watches, SlowDockerCalls.SLOW, SlowDockerCalls.EVERY);
    this.mirrorWork = daemonPool("system-runner-mirror", 1);
    this.shrinkWork = daemonPool("system-runner-shrink", 1);
    RunnerDocker probeDocker =
        new RunnerDocker(identity, settings.dockerBinary(), LoginProbe.DEADLINE);
    String egress =
        claudeHandover ? NodeTunnelUpdate.applicationUrl(settings.url(), "egress") : null;
    if (!claudeHandover) {
      LOG.infof(
          "system-runner keeps the claude login on its credential volume: %s is false",
          identity.env(ClaudeHandOver.ENV));
    } else if (egress == null) {
      LOG.infof(
          "system-runner keeps the claude login on its credential volume: its server URL is not"
              + " https://system.<platform domain>, so no qits-egress URL derives");
    }
    this.loginProbe =
        new LoginProbe(
            identity,
            settings.runnerId(),
            probeDocker,
            volumes,
            clock,
            egress == null
                ? null
                : new ClaudeHandOver(
                    probeDocker,
                    volumes,
                    names,
                    EgressCredentialDoor.http(egress, this::bearer),
                    clock));
    this.launcher =
        new LeaseLauncher(
            identity,
            docker,
            names,
            volumes,
            containers,
            () -> buildPlane,
            pulls,
            platformDns,
            nodeTunnel,
            leaseNetwork,
            loginProbe.firstRun(),
            () -> ack.probeImage(),
            mirror::artifactsFor,
            releaseWork,
            new NodeGitObjectsView(docker, mirror, () -> ack.nodeMirror()),
            new UserNamespaceProfile(settings.stateDir()),
            () -> kvmProbe.probe(),
            new LeaseLauncher.ShrinkCheck() {
              @Override
              public LeaseExecs.Look look(
                  String leaseId, String container, long wanted, boolean kept, boolean clear) {
                return execs.look(leaseId, container, wanted, kept, clear);
              }

              @Override
              public Optional<LeaseLauncher.ShrinkWait> set(
                  String leaseId, LeaseExecs.Look look, Runnable set) {
                return execs.set(leaseId, look, set);
              }

              @Override
              public Optional<LeaseLauncher.ShrinkWait> whenIdle(
                  String leaseId, String container, Runnable act) {
                return execs.whenIdle(leaseId, container, act);
              }
            },
            clock);
    this.nodeResolvers = new NodeResolvers(platformDns, nodeTunnel, clock);
    this.healthChecks = new HealthChecks(docker.deadline().multipliedBy(3));
    TargetHealthChecks.registerDefaults(
        healthChecks, identity, targetId, () -> lastLogin, () -> buildPlane, resolvConf);
    healthChecks.register(
        RunnerHealthCheck.named(
            "nodeMirror", null, ctx -> TargetHealthChecks.nodeMirror(mirror, ack.nodeMirror())));
    this.timing = timing;
    this.clock = clock;
    ScheduledThreadPoolExecutor pool =
        new ScheduledThreadPoolExecutor(
            2,
            r -> {
              Thread t = new Thread(r, "system-runner-node");
              t.setDaemon(true);
              return t;
            });
    pool.setRemoveOnCancelPolicy(true);
    // A login probe or a sign-in's expiry still waiting when the domain closes never runs.
    pool.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
    this.timer = pool;
    long progressEvery = PULL_PROGRESS_EVERY.toMillis();
    timer.scheduleWithFixedDelay(
        pulls::logProgress, progressEvery, progressEvery, TimeUnit.MILLISECONDS);
    this.signInWork =
        Executors.newCachedThreadPool(
            r -> {
              Thread t = new Thread(r, "system-runner-sign-in");
              t.setDaemon(true);
              return t;
            });
    this.signIns =
        new SignIns(
            loginProbe,
            names,
            volumes,
            new RunnerDocker(identity, settings.dockerBinary(), LoginProbe.DEADLINE),
            processes,
            signInWork,
            timer,
            SignIns.DEADLINE,
            this::sendSignIn,
            () -> scheduleProbe(Duration.ZERO));
  }

  private static ThreadPoolExecutor daemonPool(String name, int threads) {
    ThreadPoolExecutor pool =
        new ThreadPoolExecutor(
            threads,
            threads,
            60,
            TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(),
            r -> {
              Thread t = new Thread(r, name);
              t.setDaemon(true);
              return t;
            });
    pool.allowCoreThreadTimeOut(true);
    return pool;
  }

  /**
   * {@code pool}, with every task it dequeues once the domain is closing dropped unrun: a pull
   * queued behind the running ones is not started by the pool's orderly shutdown.
   */
  private Executor unlessClosing(ExecutorService pool) {
    return task ->
        pool.execute(
            () -> {
              if (!closing) {
                task.run();
              }
            });
  }

  /**
   * The resolvers the toolkit starts this runner's successor with, asked at each rollover on the
   * self-update thread (qits-2090): the node tunnel's ({@link NodeTunnel#resolvers()}) where it
   * answers, so the next runner reaches the platform's names through the tunnel as its leases
   * do; empty — the toolkit's default, no {@code --dns} — on the platform host and on a node
   * without the tunnel. Never throws.
   */
  @Override
  public List<String> successorDns() {
    List<String> dns = nodeTunnel.resolvers();
    if (!dns.isEmpty()) {
      LOG.infof("system-runner starts its successor via the node tunnel, resolvers %s", dns);
    }
    return dns;
  }

  /**
   * Where the toolkit starts this runner's successor, asked at each rollover on the self-update
   * thread (qits-2775). Where the node's daemon has the overlay — the platform host — the successor
   * joins {@code qits-private} with qits-dns's VIP first and the runner's upstreams after ({@link
   * PlatformDns#successorResolvers()}, qits-3261), as its leases do. When that list cannot be made
   * there, it gets no resolvers and no network (logged at ERROR), never the node tunnel's or an
   * edge's: the toolkit cannot refuse a rollover, and a successor that cannot reach its server
   * times out and is removed while this runner stays. Off the platform host it is {@link
   * #successorDns()} and no network, the argv as before. Never throws.
   */
  /**
   * A self-updating runner pulls an {@code Upgrade}'s image while it still serves and drains only
   * once the pull succeeded (qits-4786), so a pin to an image that cannot be pulled costs it no
   * work. A deployer-managed runner ({@code QITS_SYSTEM_RUNNER_SELF_UPDATE=false}) never rolls
   * itself over, and keeps the toolkit's default.
   */
  @Override
  public boolean pullsBeforeDrain() {
    return selfUpdate;
  }

  /**
   * The pull for {@code version} succeeded and the toolkit drains this runner as soon as this
   * returns: tell qits-system with {@code UpgradeReady}, so it stops placing work here and waits for
   * the successor (qits-4786). On the self-update thread; the send is not awaited.
   */
  @Override
  public void onUpgradeReady(String version, RunnerSession session) {
    LOG.infof("system-runner pulled %s and drains for it", version);
    session.send(new UpgradeReady(version));
  }

  @Override
  public SuccessorNetworking successorNetworking() {
    PlatformDns.Lookup platform = platformDns.successorResolvers();
    if (platform.found()) {
      LOG.infof(
          "system-runner starts its successor on %s, resolvers %s",
          PlatformDns.NETWORK, platform.dns());
      return new SuccessorNetworking(platform.dns(), List.of(PlatformDns.NETWORK));
    }
    if (platform.overlay()) {
      return SuccessorNetworking.NONE;
    }
    return SuccessorNetworking.resolvers(successorDns());
  }

  @Override
  public DomainCodec<SystemRunnerMessage> codec() {
    return codec;
  }

  /**
   * The base's three facts and this target's own: {@code slots} (the server's total), {@code
   * engineId} and {@code hostname} from {@code docker info} (asked until docker answers once, and
   * the cgroup driver with them, for {@link MemorySampler}), the
   * credential volume every agent lease mounts, {@code buildkit: true}: every IMAGE_BUILD lease
   * gets the target's own builder ({@link BuildPlane}), and {@code kvm}: whether {@link KvmProbe}
   * finds a usable {@code /dev/kvm} now (qits-4172), and {@code pullsBeforeDrain}: whether this
   * runner updates itself ({@link #pullsBeforeDrain}, qits-4786).
   */
  @Override
  public RunnerCapabilities capabilities(HostFacts host) {
    if (engineId == null) {
      readEngine();
    }
    return capabilities(host.docker(), host.arch(), host.os()).toWire();
  }

  SystemRunnerCapabilities capabilities(boolean dockerHere, String arch, String os) {
    return new SystemRunnerCapabilities(
        dockerHere,
        arch,
        os,
        slots,
        engineId,
        engineHost,
        volumes.credential(),
        true,
        true,
        kvmProbe.probe().isPresent(),
        selfUpdate);
  }

  private void readEngine() {
    try {
      RunnerDocker.Result info =
          docker.run(
              DockerArgv.info(docker.binary(), "{{.ID}}|{{.Name}}|{{.CgroupDriver}}"));
      if (!info.ok()) {
        LOG.warnf("system-runner could not read the docker engine's id: %s", info.detail());
        return;
      }
      String[] f = info.stdout().strip().split("\\|", -1);
      String id = f.length > 0 ? f[0].strip() : "";
      String name = f.length > 1 ? f[1].strip() : "";
      memory.driver(f.length > 2 ? f[2].strip() : null);
      engineHost = name.isEmpty() ? null : name;
      engineId = id.isEmpty() ? null : id;
    } catch (RuntimeException e) {
      LOG.warnf("system-runner could not read the docker engine's id: %s", e.getMessage());
    }
  }

  /**
   * The running lease containers, read from docker, each reported to the slot ledger as held.
   * Nothing is removed here — the keep set is the server's {@code estate}, which arrives after the
   * {@code Ack}.
   */
  @Override
  public void onSessionStart(RunnerSession session, List<String> carried) {
    this.session = session;
    startNodeRecords(session);
    live = false;
    estateThisSession = false;
    pulls.newSession();
    holdRunning(session, null);
  }

  /**
   * The node's docker events and kernel log, shipped to the target's own bucket (qits-3206): {@code
   * _service/qits-target-<target id>}, resource {@code qits.target.id=<target id>} — never the
   * runner's own log's. Started once, the first time there is a session to ask for the shipper; on
   * daemon threads of their own, so they never hold the process, never delay a rollover ({@link
   * #quiescent()} does not count them) and are stopped only by {@link #close}.
   */
  private void startNodeRecords(RunnerSession session) {
    synchronized (nodeRecordsLock) {
      startNodeRecordsLocked(session);
    }
  }

  private void startNodeRecordsLocked(RunnerSession session) {
    if (containerEvents != null || closing || decommissioning) {
      return;
    }
    NodeRecords records;
    try {
      records =
          session.nodeRecords(
              NODE_RECORDS_PREFIX + session.runnerId(), Map.of(TARGET_ID, session.runnerId()));
    } catch (RuntimeException e) {
      LOG.warnf("system-runner ships no docker events or kernel lines: %s", e.getMessage());
      return;
    }
    containerEvents =
        new ContainerEvents(
            docker.binary(),
            names,
            stateDir,
            records,
            ContainerEvents.FORKED,
            Clock.systemUTC(),
            duration -> Thread.sleep(duration.toMillis()),
            ContainerEvents.HOLD);
    kernelLog =
        new KernelLog(
            kernelLogSettings,
            stateDir,
            records,
            Clock.systemUTC(),
            duration -> Thread.sleep(duration.toMillis()),
            KernelLog.RETRY,
            KernelLog.POLL,
            memory::leasesOfContainer);
    containerEvents.start();
    kernelLog.start();
  }

  /**
   * Admitted: the {@code Ack}'s slot and probe images are taken, the runner's own credential
   * volume and caches are made labelled (before an operator's login command could make the
   * credential volume unlabelled) — an external one is the operator's and is never made — the
   * {@code inventory} goes out, the look ticks from here on, and the login is probed.
   *
   * <p>Since qits-runner-javalib's Ack gate (qits-2513), an estate on this connection is delivered
   * only after this returns, so a first connection's first estate always meets the keys taken here.
   * The {@code estateThisSession} / {@link #reconvergeSoon} re-convergence below is kept as a
   * harmless defence: it no longer fires on a first connection, but would still cover a toolkit
   * that delivered an estate out of order.
   */
  @Override
  public void onAck(Ack ack, RunnerSession session) {
    beforeAck.run();
    this.session = session;
    try {
      this.ack = SystemRunnerAck.of(ack);
    } catch (IllegalArgumentException malformed) {
      LOG.warnf("system-runner ignored the Ack's own keys: %s", malformed.getMessage());
    }
    // Merged over the environment's plane, never the previous merge: the host sends its whole map
    // and its whole slot total. A changed map or figure changes the stamp, so the next image build
    // replaces the builder; a quarantined target's ack.slots() is 0, so the last positive figure
    // is kept, and the environment's own only before any.
    if (ack.slots() > 0) {
      planSlots = ack.slots();
    }
    replan();
    connectedSince = clock.instant();
    ackSlots = ack.slots();
    if (decommissioning) {
      return;
    }
    live = true;
    List<String> nodeVolumes = new ArrayList<>(volumes.owned());
    nodeVolumes.add(volumes.nodeGit());
    for (String node : nodeVolumes) {
      ContainersDriver.OpResult made = volumes.ensureNode(session.driver(), node, docker.deadline());
      if (!made.ok()) {
        LOG.warnf("system-runner could not create %s: %s", node, made.detail());
      }
    }
    convergeMirror();
    sendInventory(session, true);
    startTick();
    scheduleProbe(Duration.ZERO);
    prePull(session);
    nodeTunnelUpdate.start();
    udpConntrack.start();
    if (estateThisSession) {
      reconvergeSoon();
    }
  }

  /**
   * The build plane for the latest {@code Ack}: <b>always from the environment's plane</b> — its
   * registry mirrors, its slot total, its builder memory (qits-3957), then the node's image cache (qits-3005) while {@code
   * nodeMirror.images} is on and the mirror plane has read the build network's gateway. An {@code
   * Ack} that turns images off drops the cache at once, since the option is read from the {@code Ack}
   * itself; one that turns it on finds no gateway read yet, and the convergence it queues adds the
   * cache ({@link #recache}). A changed cache only moves the toml and the stamp, and the builder is
   * replaced under {@link BuildPlane#ensure}'s idle-only deferral (qits-2503), as any registry change
   * is.
   */
  private void replan() {
    synchronized (planLock) {
      SystemRunnerAck current = ack;
      buildPlane =
          basePlane
              .withRegistryMirrors(current.registryMirrors())
              .withSlots(planSlots)
              .withReleaseMemory(current.builderMemory())
              .withNodeCache(mirror.nodeCache(current.nodeMirrorOrOff()));
    }
  }

  /**
   * The current plane with the node cache the mirror plane names now, after each mirror
   * convergence. {@link BuildPlane#withNodeCache} replaces the cache rather than stacking one, and
   * answers the same plane when it did not change — so a look, which converges the mirror every
   * time, keeps the plane and its once-only deferral log ({@link BuildPlane#ensure}) instead of
   * minting a new one. Under the same lock as {@link #replan}, so an {@code Ack}'s fresh merge is
   * never overwritten by a stale plane.
   */
  private void recache() {
    synchronized (planLock) {
      buildPlane = buildPlane.withNodeCache(mirror.nodeCache(ack.nodeMirrorOrOff()));
    }
  }

  /**
   * The node mirror and the routing file brought to the latest {@code Ack}'s {@code nodeMirror}
   * (qits-3003), after any reset its {@code nodeMirrorResets} asks for (qits-3021), on {@link
   * #mirrorWork}: asked by every {@code Ack} and every look. Asks while one is queued join it;
   * nothing runs once the domain is closing or decommissioning.
   */
  private void convergeMirror() {
    if (!mirrorQueued.compareAndSet(false, true)) {
      return;
    }
    try {
      unlessClosing(mirrorWork)
          .execute(
              () -> {
                mirrorQueued.set(false);
                if (!decommissioning) {
                  mirror.converge(ack.nodeMirrorOrOff(), ack.nodeMirrorResets());
                  recache();
                  retireCiCaches();
                  // qits-4030: a release container that waited for the mirror's git is made now
                  if (mirror.gitWaits(ack.nodeMirror()).isEmpty() && launcher.mirrorWaited()) {
                    reconvergeSoon();
                  }
                }
              });
    } catch (RejectedExecutionException closed) {
      mirrorQueued.set(false);
    }
  }

  /**
   * The removed CI slot type's caches ({@link TargetVolumes#retiredCiCaches()}) removed from the
   * node after each mirror convergence, whatever the node mirror's options (qits-3463, qits-4010):
   * no lease mounts them any more, and a CI container an older runner left keeps its volume until
   * it goes, because docker refuses to remove a volume a container still uses — that one is tried
   * again at the next look. Never forced. Never throws.
   */
  private void retireCiCaches() {
    if (ciCachesGone) {
      return;
    }
    boolean allGone = true;
    for (String cache : volumes.retiredCiCaches()) {
      try {
        switch (TargetVolumes.removeUnused(docker, cache)) {
          case REMOVED ->
              LOG.infof(
                  "system-runner removed %s: the CI slot type is removed (qits-4010)", cache);
          case ABSENT -> {}
          case KEPT -> {
            allGone = false;
            LOG.debugf("system-runner keeps %s while a container still uses it", cache);
          }
        }
      } catch (RuntimeException e) {
        allGone = false;
        LOG.warnf("system-runner could not remove %s yet: %s", cache, e.getMessage());
      }
    }
    ciCachesGone = allGone;
  }

  /**
   * A pull under the current session's registry login, as a lease's image is pulled; refused while
   * there is no session, since there is no login to pull with then.
   */
  private Optional<String> registryPull(String image) {
    RunnerSession current = session;
    if (current == null) {
      return Optional.of("no session: the registry login comes with the Ack");
    }
    Optional<String> outcome = current.registry().pull(image);
    if (outcome.isEmpty()) {
      afterPull(image);
    }
    return outcome;
  }

  /**
   * The reserve a speculative pull leaves free (qits-4266), {@link Main}'s reading of {@code
   * QITS_SYSTEM_RUNNER_PULL_RESERVE} ({@link PullRoom#DEFAULT_RESERVE} when unset). A domain made
   * without it — a suite's — has the reserve off, so no test depends on its machine's free disk.
   */
  SystemRunnerDomain withPullReserve(PullRoom.Reserve reserve) {
    pullRoom = PullRoom.of(docker, stateDir, reserve);
    return this;
  }

  /**
   * How gently the host cleanup touches docker (qits-4367), {@link Main}'s reading of {@code
   * …_GC_BUSY_IMAGE_SIZE}, {@code …_GC_REMOVAL_PAUSE} and {@code …_DISK_USAGE_BACKOFF}. A domain
   * made without it has {@link HostCleanupSettings#DEFAULTS}.
   */
  SystemRunnerDomain withHostCleanup(HostCleanupSettings settings) {
    hostCleanup.settings(settings);
    dockerOps.diskUsageBackoff(settings.diskUsageBackoff());
    return this;
  }

  /** The suite's seam: what decides whether a speculative pull fits on the disk. */
  void pullRoom(PullRoom room) {
    pullRoom = room;
  }

  /**
   * A pull of {@code image} succeeded (qits-4266). On the platform host — {@code
   * estate.hostCleanup} {@code NODE} — the old platform images go now ({@link LeaseImagesPass}),
   * not at the next housekeeping six hours on: a slot image's new version is gigabytes, and the one
   * it superseded is removed once no container uses it. Coalesced, on its own thread; elsewhere
   * nothing changes.
   */
  void afterPull(String image) {
    if (closing || decommissioning || hostCleanupScope() != HostCleanup.Scope.NODE) {
      return;
    }
    if (!sweepQueued.compareAndSet(false, true)) {
      return;
    }
    try {
      unlessClosing(sweepWork)
          .execute(
              () -> {
                sweepQueued.set(false);
                try {
                  int removed = leaseImages.sweep(LOG);
                  if (removed > 0) {
                    LOG.infof(
                        "system-runner removed %d superseded platform image(s) after pulling %s",
                        removed, image);
                  }
                } catch (RuntimeException e) {
                  LOG.warnf(
                      "system-runner could not remove superseded images after pulling %s: %s",
                      image, e.getMessage());
                }
              });
    } catch (RejectedExecutionException stopping) {
      sweepQueued.set(false);
    }
  }

  /** The node mirror's plane (qits-3003). */
  NodeMirrorPlane nodeMirror() {
    return mirror;
  }

  /**
   * The suite's seam: the image the node mirror's helpers run, in place of the runner's own image,
   * which a suite off a container has none of (qits-4030). Set before the runner starts.
   */
  void mirrorHelperImage(Supplier<Optional<String>> image) {
    mirrorHelperImage = image;
  }

  /** The suite's seam: {@code hook} runs first in every {@link #onAck} (qits-2475). */
  void beforeAck(Runnable hook) {
    beforeAck = hook;
  }

  /** The suite's seam for the node's kvm device ({@link KvmProbe}). */
  void kvmProbe(KvmProbe probe) {
    kvmProbe = probe;
  }

  /**
   * The images the leases will need, pulled in the background: the spec image of every RUNNING
   * lease of the estate kept from the last connection, off the converge lock. The kept
   * estate's {@code warmImages} go to the warm pool after them, a warm pull that failed on an
   * earlier connection tried again. {@code kept} is always the previous connection's estate: since
   * qits-runner-javalib's Ack gate (qits-2513) this connection's own estate is delivered only after
   * {@link #onAck} returns, so it cannot have arrived yet. {@link ImagePulls#retryWarm} stays per
   * connection regardless, as a defence against a toolkit that delivered out of order.
   */
  private void prePull(RunnerSession session) {
    try {
      Estate kept = estate;
      if (kept != null) {
        for (LeaseEntry entry : kept.leases()) {
          if (entry.desired() == DesiredState.RUNNING && entry.spec() != null) {
            launcher.prefetch(entry.spec().image(), session, pullRoom::admits);
          }
        }
        pulls.retryWarm();
        warm(kept, session);
      }
    } catch (RuntimeException e) {
      LOG.warnf("system-runner could not start its pre-pulls: %s", e.getMessage());
    }
  }

  /**
   * The host did not adopt these carried leases, so the ledger let their slots go — but a lease
   * container that still runs still holds one. Whether it is still this target's is the next
   * {@code estate}'s to say.
   */
  @Override
  public void onDropped(List<String> workIds, RunnerSession session) {
    holdRunning(session, Set.copyOf(workIds));
  }

  @Override
  public void onSessionLost() {
    live = false;
    estateThisSession = false;
  }

  @Override
  public void onMessage(SystemRunnerMessage message, RunnerSession session) {
    this.session = session;
    switch (message) {
      case Estate e -> onEstate(e, session);
      case ProbeLogin _ -> scheduleProbe(Duration.ZERO);
      case HealthCheck check -> onHealthCheck(check, session);
      case SignIn signIn -> onSignIn(signIn, session);
      case SignInCode code -> signIns.code(code);
      case SignInCancel cancel -> signIns.cancel(cancel);
      case Docker request -> onDocker(request, session);
      case Exec request -> onExec(request, session);
      default ->
          // inventory, loginState, healthChecked, signInProgress and docker-result are runner →
          // server; a host
          // echoing one is not a conversation this has.
          LOG.debugf("system-runner ignored a %s from its host", message.getClass().getSimpleName());
    }
  }

  @Override
  public boolean quiescent() {
    return inFlight.get() == 0;
  }

  /**
   * Stop every lease container, so nothing of this target runs on past its deletion; the toolkit's
   * decommission helper then removes every container and volume labelled {@code
   * qits.system.runner=<id>} — the leases', their work volumes, the credential volume and the
   * caches — the state volume and the runner's own container. An external node volume and an
   * adopted legacy volume carry neither the label nor the runner's name prefix, so the helper can
   * never reach them — they stay. Last, the node's tunnel goes ({@link NodeTunnelUpdate#leave}).
   */
  @Override
  public void onDecommission(RunnerSession session) {
    try {
      stopOwnWork(session);
    } finally {
      nodeTunnelUpdate.leave();
    }
  }

  private void stopOwnWork(RunnerSession session) {
    decommissioning = true;
    live = false;
    signIns.stopAll("the target is being decommissioned");
    timer.shutdownNow();
    pullWork.shutdownNow();
    warmWork.shutdownNow();
    reconvergeWork.shutdownNow();
    sweepWork.shutdownNow();
    dockerWork.shutdownNow();
    mirrorWork.shutdownNow();
    List<LeaseContainers.Seen> seen;
    try {
      seen = containers.list();
    } catch (RuntimeException e) {
      LOG.warnf("system-runner could not list its leases to stop them: %s", e.getMessage());
      return;
    }
    for (LeaseContainers.Seen s : seen) {
      if (!s.running()) {
        continue;
      }
      ContainersDriver.OpResult stopped = session.driver().stop(s.id(), docker.deadline());
      if (!stopped.ok()) {
        LOG.warnf("system-runner could not stop lease %s: %s", s.leaseId(), stopped.detail());
      }
    }
  }

  /**
   * The build plane's builder, network and state volume, in that order — named, because none of
   * them carries the owner label the helper removes by — then the first-run keys' container, the
   * claude credential's ({@link ClaudeHandOver}) and each harness's sign-in container, which carry
   * none either, then the node mirror and its routing file's writer (qits-3003), then the lease
   * network (qits-2269), after every container named here, and last the mirror's state volume and
   * the git routing volume.
   */
  @Override
  public List<TeardownItem> teardown() {
    List<TeardownItem> items = new ArrayList<>(basePlane.names().teardown());
    items.add(new TeardownItem(TeardownItem.Type.CONTAINER, names.firstRun()));
    items.add(new TeardownItem(TeardownItem.Type.CONTAINER, names.claudeCredential()));
    for (String harness : SignIns.HARNESSES) {
      items.add(new TeardownItem(TeardownItem.Type.CONTAINER, names.signIn(harness)));
    }
    items.addAll(mirror.teardownContainers());
    items.add(leaseNetwork.teardown());
    items.addAll(mirror.teardownVolumes());
    return List.copyOf(items);
  }

  /** The network WORKSPACE and DESK leases run on. */
  LeaseNetwork leaseNetwork() {
    return leaseNetwork;
  }

  /** The build plane now: the environment's settings with the latest {@code Ack}'s mirrors. */
  BuildPlane buildPlane() {
    return buildPlane;
  }

  /** The old lease images, then the host cleanup's scheduled subset, after the toolkit's passes. */
  @Override
  public List<HousekeepingPass> housekeeping() {
    return List.of(leaseImages, new HostCleanupPass(hostCleanup));
  }

  /**
   * The target's host-cleanup scope (qits-4261): the latest estate's {@code hostCleanup}; {@code
   * OWN} before one has arrived, and for a value this version does not know.
   */
  HostCleanup.Scope hostCleanupScope() {
    Estate e = estate;
    return HostCleanup.Scope.of(e == null ? null : e.hostCleanup());
  }

  /**
   * Whether an image build lease runs on this node now, for {@code GC_IMAGES}' {@code BUSY}
   * (qits-4367): an {@code IMAGE_BUILD} entry of the latest estate the server wants running that
   * the last inventory did not report done — exited, failed or ended. Image builds are the leases
   * that run on the build plane ({@link BuildPlane}), whose buildkitd writes to the node's docker
   * disk. Read in process from what the runner already holds, so it asks docker nothing; a lease
   * not yet in an inventory counts as running, so a build that just started holds removals back.
   */
  boolean imageBuildRunning() {
    return imageBuildRunning(estate, lastInventory);
  }

  /** {@link #imageBuildRunning()} on this estate and the last inventory sent, either null. */
  static boolean imageBuildRunning(Estate e, Inventory seen) {
    if (e == null) {
      return false;
    }
    Map<String, LeaseState> states = new HashMap<>();
    if (seen != null) {
      for (LeaseReport report : seen.leases()) {
        states.put(report.leaseId(), report.state());
      }
    }
    for (LeaseEntry entry : e.leases()) {
      if (entry.slotType() != SlotType.IMAGE_BUILD || entry.desired() != DesiredState.RUNNING) {
        continue;
      }
      LeaseState state = states.get(entry.leaseId());
      if (state == null || state == LeaseState.STARTING || state == LeaseState.RUNNING) {
        return true;
      }
    }
    return false;
  }

  /**
   * The runner's own builder's name while it runs, for the build-cache prune (qits-4261): a
   * listing of running containers by the builder's stamp label, the name accepted only when it is
   * exactly the one the plane derives — so a target with no builder is never exec'd into, and no
   * argv names the builder unless it is there. Empty when docker could not say.
   */
  Optional<String> runningBuilder() {
    BuildPlane plane = buildPlane;
    if (plane == null) {
      return Optional.empty();
    }
    RunnerDocker.Result listed =
        docker.run(
            DockerArgv.ps(
                docker.binary(),
                false,
                List.of(SwarmArgv.labelFilter(plane.stampLabel())),
                "{{.Names}}"));
    if (!listed.ok()) {
      return Optional.empty();
    }
    String builder = plane.names().builder();
    return listed.stdout().lines().map(String::strip).anyMatch(builder::equals)
        ? Optional.of(builder)
        : Optional.empty();
  }

  /**
   * What the host image cleanup keeps {@code PROTECTED}: what {@link LeaseImagesPass} keeps — the
   * current images, the mirror's and the runner's own — and the builder's image.
   */
  Set<String> protectedImages() {
    Set<String> images = new LinkedHashSet<>(imageScope().keep());
    selfImage.get().ifPresent(images::add);
    BuildPlane plane = buildPlane;
    if (plane != null && plane.image() != null) {
      images.add(plane.image());
    }
    return images;
  }

  /**
   * What {@link LeaseImagesPass} looks at (qits-3545): the current images, every slot type's image
   * prefix from the latest {@code Ack} — the types this node runs no lease of included — and the
   * node mirror's and the runner's own images. Nothing until an estate has been taken (qits-2513).
   */
  LeaseImagesPass.Scope imageScope() {
    Set<String> current = currentImages();
    if (current.isEmpty()) {
      return LeaseImagesPass.Scope.NONE;
    }
    SystemRunnerAck a = ack;
    List<String> prefixes = new ArrayList<>();
    for (SlotType type : SlotType.values()) {
      prefixes.add(a.slotImages().of(type));
    }
    List<String> platform = new ArrayList<>();
    platform.add(a.nodeMirrorOrOff().image());
    selfImage.get().ifPresent(platform::add);
    return LeaseImagesPass.Scope.of(current, prefixes, platform);
  }

  /** When the running pull of {@code image} started; empty once it settled, its outcome kept. */
  Optional<Instant> pullingSince(String image) {
    return pulls.pullingSince(image);
  }

  /**
   * The images in use now: every spec image of the latest {@code estate}, its warm images, and the
   * probe image — but nothing at all until an {@code estate} has been taken. Before the first
   * estate, the probe image alone is not a safe answer: a housekeeping pass run between the {@code
   * Ack} and the first estate would then remove tags of the probe's own repository (the workspace
   * image) that the coming estate is about to keep warm or run (qits-2513).
   */
  Set<String> currentImages() {
    Estate e = estate;
    if (e == null) {
      return Set.of();
    }
    Set<String> images = new LinkedHashSet<>();
    for (LeaseEntry entry : e.leases()) {
      if (entry.spec() != null) {
        images.add(entry.spec().image());
      }
    }
    images.addAll(warmImages(e));
    String probe = ack.probeImage();
    if (probe != null && !probe.isBlank()) {
      images.add(probe);
    }
    return images;
  }

  /**
   * Stop every thread this domain started and wait for them, so a suite deletes the fake docker's
   * directory only once nothing of this domain still runs docker there (qits-1868). The look keeps
   * ticking after the runtime's run returned — nothing ends the session on a plain stop — so the
   * domain is told it is closing first, and none of its pools starts another docker call; the
   * sign-ins are cancelled, their processes killed and their containers removed on their own
   * threads.
   * Nothing is interrupted at first, for qits-860's reason: an interrupted docker call returns at
   * once while the docker process it forked runs on, unwatched, and the next call on that thread is
   * forked before its interrupt kills it. So the work in flight is let finish, up to one docker
   * deadline — no single docker call runs longer — and only a thread still busy past that is
   * interrupted, as the last resort it is. For a suite's teardown; the process ending does the same.
   */
  void close() {
    closing = true;
    synchronized (nodeRecordsLock) {
      if (containerEvents != null) {
        containerEvents.close();
      }
      if (kernelLog != null) {
        kernelLog.close();
      }
    }
    nodeTunnelUpdate.close();
    udpConntrack.close();
    execs.close();
    slowCalls.close();
    signIns.stopAll("the runner stops");
    synchronized (timer) {
      if (tick != null) {
        tick.cancel(false);
      }
      if (usageTick != null) {
        usageTick.cancel(false);
      }
      if (nextProbe != null) {
        nextProbe.cancel(false);
      }
    }
    List<ExecutorService> pools =
        List.of(
            timer,
            pullWork,
            warmWork,
            reconvergeWork,
            sweepWork,
            dockerWork,
            signInWork,
            shrinkWork,
            mirrorWork);
    pools.forEach(ExecutorService::shutdown);
    long deadline = System.nanoTime() + docker.deadline().toNanos();
    try {
      if (terminated(pools, deadline)) {
        healthChecks.close();
        return;
      }
      LOG.warnf(
          "system-runner's work was still running %ds after it stopped; interrupting it",
          docker.deadline().toSeconds());
      pools.forEach(ExecutorService::shutdownNow);
      if (!terminated(
          pools, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(INTERRUPTED_THREADS_MILLIS))) {
        LOG.warnf("system-runner closes with work still running");
      }
    } catch (InterruptedException e) {
      pools.forEach(ExecutorService::shutdownNow);
      Thread.currentThread().interrupt();
    }
    healthChecks.close();
  }

  /** Every pool terminated by {@code deadline}, a {@link System#nanoTime} instant. */
  private static boolean terminated(List<ExecutorService> pools, long deadline)
      throws InterruptedException {
    for (ExecutorService pool : pools) {
      if (!pool.awaitTermination(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)) {
        return false;
      }
    }
    return true;
  }

  // --- the frames ---------------------------------------------------------------------------------

  /**
   * The server's whole list. An {@code inventory} first, saying which leases are now STARTING; then
   * lease containers it does not list go — stopped, then removed — every listed lease is converged,
   * the purges are made, and the {@code inventory} says what is left.
   */
  private void onEstate(Estate e, RunnerSession session) {
    synchronized (estateOrder) {
      // qits-3678: an older frame whose thread came after a newer one's must not become the
      // latest, or convergeEstate skips the newer one as overtaken and converges this one.
      Estate last = newest;
      if (last != null && e != last) {
        LOG.debugf("system-runner skipped an estate: a newer one had arrived before its turn");
        return;
      }
      estate = e;
    }
    if (decommissioning) {
      return;
    }
    // A failed pull already reported is tried again from the server's first estate after its pause
    // (30 s, doubling to 5 min, qits-3604), never from a re-convergence of the runner's own: that
    // would pull in a loop. Estates come every minute and at every lease change, so without the
    // pause an outage re-downloaded the image from byte 0 every few seconds.
    pulls.retryReported();
    convergeEstate(e, session, false);
    warm(e, session);
  }

  /**
   * The estate's {@code warmImages} not on the node, pulled in the background after the convergence
   * — so a lease's own pull is queued first — and never waited on (qits-1692). A failed one is
   * logged and tried again from the first estate after its pause that names it.
   */
  private void warm(Estate e, RunnerSession session) {
    if (decommissioning) {
      return;
    }
    for (String image : warmImages(e)) {
      try {
        launcher.warm(image, session, pullRoom::admits);
      } catch (RuntimeException ex) {
        LOG.warnf("system-runner could not warm %s: %s", image, ex.getMessage());
      }
    }
  }

  /** An estate's warm images, blanks dropped: a reference that names nothing is never pulled. */
  private static Set<String> warmImages(Estate e) {
    Set<String> images = new LinkedHashSet<>();
    for (String image : e.warmImages()) {
      if (image != null && !image.isBlank()) {
        images.add(image.strip());
      }
    }
    return images;
  }

  /**
   * A pull settled, or an {@code Ack} came after this connection's estate (qits-2475): converge the
   * latest {@code estate} again, on the re-convergence thread, so the lease whose image arrived, or
   * whose slot image the {@code Ack} pinned, is created. Coalesced: one queued at a time.
   */
  private void reconvergeSoon() {
    if (!reconvergeQueued.compareAndSet(false, true)) {
      return;
    }
    try {
      reconvergeWork.execute(
          () -> {
            reconvergeQueued.set(false);
            RunnerSession s = session;
            if (s != null && !closing) {
              convergeEstate(null, s, true);
            }
          });
    } catch (RejectedExecutionException stopping) {
      reconvergeQueued.set(false);
    }
  }

  /**
   * One convergence of an estate under {@link #converging}: {@code given}, or — for a re-convergence —
   * the latest one, and then only while this connection has had one (nothing is removed before an
   * {@code estate} arrived on the current connection).
   *
   * <p>A {@code given} estate that is no longer the latest when its turn comes is skipped (qits-3601):
   * each estate is the server's whole list, so the latest one, converged after it, does all it would.
   * Each frame waits on its own thread, and on a slow docker every estate converged in turn made a
   * queue that grew: a request's work volume was made minutes after its estate named it, and its
   * preparer commands were refused all that time.
   */
  private void convergeEstate(Estate given, RunnerSession session, boolean again) {
    if (decommissioning || closing) {
      return;
    }
    boolean converged = false;
    boolean shrinksWaited = false;
    inFlight.incrementAndGet();
    converging.lock();
    try {
      Estate e = given != null ? given : estate;
      if (e == null || decommissioning || closing || (again && (!live || !estateThisSession))) {
        return;
      }
      if (given != null && given != estate) {
        LOG.debugf("system-runner skipped an estate: a newer one came while it waited");
        return;
      }
      Set<String> listed = new LinkedHashSet<>();
      e.leases().forEach(entry -> listed.add(entry.leaseId()));
      estateThisSession = true;
      LOG.infof(
          "system-runner's estate%s: %d lease(s), %d purge(s)",
          again ? " again, after a pull or the Ack" : "", listed.size(), e.purges().size());
      failures.keySet().retainAll(listed);
      pullingDetails.keySet().retainAll(listed);
      imageDigests.keySet().retainAll(listed);
      sendInventory(session, false);
      // qits-3601: request volumes are bound into the release work volume while a preparer runs,
      // and a command's secrets are kept only while its lease runs
      Set<String> running = new LinkedHashSet<>();
      boolean preparer = false;
      for (LeaseEntry entry : e.leases()) {
        if (entry.desired() == DesiredState.RUNNING) {
          running.add(entry.leaseId());
          preparer |= entry.slotType() == SlotType.RELEASE && entry.preparer();
        }
      }
      releaseWork.active(preparer);
      execs.retain(running);
      launcher.retainAppliedMemory(running);
      shrinksWaited = !launcher.heldShrinks().isEmpty();
      removeOutside(listed, session);
      holdWorkVolumes(e, session);
      for (LeaseEntry entry : e.leases()) {
        if (closing) {
          return;
        }
        converge(entry, session);
      }
      if (closing) {
        return;
      }
      purge(e, session);
      converged = true;
    } finally {
      converging.unlock();
      inFlight.decrementAndGet();
    }
    if (shrinksWaited) {
      retryShrinksSoon();
    }
    retryShrinksQuickly();
    if (converged && !closing) {
      look(session, true);
    }
  }

  /**
   * One entry converged, under {@link #converging}: its failure or the pull it waits on kept for the
   * inventory, and the slot held exactly while the lease runs.
   */
  private void converge(LeaseEntry entry, RunnerSession session) {
    String leaseId = entry.leaseId();
    LeaseLauncher.Outcome outcome = launcher.converge(entry, session, ack.slotImages());
    if (outcome.failed()) {
      failures.put(leaseId, outcome.detail());
    } else {
      failures.remove(leaseId);
    }
    if (outcome.state() == LeaseState.STARTING && outcome.detail() != null) {
      // said for a container that is made and not started too: qits-system fails a lease it granted
      // 10 minutes ago and quarantines the node when a report gives no reason for the wait
      pullingDetails.put(leaseId, outcome.detail());
    } else {
      pullingDetails.remove(leaseId);
    }
    boolean held = session.held().contains(leaseId);
    if (outcome.running() && !held) {
      session.taken(leaseId);
    } else if (!outcome.running() && !outcome.silent() && held) { // else look() decides
      session.released(leaseId);
    }
  }

  /**
   * Whether the latest estate holds {@code workKey}'s volume on this target, bound into the release
   * work volume, and purges none of it, and its directory is made (qits-3601): a preparer command
   * works only in such a request's directory. The estate is stored before its convergence makes the
   * directory, so a command that came between them found none.
   */
  boolean holdsReleaseWork(String workKey) {
    Estate e = estate;
    if (e == null
        || !releaseWork.active()
        || !e.workVolumes().contains(workKey)
        || !releaseWork.made(workKey)) {
      return false;
    }
    try {
      return !e.purges().contains(volumes.work(workKey));
    } catch (IllegalArgumentException unnameable) {
      return false;
    }
  }

  /**
   * The estate's {@code workVolumes} (qits-3371, qits-3372): each work volume the target holds that
   * is not on the node is made, labelled as a lease's work volume is, before any lease is converged
   * — so a release request's volume exists before its first step. One the same estate purges is
   * never made. A work key that cannot be part of a name is skipped with one WARN per key. Nothing
   * is removed here: a volume goes only on a purge.
   */
  private void holdWorkVolumes(Estate e, RunnerSession session) {
    if (e.workVolumes().isEmpty()) {
      return;
    }
    Set<String> here;
    try {
      here = new LinkedHashSet<>(session.own().volumes());
    } catch (RuntimeException listingFailed) {
      LOG.warnf(
          "system-runner could not list its volumes to hold the estate's work volumes: %s",
          listingFailed.getMessage());
      return;
    }
    Set<String> purged = new LinkedHashSet<>(e.purges());
    for (String key : new LinkedHashSet<>(e.workVolumes())) {
      String volume;
      try {
        volume = volumes.work(key);
      } catch (IllegalArgumentException unnameable) {
        if (unnameableWorkKeys.add(key)) {
          LOG.warnf("system-runner holds no work volume for %s: %s", key, unnameable.getMessage());
        }
        continue;
      }
      if (purged.contains(volume)) {
        continue;
      }
      if (key.startsWith(SystemRunnerProtocol.RELEASE_WORK_KEY_PREFIX) && releaseWork.bindsHeld()) {
        // qits-3601: bound into the release work volume, where the preparer reaches it. One that is
        // there already is still asked once, after a restart too, so its directory counts as made.
        // qits-3956, qits-4724: also while the preparer is replaced, and before the first one comes.
        releaseWork
            .ensure(session.driver(), key, docker.deadline())
            .ifPresent(
                why -> LOG.warnf("system-runner could not make the work volume %s: %s", volume, why));
        continue;
      }
      if (here.contains(volume)) {
        continue;
      }
      if (key.startsWith(SystemRunnerProtocol.RELEASE_WORK_KEY_PREFIX)
          && releaseWork.unsure().isPresent()) {
        LOG.warnf(
            "system-runner makes the work volume %s later: %s", volume, releaseWork.unsure().get());
        continue;
      }
      ContainersDriver.OpResult made =
          volumes.ensureWork(session.driver(), key, docker.deadline());
      if (made.ok()) {
        LOG.infof("system-runner made the work volume %s", volume);
      } else {
        LOG.warnf("system-runner could not make the work volume %s: %s", volume, made.detail());
      }
    }
  }

  /**
   * The estate's purges: each a work volume of this runner or a retired runner's ({@link
   * LegacyAdoption#purgeable}) — anything else is refused and logged — and never one a RUNNING
   * lease of this estate mounts. Already gone counts as gone; docker's own refusal to remove a
   * volume a container still mounts is the last belt.
   */
  private void purge(Estate e, RunnerSession session) {
    if (e.purges().isEmpty()) {
      return;
    }
    Set<String> mounted = new LinkedHashSet<>();
    for (LeaseEntry entry : e.leases()) {
      if (entry.desired() == DesiredState.RUNNING) {
        try {
          String work = launcher.workVolumeOf(entry);
          if (work != null) {
            mounted.add(work);
          }
        } catch (IllegalArgumentException unnameable) {
          // a lease whose work key names nothing mounts nothing
        }
      }
    }
    for (String volume : e.purges()) {
      if (!volumes.isWork(volume) && !LegacyAdoption.purgeable(volume)) {
        LOG.warnf("system-runner refused to purge %s: not a work volume it may remove", volume);
        continue;
      }
      if (mounted.contains(volume)) {
        LOG.warnf("system-runner kept %s: a running lease of the estate mounts it", volume);
        continue;
      }
      ContainersDriver.OpResult gone = session.driver().removeVolume(volume, docker.deadline());
      if (gone.ok()) {
        LOG.infof("system-runner purged %s", volume);
      } else if (!TargetVolumes.absent(gone.detail())) {
        LOG.warnf("system-runner could not purge %s: %s", volume, gone.detail());
        continue;
      }
      // qits-3601: a bound request volume's data is its directory in the release work volume;
      // qits-3510: its bound git volume goes first, when it has one
      names
          .workKeyOf(volume)
          .filter(key -> key.startsWith(SystemRunnerProtocol.RELEASE_WORK_KEY_PREFIX))
          .ifPresent(key -> releaseWork.remove(session.driver(), key, docker.deadline()));
    }
  }

  /**
   * The containers of leases not in {@code listed} removed: a running one is stopped first, so that
   * the removal does not SIGKILL it. One docker does not answer for waits for the next estate, as
   * does everything when docker did not answer the listing. Then {@link #removeStrays}.
   */
  private void removeOutside(Set<String> listed, RunnerSession session) {
    try {
      Map<String, List<LeaseContainers.Seen>> unlisted = new LinkedHashMap<>();
      for (LeaseContainers.Seen s : containers.list()) {
        if (!listed.contains(s.leaseId())) {
          unlisted.computeIfAbsent(s.leaseId(), ignored -> new ArrayList<>()).add(s);
        }
      }
      for (Map.Entry<String, List<LeaseContainers.Seen>> lease : unlisted.entrySet()) {
        if (!lease.getValue().stream().allMatch(LeaseContainers.Seen::answered)) {
          continue;
        }
        for (LeaseContainers.Seen s : lease.getValue()) {
          if (!s.running()) {
            continue;
          }
          ContainersDriver.OpResult stopped = session.driver().stop(s.id(), docker.deadline());
          if (!stopped.ok() && !TargetVolumes.absent(stopped.detail())) {
            LOG.warnf("system-runner could not stop lease %s: %s", s.leaseId(), stopped.detail());
          }
        }
        for (String id : containers.of(lease.getKey())) {
          remove(id, "of lease " + lease.getKey() + ", which the estate does not list", session);
        }
      }
      removeStrays(session);
    } catch (RuntimeException e) {
      LOG.warnf("system-runner removes no other leftover this time: %s", e.getMessage());
    }
  }

  /**
   * This runner's containers that belong to no lease, removed once they were there for {@link
   * #strayAfter}: what a helper that did not answer left. A helper at work, which another thread
   * may run at any time, is younger (qits-4383).
   */
  private void removeStrays(RunnerSession session) {
    Set<String> now = containers.outsideLeases();
    strays.keySet().retainAll(now);
    for (String id : now) {
      Instant since = strays.computeIfAbsent(id, ignored -> clock.instant());
      if (since.plus(strayAfter()).isBefore(clock.instant())) {
        remove(id, "which belongs to no lease", session);
      }
    }
  }

  /** {@link #STRAY_AFTER}, and always well past the deadline a helper runs under. */
  private Duration strayAfter() {
    Duration helpers = docker.deadline().multipliedBy(2);
    return STRAY_AFTER.compareTo(helpers) < 0 ? helpers : STRAY_AFTER;
  }

  /** One container removed, its last output logged first: the removal destroys the only copy. */
  private void remove(String id, String what, RunnerSession session) {
    String last = session.driver().logsTail(id, 200, docker.deadline(), 16_384).text().strip();
    RunnerDocker.Result gone = docker.run(DockerArgv.rm(docker.binary(), List.of(id)));
    if (gone.ok()) {
      LOG.infof(
          "system-runner removed container %s, %s%s",
          id, what, last.isEmpty() ? "" : "; its last output was:\n" + last);
    } else if (!TargetVolumes.absent(gone.detail())) {
      LOG.warnf("system-runner could not remove container %s, %s: %s", id, what, gone.detail());
    }
  }

  /**
   * Every registered check, each under its own deadline, answered as one {@code healthChecked}
   * echoing the request id: ok only when every check is.
   */
  private void onHealthCheck(HealthCheck check, RunnerSession session) {
    if (decommissioning) {
      return;
    }
    HealthContext ctx =
        HealthContext.of(session, docker, () -> new SessionFacts(live, connectedSince, ackSlots));
    session.send(HealthChecked.of(HealthChecks.answer(check.requestId(), healthChecks.run(ctx))));
  }

  /**
   * A {@code signIn}, against the probe image and the session's driver and pull; refused while the
   * target is being decommissioned. Everything slow runs on the sign-ins' own threads.
   */
  private void onSignIn(SignIn signIn, RunnerSession session) {
    if (decommissioning) {
      sendSignIn(
          new SignInProgress(
              signIn.signInId(),
              signIn.harness(),
              SignInState.FAILED,
              null,
              null,
              "the target is being decommissioned"));
      return;
    }
    signIns.start(signIn, ack.probeImage(), session.driver(), session.registry()::pull);
  }

  /** A sign-in's progress, to the current session; dropped while there is none. */
  private void sendSignIn(SignInProgress progress) {
    RunnerSession s = session;
    if (s == null) {
      return;
    }
    try {
      s.send(progress);
    } catch (RuntimeException e) {
      LOG.debugf("system-runner could not send sign-in progress: %s", e.getMessage());
    }
  }

  /**
   * A {@code docker} request, run on the docker frames' own threads ({@link DockerOperations}) and
   * answered with exactly one {@code docker-result} on the session it came on: refused while the
   * target is being decommissioned, failed when the runner is stopping.
   */
  private void onDocker(Docker request, RunnerSession session) {
    if (decommissioning) {
      sendDocker(
          session,
          DockerResult.of(
              request.requestId(), DockerStatus.REFUSED, "the target is being decommissioned"));
      return;
    }
    try {
      dockerWork.execute(
          () ->
              sendDocker(
                  session,
                  closing
                      ? DockerResult.of(
                          request.requestId(), DockerStatus.FAILED, "the runner is stopping")
                      : dockerOps.answer(request)));
    } catch (RejectedExecutionException stopping) {
      sendDocker(
          session,
          DockerResult.of(request.requestId(), DockerStatus.FAILED, "the runner is stopping"));
    }
  }

  /**
   * An {@code exec} request (qits-3601), run on the docker frames' threads ({@link LeaseExecs}) and
   * answered with exactly one {@code exec-result} on the session it came on, as {@link #onDocker}.
   */
  private void onExec(Exec request, RunnerSession session) {
    if (decommissioning) {
      sendExec(
          session,
          ExecResult.of(
              request.requestId(), DockerStatus.REFUSED, "the target is being decommissioned"));
      return;
    }
    try {
      dockerWork.execute(
          () -> {
            sendExec(
                session,
                closing
                    ? ExecResult.of(
                        request.requestId(), DockerStatus.FAILED, "the runner is stopping")
                    : execs.answer(request));
            if (request.op() == ExecOp.CANCEL && !closing) {
              retryShrinksSoon();
            }
          });
    } catch (RejectedExecutionException stopping) {
      sendExec(
          session,
          ExecResult.of(request.requestId(), DockerStatus.FAILED, "the runner is stopping"));
    }
  }

  /** An {@code exec-result}; dropped when the socket it answers went away. */
  private static void sendExec(RunnerSession session, ExecResult result) {
    try {
      session.send(result);
    } catch (RuntimeException e) {
      LOG.debugf("system-runner could not send an exec result: %s", e.getMessage());
    }
  }

  /**
   * An unsolicited {@code exec-exited} push when a started command finishes; dropped if offline. A
   * memory shrink that waited for the command is tried again, and a preparer that is to be replaced
   * once nothing runs in it (qits-4734).
   */
  private void sendExecExited(String leaseId, ExecReport report) {
    RunnerSession current = session;
    if (current == null || !live || closing) {
      return;
    }
    try {
      current.send(new ExecExited(leaseId, report));
    } catch (RuntimeException e) {
      LOG.debugf("system-runner could not push exec-exited: %s", e.getMessage());
    }
    retryShrinksSoon();
    if (launcher.kept(leaseId)) {
      reconvergeSoon();
    }
  }

  /** The latest estate's entry for {@code leaseId}, if it has one. */
  private Optional<LeaseEntry> entryOf(String leaseId) {
    Estate e = estate;
    if (e == null) {
      return Optional.empty();
    }
    return e.leases().stream().filter(entry -> entry.leaseId().equals(leaseId)).findFirst();
  }

  /** The release work, for a suite. */
  ReleaseWork releaseWork() {
    return releaseWork;
  }

  /** The commands in leases, for a suite. */
  LeaseExecs execs() {
    return execs;
  }

  /** A {@code docker-result}; dropped when the socket it answers went away. */
  private static void sendDocker(RunnerSession session, DockerResult result) {
    try {
      session.send(result);
    } catch (RuntimeException e) {
      LOG.debugf("system-runner could not send a docker result: %s", e.getMessage());
    }
  }

  /** The sign-ins, for a suite. */
  SignIns signIns() {
    return signIns;
  }

  /** The probe {@code after} from now, off the frame's thread: a pull can take minutes. */
  private void scheduleProbe(Duration after) {
    synchronized (timer) {
      if (nextProbe != null) {
        nextProbe.cancel(false);
      }
      if (timer.isShutdown()) {
        return;
      }
      nextProbe = timer.schedule(this::probeLogin, after.toMillis(), TimeUnit.MILLISECONDS);
    }
  }

  /**
   * Probe now, send {@code loginState}, and schedule the next: in {@link Timing#loginAbsentEvery}
   * while either login is not PRESENT, else in {@link Timing#loginPresentEvery}.
   */
  private void probeLogin() {
    RunnerSession s = session;
    if (s == null || !live || decommissioning || closing) {
      return;
    }
    LoginState state = loginProbe.probe(s.driver(), ack.probeImage(), s.registry()::pull);
    lastLogin = state;
    try {
      s.send(state);
    } catch (RuntimeException e) {
      LOG.debugf("system-runner could not send its loginState: %s", e.getMessage());
    }
    boolean bothPresent =
        state.claude() == LoginPresence.PRESENT && state.kimi() == LoginPresence.PRESENT;
    scheduleProbe(bothPresent ? timing.loginPresentEvery() : timing.loginAbsentEvery());
  }

  /**
   * The runner's own bearer, for qits-egress's credential doors: the session's, never logged or
   * kept.
   */
  private String bearer() {
    RunnerSession s = session;
    if (s == null) {
      throw new IllegalStateException("no session, so no bearer");
    }
    try {
      return s.bearer().get().toCompletableFuture().get(1, TimeUnit.MINUTES);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted while minting the bearer");
    } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
      throw new IllegalStateException("no bearer (" + e.getMessage() + ")");
    }
  }

  /** The last login probe's answer, or null before one. */
  LoginState lastLogin() {
    return lastLogin;
  }

  /** The registry the health check runs; a suite adds a check of its own through it. */
  HealthChecks healthChecks() {
    return healthChecks;
  }

  // --- the node, as docker reports it -------------------------------------------------------------

  /**
   * Report every running lease container as held — of {@code only}, when given. A listing that
   * failed reports nothing.
   */
  private void holdRunning(RunnerSession session, Set<String> only) {
    List<LeaseContainers.Seen> seen;
    try {
      seen = containers.list();
    } catch (RuntimeException e) {
      LOG.warnf("system-runner could not list its leases: %s", e.getMessage());
      return;
    }
    List<String> held = session.held();
    for (LeaseContainers.Seen s : seen) {
      String leaseId = s.leaseId();
      if (s.running() && !held.contains(leaseId) && (only == null || only.contains(leaseId))) {
        session.taken(leaseId);
      }
    }
  }

  private void startTick() {
    synchronized (timer) {
      if (tick != null || timer.isShutdown()) {
        return;
      }
      long every = timing.lookEvery().toMillis();
      tick = timer.scheduleWithFixedDelay(this::tickOnce, every, every, TimeUnit.MILLISECONDS);
      long usage = timing.usageEvery() == null ? 0 : timing.usageEvery().toMillis();
      if (usage > 0) {
        usageTick =
            timer.scheduleWithFixedDelay(this::sendUsage, 0, usage, TimeUnit.MILLISECONDS);
      }
    }
  }

  /**
   * The node's live use (qits-3963), on its own clock and never under the converge lock: a reading
   * of files, never a docker call, so it is sent while a convergence runs too. Nothing while the
   * session is not live; a send that fails is dropped, the next sample follows.
   */
  private void sendUsage() {
    RunnerSession s = session;
    if (s == null || !live || decommissioning || closing) {
      return;
    }
    try {
      s.send(hostUsage.sample());
    } catch (RuntimeException e) {
      LOG.debugf("system-runner could not send its usage: %s", e.getMessage());
    }
  }

  /**
   * The periodic look; skipped while a convergence holds the node, which reports for itself. The
   * node's resolver choice is asked first, outside the converge lock — at most once a minute, the
   * rest of the time {@link NodeResolvers} answers from its cache — so a probe that waits never
   * holds a convergence up.
   */
  private void tickOnce() {
    RunnerSession s = session;
    if (s == null || !live || decommissioning || closing) {
      return;
    }
    nodeResolvers.choice();
    convergeMirror();
    retryShrinksSoon();
    if (!converging.tryLock()) {
      return;
    }
    try {
      look(s, false);
    } catch (RuntimeException e) {
      LOG.debugf("system-runner's look failed: %s", e.getMessage());
    } finally {
      converging.unlock();
    }
  }

  /**
   * Every smaller memory limit that waited (qits-4348) tried again on {@link #shrinkWork}: at every
   * look, after an estate, and after a cancel or a command's end, which is what it often waited for.
   */
  private void retryShrinksSoon() {
    if (launcher.heldShrinks().isEmpty() || !shrinksQueued.compareAndSet(false, true)) {
      return;
    }
    try {
      shrinkWork.execute(
          () -> {
            shrinksQueued.set(false);
            retryShrinks(launcher.heldShrinks());
          });
    } catch (RejectedExecutionException stopping) {
      LOG.debugf("system-runner stops: no shrink is tried again");
    }
  }

  /**
   * A shrink that was just held is tried again within seconds, a few times: a short reason must not
   * keep the larger limit for the whole of the next command (qits-4348).
   */
  private void retryShrinksQuickly() {
    if (launcher.quickShrinks().isEmpty() || !quickQueued.compareAndSet(false, true)) {
      return;
    }
    try {
      timer.schedule(
          () -> {
            quickQueued.set(false);
            shrinkWork.execute(() -> retryShrinks(launcher.quickShrinks()));
          },
          SHRINK_RETRY_QUICK.toMillis(),
          TimeUnit.MILLISECONDS);
    } catch (RejectedExecutionException stopping) {
      LOG.debugf("system-runner stops: no shrink is tried again");
    }
  }

  /**
   * On {@link #shrinkWork}: a look into each lease outside {@link #converging}, so a container that
   * hangs holds no estate up, then the limit set under it, when the latest estate still wants it.
   */
  private void retryShrinks(Set<String> leaseIds) {
    boolean tried = false;
    for (String leaseId : leaseIds) {
      if (!shrinksMayGoOn()) {
        return;
      }
      Optional<LeaseLauncher.ShrinkRetry> retry =
          entryOf(leaseId)
              .filter(entry -> entry.desired() == DesiredState.RUNNING)
              .flatMap(launcher::lookAgain);
      if (retry.isEmpty()) {
        continue;
      }
      converging.lock();
      try {
        RunnerSession s = session;
        if (s == null || !shrinksMayGoOn()) {
          return;
        }
        entryOf(leaseId)
            .filter(entry -> entry.desired() == DesiredState.RUNNING)
            .ifPresent(entry -> launcher.settle(retry.get(), entry));
        tried = true;
        look(s, false);
      } catch (RuntimeException e) {
        LOG.debugf("system-runner could not try a shrink again: %s", e.getMessage());
      } finally {
        converging.unlock();
      }
    }
    if (tried) {
      retryShrinksQuickly();
    }
  }

  private boolean shrinksMayGoOn() {
    return session != null && live && !decommissioning && !closing;
  }

  /**
   * Release the slot of every held lease docker no longer reports running — one that exited by
   * itself, or one the reconcile removed — then send the {@code inventory}: always when {@code
   * force}, else only when it changed. One docker did not answer for keeps its slot.
   */
  private void look(RunnerSession s, boolean force) {
    List<LeaseContainers.Seen> now;
    try {
      now = containers.list();
    } catch (RuntimeException e) {
      LOG.warnf("system-runner sends no inventory: %s", e.getMessage());
      return;
    }
    Set<String> running = new LinkedHashSet<>();
    now.stream()
        .filter(seen -> seen.running() || !seen.answered())
        .forEach(seen -> running.add(seen.leaseId()));
    for (String held : s.held()) {
      if (!running.contains(held)) {
        s.released(held);
      }
    }
    sendInventory(s, now, force);
  }

  /** The {@code inventory} from a fresh listing; nothing when docker did not answer it. */
  private void sendInventory(RunnerSession session, boolean force) {
    List<LeaseContainers.Seen> now;
    try {
      now = containers.list();
    } catch (RuntimeException e) {
      LOG.warnf("system-runner sends no inventory: %s", e.getMessage());
      return;
    }
    sendInventory(session, now, force);
  }

  private void sendInventory(RunnerSession session, List<LeaseContainers.Seen> now, boolean force) {
    synchronized (inventoryLock) {
      memory.sample(now);
      Optional<Inventory> inventory = inventory(now);
      if (inventory.isEmpty()) {
        return;
      }
      if (!force && inventory.get().equals(lastInventory)) {
        return;
      }
      try {
        session.send(inventory.get());
        lastInventory = inventory.get();
      } catch (RuntimeException e) {
        LOG.debugf("system-runner could not send its inventory: %s", e.getMessage());
      }
    }
  }

  /**
   * What of the leases is on this node, sorted by lease: every lease container RUNNING, STARTING
   * ({@code created}) or EXITED with its exit code; every lease whose last convergence failed
   * FAILED with why; every RUNNING lease of the latest {@code estate} with no container yet
   * STARTING — with {@code pulling <image> since <instant>} while its image is pulled — and every
   * ENDED one with none ENDED. Then the work volumes on the node: the runner's
   * own and every adopted one an estate entry names. Empty when docker did not answer.
   *
   * <p>A container docker did not answer an inspect of (qits-4383) is reported as last known. It is
   * never left out: qits-system takes a lease it is ending as ended when the report lacks it, and
   * the entry of the estate would say {@code ENDED} here. Never read, it is RUNNING or STARTING,
   * which moves no lease that runs, and it names no memory limit and no resolvers.
   *
   * <p>An exited container that is being replaced is STARTING, and a finished image build whose
   * digest is not known is still RUNNING (qits-4383), and FAILED after {@link
   * LeaseLauncher#SILENT_MAX}. After the first log docker does not give, no other is asked for in
   * this report; the ones not given are asked for last in the next.
   *
   * <p>A lease with a container carries its memory facts as {@link MemorySampler} last read them
   * — an EXITED one the last values read while it ran, and docker's {@code OOMKilled} — and the
   * frame the node's (qits-1818).
   *
   * <p>A lease with a container carries its resolvers, and whether they are stale against the
   * node's last resolver choice — warned of once when one turns stale (qits-2091) — or, for a
   * WORKSPACE or DESK lease, because it is not on the lease network (qits-2269).
   */
  Optional<Inventory> inventory(List<LeaseContainers.Seen> now) {
    Map<String, LeaseReport> leases = new HashMap<>();
    Optional<String> choice = nodeResolvers.last();
    Set<String> stale = new LinkedHashSet<>();
    Map<String, List<String>> offNetwork = new LinkedHashMap<>();
    boolean logsAnswer = true;
    undigested.keySet().retainAll(now.stream().map(LeaseContainers.Seen::leaseId).toList());
    List<String> askedLast = List.copyOf(undigested.keySet());
    List<LeaseContainers.Seen> inTurn = new ArrayList<>(now);
    inTurn.sort(Comparator.comparingInt(s -> askedLast.indexOf(s.leaseId())));
    for (LeaseContainers.Seen seen : inTurn) {
      boolean off = offLeaseNetwork(seen, leaseNetwork.name());
      if (off) {
        offNetwork.put(seen.leaseId(), seen.networks());
      } else if (seen.reading() != LeaseContainers.Reading.NEVER && stale(seen.dns(), choice)) {
        stale.add(seen.leaseId());
      }
      boolean resolversStale = off || stale.contains(seen.leaseId());
      LeaseState state =
          seen.running()
              ? LeaseState.RUNNING
              : seen.starting() || launcher.replacing(seen.leaseId())
                  ? LeaseState.STARTING
                  : LeaseState.EXITED;
      MemorySampler.LeaseMemory m = memory.lease(seen.leaseId());
      String digest = null;
      if (state == LeaseState.EXITED
          && SlotType.IMAGE_BUILD.name().equals(seen.slotType())
          && seen.exitCode() == 0) {
        Optional<String> known = imageDigests.get(seen.leaseId());
        if (known == null && logsAnswer) {
          known = readImageDigest(seen.id());
          logsAnswer = known != null;
          if (known != null && (known.isPresent() || pushesNothing(seen.leaseId()))) {
            imageDigests.put(seen.leaseId(), known);
            undigested.remove(seen.leaseId());
          } else {
            known = null;
            Instant since = undigested.remove(seen.leaseId());
            undigested.put(seen.leaseId(), since == null ? clock.instant() : since);
          }
        }
        if (known == null) {
          // its end is final to qits-system, digest or not, and exit code 0 a built image to
          // qits-release: not reported without the digest
          Instant since = undigested.get(seen.leaseId());
          state =
              since == null || clock.instant().isBefore(since.plus(LeaseLauncher.SILENT_MAX))
                  ? LeaseState.RUNNING
                  : LeaseState.FAILED;
        } else {
          digest = known.orElse(null);
        }
      }
      leases.put(
          seen.leaseId(),
          new LeaseReport(
              seen.leaseId(),
              state,
              seen.specHash(),
              state == LeaseState.EXITED ? seen.exitCode() : null,
              state == LeaseState.STARTING
                  ? pullingDetails.get(seen.leaseId())
                  : state == LeaseState.FAILED
                      ? "the image build ended, but docker did not give its digest within "
                          + LeaseLauncher.SILENT_MAX.toMinutes() + " min"
                      : null,
              m.oomKills(),
              m.oomEvents(),
              m.memoryPeakBytes(),
              state == LeaseState.EXITED ? seen.oomKilled() : null,
              seen.dns(),
              resolversStale,
              state == LeaseState.EXITED ? null : seen.memoryBytes(),
              digest,
              // qits-3983: the generation only of the limit this same report carries
              state == LeaseState.EXITED
                  ? null
                  : launcher.memoryGeneration(seen.leaseId(), seen.memoryBytes())));
    }
    warnStale(stale, choice);
    warnOffNetwork(offNetwork);
    failures.forEach(
        (leaseId, detail) -> {
          LeaseReport seen = leases.get(leaseId);
          leases.put(
              leaseId,
              seen == null
                  ? new LeaseReport(leaseId, LeaseState.FAILED, null, null, detail)
                  : new LeaseReport(
                      leaseId,
                      LeaseState.FAILED,
                      seen.specHash(),
                      null,
                      detail,
                      seen.oomKills(),
                      seen.oomEvents(),
                      seen.memoryPeakBytes(),
                      null,
                      seen.resolvers(),
                      seen.resolversStale(),
                      seen.memoryLimitBytes(),
                      null,
                      seen.memoryLimitGeneration()));
        });
    Set<String> volumesHere = new TreeSet<>();
    Estate e = estate;
    if (e != null) {
      for (LeaseEntry entry : e.leases()) {
        LeaseState none =
            entry.desired() == DesiredState.ENDED ? LeaseState.ENDED : LeaseState.STARTING;
        String detail = none == LeaseState.STARTING ? pullingDetails.get(entry.leaseId()) : null;
        leases.putIfAbsent(
            entry.leaseId(), new LeaseReport(entry.leaseId(), none, null, null, detail));
      }
    }
    try {
      for (String volume : session().own().volumes()) {
        if (volumes.isWork(volume)) {
          volumesHere.add(volume);
        }
      }
      if (e != null) {
        for (LeaseEntry entry : e.leases()) {
          if (entry.adopt() != null
              && LegacyAdoption.allowed(entry.slotType(), entry.adopt().volume())
              && TargetVolumes.exists(
                  docker, entry.adopt().volume(), LeaseContainers.inspectDeadline(docker))) {
            volumesHere.add(entry.adopt().volume());
          }
        }
      }
    } catch (RuntimeException listingFailed) {
      LOG.warnf("system-runner sends no inventory: %s", listingFailed.getMessage());
      return Optional.empty();
    }
    List<LeaseReport> sorted = new ArrayList<>(leases.values());
    sorted.sort(Comparator.comparing(LeaseReport::leaseId));
    return Optional.of(new Inventory(sorted, List.copyOf(volumesHere), memory.node()));
  }

  /**
   * Whether a container resolving through {@code dns} is stale against the node's {@code choice}:
   * the node offers a resolver and it is not the container's first — none at all included.
   */
  static boolean stale(List<String> dns, Optional<String> choice) {
    return choice.isPresent() && (dns.isEmpty() || !dns.getFirst().equals(choice.get()));
  }

  /**
   * Whether {@code seen} is a lease of a type this runner runs — every one on the lease network
   * ({@link SlotPolicy#runNetwork}) — and is on networks that do not include {@code leaseNetwork}:
   * a container from before qits-2269, on {@code bridge}. A container whose networks docker did not
   * say is not counted — never a staleness it may not have — and one of a removed type never.
   */
  static boolean offLeaseNetwork(LeaseContainers.Seen seen, String leaseNetwork) {
    if (seen.networks().isEmpty()) {
      return false;
    }
    for (SlotPolicy policy : SlotPolicy.values()) {
      if (policy.type.name().equals(seen.slotType())) {
        return !seen.networks().contains(leaseNetwork);
      }
    }
    return false;
  }

  /**
   * One WARN for each lease off the lease network not warned of yet, as {@link #warnStale} does
   * for resolvers: its own words, since no resolver choice is involved — on the default bridge
   * docker writes the lease's resolvers into its resolv.conf, whatever they are.
   */
  private void warnOffNetwork(Map<String, List<String>> offNetwork) {
    offNetworkWarned.retainAll(offNetwork.keySet());
    offNetwork.forEach(
        (leaseId, networks) -> {
          if (offNetworkWarned.add(leaseId)) {
            LOG.warnf(
                "system-runner's lease %s runs on %s, not on the lease network %s: stale until its"
                    + " owner refreshes it",
                leaseId, networks, leaseNetwork.name());
          }
        });
  }

  /**
   * One WARN for each lease in {@code stale} not warned of yet; every lease warned of that is no
   * longer stale — cleared, or its container gone — forgotten, so it warns again if it turns stale
   * again. Never one per look.
   */
  private void warnStale(Set<String> stale, Optional<String> choice) {
    staleWarned.retainAll(stale);
    if (choice.isEmpty()) {
      return;
    }
    String address = choice.get();
    String which = NodeTunnel.DNS_ADDRESS.equals(address) ? "node tunnel" : PlatformDns.APPLICATION;
    for (String leaseId : stale) {
      if (staleWarned.add(leaseId)) {
        LOG.warnf(
            "system-runner's lease %s runs without the %s resolver although %s answers",
            leaseId, which, address);
      }
    }
  }

  /** Whether the lease is a check or an export, whose build prints no digest; false if unknown. */
  private boolean pushesNothing(String leaseId) {
    Estate e = estate;
    return e != null
        && e.leases().stream()
            .anyMatch(
                l ->
                    l.leaseId().equals(leaseId)
                        && l.imageBuild() != null
                        && !l.imageBuild().push());
  }

  /** The digest a finished image build printed, empty for none; null when docker gave no log. */
  private Optional<String> readImageDigest(String containerId) {
    RunnerDocker.Result logs =
        docker.run(
            DockerArgv.logsTailSince(docker.binary(), containerId, 20, null),
            LeaseContainers.inspectDeadline(docker));
    if (!logs.ok()) {
      return null;
    }
    String combined = (logs.stdout() == null ? "" : logs.stdout())
        + "\n"
        + (logs.stderr() == null ? "" : logs.stderr());
    return extractImageDigest(combined);
  }

  static Optional<String> extractImageDigest(String log) {
    if (log == null || log.isEmpty()) {
      return Optional.empty();
    }
    String found = null;
    for (String line : log.split("\n")) {
      String trimmed = line.strip();
      int idx = trimmed.indexOf(SystemRunnerProtocol.IMAGE_DIGEST_PREFIX);
      if (idx >= 0) {
        String candidate =
            trimmed.substring(idx + SystemRunnerProtocol.IMAGE_DIGEST_PREFIX.length()).strip();
        if (candidate.matches("sha256:[0-9a-f]{64}")) {
          found = candidate;
        }
      }
    }
    return Optional.ofNullable(found);
  }

  private RunnerSession session() {
    RunnerSession s = session;
    if (s == null) {
      throw new IllegalStateException("no session yet");
    }
    return s;
  }
}
