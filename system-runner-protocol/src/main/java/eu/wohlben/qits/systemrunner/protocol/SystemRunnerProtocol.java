package eu.wohlben.qits.systemrunner.protocol;

import eu.wohlben.qits.runner.protocol.RunnerVocabulary;
import java.util.Set;

/**
 * The single source of truth for the target runner's control socket: its address, its capability
 * version, its own frames' tags and field names, the {@code Hello} and {@code Ack} extension keys,
 * and the roots every name the runner uses is derived from.
 *
 * <p>The lifecycle frames — {@code hello}, {@code ack}, {@code heartbeat}, {@code backlog}, {@code
 * reserve}, {@code nothing}, {@code upgrade}, {@code retire}, {@code quarantined} and {@code
 * reinstated} — are qits-runner-protocol's and byte-identical to every other runner's; none is
 * declared here. The pull frames ({@code reserve}, {@code backlog}, a take) are never used: the
 * server allocates. This class holds the target frames, which travel through {@link
 * SystemRunnerCodec}:
 *
 * <pre>
 *   Hello{heldLeases, capabilities{…, slots, engineId, hostname, credentialVolume, buildkit,
 *       releaseIsolation}}
 *     → Ack{slots, adoptedLeases, slotImages{workspace, desk, release?}, probeImage,
 *         registryMirrors,
 *         nodeMirror?{git, artifacts?, images?, image, clientId, clientSecret, tokenUrl,
 *         githostUrl, eventsUrl, projectsUrl, registryUrl?, mirrorUrl?, imageMirrorUrl?},
 *         nodeMirrorResets?{git, artifacts?, images?}}
 *   Estate{leases[{leaseId, slotType, desired, spec, specHash, workVolume, adopt}], purges[],
 *       warmImages[], workVolumes[]}
 *     ← Inventory{leases[{leaseId, state, specHash, exitCode, detail,
 *         oomKills?, oomEvents?, memoryPeakBytes?, oomKilled?}], volumes[],
 *         node?{nodeOomKills?, kernelOomKills?, memoryMaxBytes?}}
 *   ProbeLogin → LoginState{claude, kimi, checkedAt, volume}
 *   HealthCheck{requestId} → HealthChecked{ok, detail, requestId, checks}
 *   SignIn{signInId, harness}, SignInCode{signInId, code}, SignInCancel{signInId}
 *     → SignInProgress{signInId, harness, state, url, userCode, detail} … (LoginState after SUCCEEDED)
 *   Docker{requestId, op, name, tail, since, argv, timeoutSeconds}
 *     → DockerResult{requestId, status, body, truncated, exitCode, stderr}
 *   ← Usage{cpuBusyPercent?, cpuCount?, memoryTotalBytes?, memoryAvailableBytes?,
 *       diskTotalBytes?, diskUsedBytes?} every 5 s, unasked (qits-3963)
 * </pre>
 *
 * <p><b>Identity is not on the wire.</b> The runner presents a bearer minted from the idp client it
 * registered; qits-system knows which target this is before the first frame is read.
 */
public final class SystemRunnerProtocol {

  /**
   * The capability version the runner announces in its {@code Hello} and qits-system echoes in its
   * {@code Ack}. Bumped only when either side must branch on a change: a new frame or a new field
   * is not a bump, because both codecs drop an unknown type and ignore an unknown field.
   */
  public static final int CAPABILITY_VERSION = 1;

  /** The control socket's path below the service's public url: {@code wss://system.qits.<d>…}. */
  public static final String SOCKET_PATH = "/system/targets/socket";

  /**
   * The target runner's names for the two lists the base carries across a lost socket: the leases
   * it holds ({@code Hello}) and the ones the host kept ({@code Ack}).
   */
  public static final RunnerVocabulary VOCABULARY =
      new RunnerVocabulary("heldLeases", "adoptedLeases");

  /**
   * The environment key of a RELEASE lease's spec that holds its step script (qits-3372). The
   * runner runs it once with {@code bash -c} (or {@code sh -c} when the image has no bash) in
   * {@code /workspace}, stderr joined to stdout; the container's exit code is the step's.
   */
  public static final String RELEASE_STEP = "QITS_RELEASE_STEP";

  /** The work key every RELEASE lease's volume starts with (qits-3372): {@code rel-<request>}. */
  public static final String RELEASE_WORK_KEY_PREFIX = "rel-";

  /**
   * The {@link LeaseEntry#role} of a target's standing release preparer (qits-3601): one RELEASE
   * lease per target that offers release memory. It mounts the target's whole release work volume
   * at {@link #PREPARER_WORK_DIR}, restarts when it dies, and holds no release memory.
   */
  public static final String ROLE_PREPARER = "PREPARER";

  /** Where the preparer sees every request's work directory, as {@code <this>/<work key>}. */
  public static final String PREPARER_WORK_DIR = "/work";

  /**
   * Where a release container sees the node git mirror (qits-3545), read-only. The preparer mounts
   * the mirror's whole state volume here; a request's lease that names a {@link LeaseRepository}
   * mounts only that repository's object store, at the same place below it: {@link
   * LeaseRepository#objectsPath()}.
   */
  public static final String NODE_GIT_DIR = "/qits-node-git";

  /**
   * The variable a request's lease finds its repository's mirrored object store in (qits-3545):
   * {@link LeaseRepository#objectsPath()}, set only when the runner mounted it.
   */
  public static final String NODE_GIT_OBJECTS = "QITS_NODE_GIT_OBJECTS";

  /**
   * The variable the preparer finds the whole mirror in (qits-3545): {@link #NODE_GIT_DIR}, set
   * only when the runner mounted it.
   */
  public static final String NODE_GIT_MIRROR = "QITS_NODE_GIT_MIRROR";

  /**
   * The trailer line prefix an {@link SlotType#IMAGE_BUILD} wrapper writes when {@code buildctl}
   * produces an image digest (qits-3379).
   */
  public static final String IMAGE_DIGEST_PREFIX = "QITS_IMAGE_DIGEST=";

  /**
   * Optional registry auth JSON ({@code DOCKER_CONFIG/config.json} body) passed by qits-system to
   * an {@link SlotType#IMAGE_BUILD} lease container for BuildKit's push session alone — never
   * exposed as a {@code --secret} to any Dockerfile {@code RUN} step (qits-3379).
   */
  public static final String IMAGE_BUILD_REGISTRY_AUTH = "QITS_IMAGE_BUILD_REGISTRY_AUTH";

  /**
   * qits-3952: an {@link SlotType#IMAGE_BUILD} lease whose entry names a {@code repository} builds
   * from the git host, not from a work volume. These three spec variables say from where: the
   * repository's https git address, the commit (40 hex digits) and a token that may read it. The
   * wrapper fetches that one commit into the container's {@code /tmp} and builds there; the token
   * reaches git alone and is unset before {@code buildctl} starts.
   */
  public static final String IMAGE_BUILD_GIT_URL = "QITS_IMAGE_BUILD_GIT_URL";

  /** The commit of a git-context image build (qits-3952). */
  public static final String IMAGE_BUILD_GIT_SHA = "QITS_IMAGE_BUILD_GIT_SHA";

  /** The token a git-context image build fetches with (qits-3952). */
  public static final String IMAGE_BUILD_GIT_TOKEN = "QITS_IMAGE_BUILD_GIT_TOKEN";

  /**
   * The spec variable by which a RELEASE request lease asks for its own image builder (qits-3959):
   * {@link #IMAGE_BUILDER_ROOTLESS} lets its container make user namespaces, so rootless BuildKit
   * builds the request's images inside it, charged to its own memory, instead of on the node's
   * shared builder. Any other value, or the key on any other lease, is refused.
   */
  public static final String RELEASE_IMAGE_BUILDER = "QITS_RELEASE_IMAGE_BUILDER";

  /** The one value of {@link #RELEASE_IMAGE_BUILDER} (qits-3959). */
  public static final String IMAGE_BUILDER_ROOTLESS = "rootless-buildkit";

  /**
   * The variable the runner gives a lease with its own image builder (qits-3959): the node's
   * buildkitd registry tables — the {@code [registry."<host>"]} sections of the shared builder's
   * buildkitd.toml, the node's image cache first while it serves, and nothing else — as base64 of
   * the TOML, one line. The request's rootless buildkitd starts with it as its {@code --config}, so
   * it pulls as the shared builder does. Decided by the runner at the lease's create, never part of
   * the spec or its hash; a spec's own is dropped. Absent when the node names no registry.
   */
  public static final String RELEASE_BUILDKIT_REGISTRY_CONFIG =
      "QITS_RELEASE_BUILDKIT_REGISTRY_CONFIG";

  /** At most this many commands run at once in one lease ({@link Exec}, qits-3601). */
  public static final int MAX_RUNNING_EXECS = 4;

  /** An {@code adopt} naming something outside the retired runners' patterns. */
  public static final String ADOPT_NOT_ALLOWED = "adopt name not allowed";

  // --- the identity roots ------------------------------------------------------------------------
  //
  // qits-runner-toolkit's RunnerIdentity is built from exactly these, by the runner and by
  // qits-system-service for its install script. They are java.* constants rather than an identity
  // because RunnerIdentity lives in the toolkit, which this jar must not depend on; both embedders
  // pass them in the same order, with SystemRunnerBinary.VERSION, CAPABILITY_VERSION and
  // VOCABULARY. The toolkit's KnownRunnerNamespaces spells the first four too, and the runner
  // module's SystemRunnerIdentityTest holds them equal.

  /** {@code RunnerIdentity.kind}. */
  public static final String KIND = "targets";

  /** {@code RunnerIdentity.envPrefix}: every variable is {@code QITS_SYSTEM_RUNNER_<NAME>}. */
  public static final String ENV_PREFIX = "QITS_SYSTEM_RUNNER_";

  /** {@code RunnerIdentity.labelRoot}: {@code qits.system.runner=<targetId>} and below it. */
  public static final String LABEL_ROOT = "qits.system.runner";

  /** {@code RunnerIdentity.namePrefix}: every container and volume the runner names. */
  public static final String NAME_PREFIX = "qits-system-runner";

  /** {@code RunnerIdentity.imageRepository}, below the registry host and without a tag. */
  public static final String IMAGE_REPOSITORY = "qits/qits-system-runner";

  /** {@code RunnerIdentity.defaultStateDir}: where the state volume is mounted. */
  public static final String STATE_DIR = "/var/lib/qits-system-runner";

  /** {@code RunnerIdentity.registerPath}: the register door, {@code {id}} the target id. */
  public static final String REGISTER_PATH = "/system/api/targets/{id}/register";

  /** {@code RunnerIdentity.serviceName}: the runner's own log lands in {@code _service/<this>}. */
  public static final String SERVICE_NAME = "qits-system-runner";

  /** {@code RunnerIdentity.workLabelSuffix}: {@code qits.system.runner.lease=<leaseId>}. */
  public static final String WORK_LABEL_SUFFIX = "lease";

  private SystemRunnerProtocol() {}

  /** The {@code "type"} discriminator values of the target frames. */
  public static final class Type {
    // qits-system -> runner
    public static final String ESTATE = "estate";
    public static final String PROBE_LOGIN = "probeLogin";
    public static final String HEALTH_CHECK = "healthCheck";
    public static final String SIGN_IN = "signIn";
    public static final String SIGN_IN_CODE = "signInCode";
    public static final String SIGN_IN_CANCEL = "signInCancel";
    public static final String DOCKER = "docker";
    // qits-3601: a command in a running lease
    public static final String EXEC = "exec";
    // runner -> qits-system
    public static final String INVENTORY = "inventory";
    public static final String LOGIN_STATE = "loginState";
    public static final String HEALTH_CHECKED = "healthChecked";
    public static final String SIGN_IN_PROGRESS = "signInProgress";
    public static final String DOCKER_RESULT = "docker-result";
    public static final String EXEC_RESULT = "exec-result";
    public static final String EXEC_EXITED = "exec-exited";
    // qits-3963: the node's live CPU, memory and disk use, every few seconds
    public static final String USAGE = "usage";

    /** Every target type — what {@link SystemRunnerCodec#types()} answers. */
    public static final Set<String> ALL =
        Set.of(
            ESTATE,
            PROBE_LOGIN,
            HEALTH_CHECK,
            SIGN_IN,
            SIGN_IN_CODE,
            SIGN_IN_CANCEL,
            DOCKER,
            EXEC,
            INVENTORY,
            LOGIN_STATE,
            HEALTH_CHECKED,
            SIGN_IN_PROGRESS,
            DOCKER_RESULT,
            EXEC_RESULT,
            EXEC_EXITED,
            USAGE);

    private Type() {}
  }

  /** The field names of the target frames, of the objects nested in them, and of the extensions. */
  public static final class Field {
    public static final String TYPE = "type";
    // estate
    public static final String LEASES = "leases";
    public static final String PURGES = "purges";
    public static final String WARM_IMAGES = "warmImages";
    // estate, qits-3371/qits-3372: the work keys of the volumes the target holds
    public static final String WORK_VOLUMES = "workVolumes";
    // estate, qits-4261: the target's host-cleanup scope, OWN or NODE; left out while null
    public static final String HOST_CLEANUP = "hostCleanup";
    // a lease entry
    public static final String LEASE_ID = "leaseId";
    public static final String SLOT_TYPE = "slotType";
    public static final String DESIRED = "desired";
    public static final String SPEC = "spec";
    public static final String SPEC_HASH = "specHash";
    public static final String WORK_VOLUME = "workVolume";
    public static final String ADOPT = "adopt";
    // a lease entry, qits-2091: left out when 0
    public static final String GENERATION = "generation";
    // a lease entry, qits-3601: each left out when null (MEMORY is the spec's key below)
    public static final String ROLE = "role";
    // a lease entry, qits-3545: left out when null; {projectId, name}
    public static final String REPOSITORY = "repository";
    public static final String PROJECT_ID = "projectId";
    // a lease entry, qits-3983: the owner's counter of its memory, left out when 0
    public static final String MEMORY_GENERATION = "memoryGeneration";
    // a lease entry, qits-3379: left out when null; structured IMAGE_BUILD spec
    public static final String IMAGE_BUILD = "imageBuild";
    public static final String WORKTREE = "worktree";
    public static final String CONTEXT = "context";
    public static final String DOCKERFILE_DIR = "dockerfileDir";
    public static final String DOCKERFILE = "dockerfile";
    public static final String TARGET = "target";
    public static final String PUSH = "push";
    public static final String OUTPUT_DIR = "outputDir";
    public static final String BUILD_ARGS = "buildArgs";
    public static final String TAGS = "tags";
    public static final String CACHE_FROM = "cacheFrom";
    public static final String CACHE_INLINE = "cacheInline";
    // adopt
    public static final String CONTAINER = "container";
    public static final String VOLUME = "volume";
    // spec
    public static final String IMAGE = "image";
    public static final String ENV = "env";
    public static final String USER = "user";
    public static final String LIMITS = "limits";
    public static final String MEMORY = "memory";
    public static final String MEMORY_SWAP = "memorySwap";
    public static final String PIDS_LIMIT = "pidsLimit";
    public static final String CPUS = "cpus";
    public static final String OOM_SCORE_ADJ = "oomScoreAdj";
    // spec, qits-3510: left out when null
    public static final String MOUNT_POLICY = "mountPolicy";
    // spec, qits-4172: the capabilities its target must have, left out when empty
    public static final String REQUIRES = "requires";
    // inventory
    public static final String STATE = "state";
    public static final String EXIT_CODE = "exitCode";
    public static final String DETAIL = "detail";
    public static final String VOLUMES = "volumes";
    // inventory, qits-1818: a lease report's memory facts, and the node's — each left out when null
    public static final String OOM_KILLS = "oomKills";
    public static final String OOM_EVENTS = "oomEvents";
    public static final String MEMORY_PEAK_BYTES = "memoryPeakBytes";
    public static final String OOM_KILLED = "oomKilled";
    public static final String NODE = "node";
    public static final String NODE_OOM_KILLS = "nodeOomKills";
    public static final String KERNEL_OOM_KILLS = "kernelOomKills";
    public static final String MEMORY_MAX_BYTES = "memoryMaxBytes";
    // inventory, qits-2362: the node's physical memory, appended last so the wire stays additive
    public static final String MEMORY_TOTAL_BYTES = "memoryTotalBytes";
    // inventory, qits-2503: the cap of the target's shared buildkitd, appended last as well
    public static final String BUILDER_MEMORY_BYTES = "builderMemoryBytes";
    // inventory, qits-2568: the width of the target's builder gate, appended last as well
    public static final String BUILDER_CONCURRENT_BUILDS = "builderConcurrentBuilds";
    // inventory, qits-2844: the node's available memory, swap and pressure, appended last as well
    public static final String MEMORY_AVAILABLE_BYTES = "memoryAvailableBytes";
    public static final String SWAP_TOTAL_BYTES = "swapTotalBytes";
    public static final String SWAP_FREE_BYTES = "swapFreeBytes";
    public static final String MEMORY_PRESSURE_FULL_AVG300 = "memoryPressureFullAvg300";
    // inventory, qits-3958: the node's online CPUs and 1-minute load, appended last as well
    public static final String CPU_COUNT = "cpuCount";
    public static final String CPU_LOAD1 = "cpuLoad1";

    /** The node's CPU and disk pressure (qits-4386), each left out when null. */
    public static final String CPU_PRESSURE_SOME_AVG10 = "cpuPressureSomeAvg10";

    public static final String IO_PRESSURE_FULL_AVG60 = "ioPressureFullAvg60";
    // usage, qits-3963 (CPU_COUNT, MEMORY_TOTAL_BYTES and MEMORY_AVAILABLE_BYTES above)
    public static final String CPU_BUSY_PERCENT = "cpuBusyPercent";
    public static final String DISK_TOTAL_BYTES = "diskTotalBytes";
    public static final String DISK_USED_BYTES = "diskUsedBytes";
    // inventory, qits-2091: a lease report's resolvers — left out when empty, and false
    public static final String RESOLVERS = "resolvers";
    public static final String RESOLVERS_STALE = "resolversStale";
    // inventory, qits-3601: a lease report's memory limit, left out when null
    public static final String MEMORY_LIMIT_BYTES = "memoryLimitBytes";
    // inventory, qits-3983: the memory generation that limit is, left out when null
    public static final String MEMORY_LIMIT_GENERATION = "memoryLimitGeneration";
    // inventory, qits-3379: an IMAGE_BUILD lease report's image digest, left out when null
    public static final String DIGEST = "digest";
    // loginState (VOLUME above)
    public static final String CLAUDE = "claude";
    public static final String KIMI = "kimi";
    public static final String CHECKED_AT = "checkedAt";
    // healthCheck — healthChecked is HealthWire's
    public static final String REQUEST_ID = "requestId";
    // signIn, signInCode, signInCancel and signInProgress (STATE and DETAIL above)
    public static final String SIGN_IN_ID = "signInId";
    public static final String HARNESS = "harness";
    public static final String CODE = "code";
    public static final String URL = "url";
    public static final String USER_CODE = "userCode";
    // docker (REQUEST_ID above)
    public static final String OP = "op";
    public static final String NAME = "name";
    public static final String TAIL = "tail";
    public static final String SINCE = "since";
    public static final String ARGV = "argv";
    public static final String TIMEOUT_SECONDS = "timeoutSeconds";
    // docker, qits-4261: the GC_* ops' request, a JSON object as a string; left out while null
    public static final String GC = "gc";
    // docker-result (REQUEST_ID and EXIT_CODE above)
    public static final String STATUS = "status";
    public static final String BODY = "body";
    public static final String TRUNCATED = "truncated";
    public static final String STDERR = "stderr";
    // exec and exec-result, qits-3601 (REQUEST_ID, OP, ARGV, ENV, LEASE_ID, STATUS, DETAIL, STATE,
    // EXIT_CODE and OOM_KILLED above)
    public static final String EXEC_ID = "execId";
    public static final String WORKDIR = "workdir";
    public static final String OFFSET = "offset";
    public static final String SECRET_ENV = "secretEnv";
    public static final String EXEC_IDS = "execIds";
    public static final String TEXT = "text";
    public static final String MORE = "more";
    public static final String EXECS = "execs";
    // exec, qits-3510: left out when false
    public static final String SECRET_FILES = "secretFiles";
    // the Hello capabilities extension
    public static final String SLOTS = "slots";
    public static final String ENGINE_ID = "engineId";
    public static final String HOSTNAME = "hostname";
    public static final String CREDENTIAL_VOLUME = "credentialVolume";
    public static final String BUILDKIT = "buildkit";
    // the Hello capabilities extension, qits-3510: absent from a runner before it (read as false)
    public static final String RELEASE_ISOLATION = "releaseIsolation";
    // the Hello capabilities extension, qits-4172: absent from a runner before it (read as false);
    // also the one value a spec's REQUIRES knows
    public static final String KVM = "kvm";
    // the Hello capabilities extension, qits-4786: absent from a runner before it (read as false)
    public static final String PULLS_BEFORE_DRAIN = "pullsBeforeDrain";
    // the Ack extension
    public static final String SLOT_IMAGES = "slotImages";
    public static final String WORKSPACE = "workspace";
    public static final String DESK = "desk";
    // qits-3372: the release step images' prefix, left out while null
    public static final String RELEASE = "release";
    public static final String PROBE_IMAGE = "probeImage";
    public static final String REGISTRY_MIRRORS = "registryMirrors";
    // the Ack extension, qits-3003: the node mirror, absent from a host before it (read as off);
    // its image is IMAGE above
    public static final String NODE_MIRROR = "nodeMirror";
    public static final String GIT = "git";
    public static final String CLIENT_ID = "clientId";
    public static final String CLIENT_SECRET = "clientSecret";
    public static final String TOKEN_URL = "tokenUrl";
    public static final String GITHOST_URL = "githostUrl";
    public static final String EVENTS_URL = "eventsUrl";
    public static final String PROJECTS_URL = "projectsUrl";
    // qits-3004: the node mirror's artifacts part, each key left out while false or null so an Ack
    // before it keeps its spelling; artifacts is also nodeMirrorResets' artifacts key
    public static final String ARTIFACTS = "artifacts";
    public static final String REGISTRY_URL = "registryUrl";
    public static final String MIRROR_URL = "mirrorUrl";
    // qits-3005: the node mirror's image part, each key left out while false or null like
    // ARTIFACTS; it shares REGISTRY_URL with the artifacts part, and images is also
    // nodeMirrorResets' images key
    public static final String IMAGES = "images";
    public static final String IMAGE_MIRROR_URL = "imageMirrorUrl";
    // qits-3357: the platform's Go module prefix, qits.<d>, for the artifacts part; left out while
    // null like the keys above, and a runner before it ignores it
    public static final String GO_MODULE_PREFIX = "goModulePrefix";
    // the Ack extension, qits-3021: each node mirror option's reset generation, absent while none
    // was ever asked; its git key is GIT above
    public static final String NODE_MIRROR_RESETS = "nodeMirrorResets";
    // the Ack extension, qits-3957: the MB the target's builder may take — the node's release
    // memory — absent while it offers none; a runner before it ignores it
    public static final String BUILDER_MEMORY = "builderMemory";

    private Field() {}
  }
}
