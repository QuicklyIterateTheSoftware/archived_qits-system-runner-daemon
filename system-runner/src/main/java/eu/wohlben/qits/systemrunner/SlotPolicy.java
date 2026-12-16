package eu.wohlben.qits.systemrunner;

import eu.wohlben.qits.containers.driver.spec.ContainerSpec;
import eu.wohlben.qits.containers.driver.spec.LifecyclePolicy;
import eu.wohlben.qits.containers.driver.spec.UserNamespaces;
import eu.wohlben.qits.containers.driver.spec.VolumeView;
import eu.wohlben.qits.systemrunner.protocol.ImageBuild;
import eu.wohlben.qits.systemrunner.protocol.LeaseEntry;
import eu.wohlben.qits.systemrunner.protocol.LeaseSpec;
import eu.wohlben.qits.systemrunner.protocol.MountPolicy;
import eu.wohlben.qits.systemrunner.protocol.SlotImages;
import eu.wohlben.qits.systemrunner.protocol.SlotType;
import eu.wohlben.qits.systemrunner.protocol.SystemRunnerProtocol;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * <b>What a lease's container is allowed to be, per slot type</b> — the part of a container no
 * frame can say. A {@link LeaseSpec} carries an image, an environment, a user and limits; every
 * mount, network, capability, {@code --init} and restart flag is this table's, fixed in the runner,
 * so a spec relayed by qits-system can never ask for a docker socket, a host path or another
 * tenant's volume. {@code SlotPolicyTest} asserts every cell.
 *
 * <pre>
 *                     CI                              WORKSPACE                DESK                  AGENT                 RELEASE
 *   image prefix      Ack.slotImages.ci               Ack.slotImages.workspace Ack.slotImages.desk   Ack.slotImages.agent  Ack.slotImages.release, a directory
 *   user              spec, never 0                   spec, never 0            spec, never 0         spec, never 0         spec, never 0
 *   /claude-home      never                           credential volume, rw    credential volume, rw credential volume, rw never
 *   /workspace        container filesystem            work volume              work volume           work volume           work volume
 *   work volume       none                            ws-<rowId>               desk-<deskId>         agent-<agentId>       rel-<request>
 *   caches            ci-git, ci-daemon (+)           m2, pnpm                 m2, pnpm              m2, pnpm              none
 *   /run/qits-node    never                           node-git volume          node-git volume       node-git volume       never
 *   artifacts (§)     the node's in the spec env      artifacts.env there      artifacts.env there   artifacts.env there   the node's in the spec env
 *   node git (¶)      never                           gitconfig there          gitconfig there       gitconfig there       QITS_NODE_GIT_URL
 *   mirror objects (‡) never                          never                    never                 never                 the entry's repository's, ro
 *   networks          bridge + the build network      the lease network        the lease network     the lease network     the lease network
 *                     + qits-private (*)              + qits-private (*)       + qits-private (*)    + qits-private (*)    + qits-private (*)
 *   BUILDKIT_HOST     injected                        never                    never                 never                 never
 *   QITS_CI_BUILDER_SLOTS injected                    never                    never                 never                 never
 *   command           the image's                     the image's              the image's           the image's           STEP_WRAPPER: QITS_RELEASE_STEP once,
 *                                                                                                                       or HOLD_WRAPPER without it (qits-3601)
 *   cap-drop / nnp    yes / yes                       no / no                  no / no               no / no               yes / yes
 *   --init            yes                             yes                      yes                   yes                   yes
 *   restart           no                              no                       unless-stopped        unless-stopped        no
 *   on ENDED          container removed               container removed, work volume kept
 *
 *   resolvers         the node's (+)                  the node's (+)           the node's (+)        the node's (+)
 *
 *   PREPARER (qits-3601): a RELEASE lease with role PREPARER. RELEASE in every cell but these: the
 *   target's release work volume whole at /work instead of a request's at /workspace, restart
 *   unless-stopped, PREPARER_WRAPPER as its command, and the node git mirror's whole state volume
 *   read-only at /qits-node-git (‡).
 *
 *   (*) where the node's daemon has qits-private, qits-dns's VIP the first resolver
 *   (+) qits-dns's VIP first with (*); else 100.96.0.1 first where the node tunnel's DNS answers
 *   (+) no shared dependency cache: every CI lease could write one, so a branch build could plant
 *       a jar or module a later release build reads unchecked (qits-3419, qits-3463)
 *   (§) qits-3004: while the node mirror's artifacts routing is live ({@link NodeMirrorPlane}), a
 *       CI lease created then has its spec's artifacts variables replaced by the node's; the agent
 *       types read the node's from {@code /run/qits-node/artifacts.env} themselves. A RELEASE
 *       lease's are replaced the same way (qits-3377), with the values reached from the lease
 *       network ({@link NodeArtifacts}): its steps get no token, and the platform's registries
 *       answer 401 without one
 *   (¶) qits-3377: while the node mirror's git routing is written — its git part healthy and
 *       reached from the lease network — a RELEASE lease created then gets {@code
 *       QITS_NODE_GIT_URL=http://<gateway>:47380/git/}, and none otherwise. Its checkout fetches
 *       from there first, with no credential, then the rest from the githost. A spec's own is
 *       dropped. CI never gets it: it has its own git cache
 *
 *   (‡) qits-3545: {@link #nodeGitObjects}. While the node mirror's git option is on, a RELEASE
 *       lease whose entry names a repository gets that repository's object store from the mirror's
 *       state volume, read-only, at /qits-node-git/<projectId>/<name>.git/objects, and its path in
 *       QITS_NODE_GIT_OBJECTS — only when the mirror holds it and docker is 26 or newer (a volume
 *       subpath). The preparer gets the whole state volume read-only at /qits-node-git and
 *       QITS_NODE_GIT_MIRROR, so a path below it is the same in both. Decided at create, never
 *       hashed ({@link NodeGitObjectsView})
 *
 *   CI and RELEASE side by side (qits-3377). Both: the node's artifacts values and QITS_NODE_GOPROXY
 *   in the environment, cap-drop ALL, no-new-privileges, --init, no restart, no credential volume.
 *   CI only: the build plane (BUILDKIT_HOST, QITS_CI_BUILDER_SLOTS, the build network) and the
 *   shared ci-git and ci-daemon caches, which every CI lease writes. RELEASE only: the request's
 *   own work volume at /workspace, which holds its dependency caches too, and the step wrapper.
 *   No shared cache for RELEASE: a branch build could plant there what a release then reads. No
 *   token from the runner for either: a lease's environment is its spec's, plus the cells above.
 *
 *   The lease network is the runner's own bridge {@code qits-system-runner-leases-<id8>} ({@link
 *   LeaseNetwork}, qits-2269), the network at {@code docker create}.
 *
 *   GIT_READ_ONLY (qits-3510): a RELEASE request lease whose spec says mountPolicy GIT_READ_ONLY.
 *   RELEASE in every cell but one: over its read-write work volume, its request's git store
 *   (<release work>/<work key>/git, a second bound volume {@code
 *   qits-system-runner-work-<work key>-git-<id8>}) read-only at /workspace/git and at
 *   /work/<work key>/git ({@link #gitViews}). Refused on the preparer, which writes the store, and
 *   on every other type. Decided by the spec, so in its hash, and in the mounts label
 *
 *   IMAGE BUILDER (qits-3959): a RELEASE request lease whose spec env says
 *   QITS_RELEASE_IMAGE_BUILDER=rootless-buildkit ({@link #imageBuilder}). RELEASE in every cell but
 *   these: a numeric uid (refused otherwise) run as uid:uid, no no-new-privileges, and after
 *   cap-drop ALL the driver's UserNamespaces (--cap-add SETGID/SETUID, docker's default seccomp
 *   profile plus the calls runc needs in a user namespace; {@link UserNamespaceProfile}: with
 *   apparmor=unconfined on an AppArmor host), so rootless BuildKit in the
 *   container builds the request's images under its own memory. Refused on the preparer and on
 *   every other type, and for any other value. Decided by the spec, so in its hash
 *
 *   IMAGE_BUILD_GIT (qits-3952): an IMAGE_BUILD lease whose entry names a repository. IMAGE_BUILD
 *   in every cell but these: no work volume and no work key, and its wrapper first fetches the
 *   commit QITS_IMAGE_BUILD_GIT_SHA of QITS_IMAGE_BUILD_GIT_URL into the container's /tmp and
 *   builds from there. It needs no volume, so qits-system places it on any release target.
 *
 *   Not a lease's, so not in the table: the builder a CI lease dials ({@link BuildPlane}) and the
 *   runner's own successor ({@link SystemRunnerDomain#successorDns()}) get 100.96.0.1 first where
 *   the node tunnel's DNS answers too (qits-2090), never the edge's VIP.
 * </pre>
 *
 * <p>A spec env key the policy owns ({@link #OWNED_ENV}) is refused, naming the key: {@code
 * CLAUDE_CONFIG_DIR} is the policy's ({@code /claude-home/.claude} for every type that mounts the
 * credential volume), {@code BUILDKIT_HOST} and {@code QITS_CI_BUILDER_SLOTS} are CI's build plane,
 * and {@code HOME} is the image's — a spec that moved it would move where every tool looks for its
 * configuration. {@code QITS_CI_BUILDER_SLOTS} is the width of qits-ci-daemon's target-wide FIFO
 * build gate (a {@code buildctl} shim, its gate directory under {@code /cache/git}) a CI lease's
 * builds queue at before they reach the shared builder — {@link BuildPlane#concurrentBuilds()}, as
 * many builds as the node's release memory holds (qits-3957) — never buildkitd's own {@code
 * max-parallelism} (qits-1807).
 *
 * <p>The {@code qits-private} membership and its resolvers (*) are not this table's to decide:
 * they are a fact of the node's docker daemon, not of the slot type, so {@link PlatformDns} adds
 * them to the spec this table built, just before the create, wherever that daemon has the overlay
 * (qits-2062, qits-3261) — and off the platform host, nothing; there {@link NodeTunnel} puts the
 * node tunnel's {@code 100.96.0.1} first among the resolvers where it answers (qits-2068), on
 * the run's network alone. {@link #containerSpec} itself never sets either, and neither enters the
 * spec-hash or mounts label, still: each lease's resolvers are reported, with whether they are
 * stale against what the node offers now, and refreshed only by the owner through the lease's
 * generation (qits-2091).
 *
 * <p>WORKSPACE, DESK and AGENT run on the lease network, not docker's default {@code bridge}
 * (qits-2269): on {@code bridge} docker writes the {@code --dns} servers straight into the lease's
 * {@code /etc/resolv.conf}, and musl's resolver asks them all at once, so the LAN's public answer
 * beats the node tunnel's private one; on a user-defined network the lease resolves through
 * docker's embedded {@code 127.0.0.11}, which asks them in order — from the {@code docker create}
 * on, since the lease network is the create's {@code --network}. Only CI is still created on {@code
 * bridge}; its build network and {@code qits-private} are joined between the create and the start
 * (qits-2270), so no type's process starts on {@code bridge} alone ({@link RunNetwork}).
 *
 * <p>WORKSPACE runs under {@code --init}, as the DIRECT workspace container always did: without tini
 * the workspace daemon is PID 1 and a session leader, so the first terminal it opens for an agent
 * becomes its own controlling terminal, and the agent's {@code setsid --ctty} is refused with
 * EPERM. Every agent harness then exits 1 at launch (qits-1598). Tini also reaps the daemon's
 * zombie children.
 */
enum SlotPolicy {
  CI(
      SlotType.CI,
      true,
      false,
      false,
      List.of(Cache.CI_GIT, Cache.CI_DAEMON),
      true,
      true,
      true,
      true,
      true,
      false,
      false,
      RunNetwork.BRIDGE,
      null,
      false,
      NodeArtifacts.CI_NETWORKS),
  WORKSPACE(
      SlotType.WORKSPACE,
      true,
      true,
      true,
      List.of(Cache.M2, Cache.PNPM),
      false,
      false,
      false,
      false,
      true,
      false,
      true,
      RunNetwork.LEASE,
      "ws-",
      false,
      NodeArtifacts.SPEC),
  DESK(
      SlotType.DESK,
      true,
      true,
      true,
      List.of(Cache.M2, Cache.PNPM),
      false,
      false,
      false,
      false,
      true,
      true,
      true,
      RunNetwork.LEASE,
      "desk-",
      false,
      NodeArtifacts.SPEC),
  /**
   * A long-running agent (qits-2519): DESK's policy in every cell, its work volume {@code
   * agent-<agentId>} alone different.
   */
  AGENT(
      SlotType.AGENT,
      true,
      true,
      true,
      List.of(Cache.M2, Cache.PNPM),
      false,
      false,
      false,
      false,
      true,
      true,
      true,
      RunNetwork.LEASE,
      "agent-",
      false,
      NodeArtifacts.SPEC),
  /**
   * One release step (qits-3372): the request's work volume at {@code /workspace}, and at {@code
   * /work/<work key>} too (qits-3601, {@link #workAlias}), and nothing else of the node's, on the lease network, CI's hardening, and a fixed command that runs the spec's
   * {@link SystemRunnerProtocol#RELEASE_STEP} once ({@link #STEP_WRAPPER}). No build plane: an image
   * build from a release step is not this policy's yet. The node mirror's artifacts addresses in
   * its environment, as CI has them, and its git base (qits-3377, {@link
   * NodeArtifacts#LEASE_NETWORK}).
   */
  RELEASE(
      SlotType.RELEASE,
      true,
      false,
      true,
      List.of(),
      false,
      false,
      true,
      true,
      true,
      false,
      false,
      RunNetwork.LEASE,
      SystemRunnerProtocol.RELEASE_WORK_KEY_PREFIX,
      true,
      NodeArtifacts.LEASE_NETWORK),
  /**
   * A target's standing release preparer (qits-3601): a RELEASE lease whose {@link
   * LeaseEntry#role} is {@link SystemRunnerProtocol#ROLE_PREPARER}. RELEASE's hardening and
   * network, but the target's whole release work volume at {@link
   * SystemRunnerProtocol#PREPARER_WORK_DIR} — every request's directory — and {@code --restart
   * unless-stopped}, since it serves every request and must not stay down. It runs {@link
   * #PREPARER_WRAPPER}. It is the one container that mounts that volume whole; a request's own
   * lease sees only its directory, through a volume bound to it ({@link ReleaseWork}).
   */
  PREPARER(
      SlotType.RELEASE,
      true,
      false,
      false,
      List.of(),
      false,
      false,
      true,
      true,
      true,
      true,
      false,
      RunNetwork.LEASE,
      null,
      false,
      NodeArtifacts.LEASE_NETWORK),
  /**
   * A platform-owned image build (qits-3379): runs {@link #imageBuildWrapper} (invoking {@code
   * buildctl} against {@link BuildPlane}) under the request's work volume and release memory pool,
   * never running a repository script from {@code QITS_RELEASE_STEP} and never exposing push
   * credentials to Dockerfile {@code RUN} steps.
   */
  IMAGE_BUILD(
      SlotType.IMAGE_BUILD,
      true,
      false,
      true,
      List.of(),
      true,
      true,
      true,
      true,
      true,
      false,
      false,
      RunNetwork.LEASE,
      SystemRunnerProtocol.RELEASE_WORK_KEY_PREFIX,
      false,
      NodeArtifacts.LEASE_NETWORK),
  /**
   * An image build from the git host (qits-3952): {@link #IMAGE_BUILD} without a work volume. The
   * entry names a repository and the spec the commit ({@link
   * SystemRunnerProtocol#IMAGE_BUILD_GIT_SHA}); the wrapper fetches that commit into the
   * container's {@code /tmp} and builds there ({@link #imageBuildWrapper(ImageBuild, Map,
   * boolean)}). With no volume to hold it, the lease may run on any release target.
   */
  IMAGE_BUILD_GIT(
      SlotType.IMAGE_BUILD,
      true,
      false,
      false,
      List.of(),
      true,
      true,
      true,
      true,
      true,
      false,
      false,
      RunNetwork.LEASE,
      null,
      false,
      NodeArtifacts.LEASE_NETWORK);

  /** Where the credential volume lands. */
  static final String CLAUDE_HOME = "/claude-home";

  /** Claude Code's config directory inside it, as every workspace and desk has always had it. */
  static final String CLAUDE_CONFIG_DIR_VALUE = CLAUDE_HOME + "/.claude";

  /** Where the work volume lands. */
  static final String WORKSPACE_TARGET = "/workspace";

  /**
   * Where the node's git routing volume lands (qits-3003): {@code gitconfig} there is what the
   * workspace image's {@code /etc/qits-gitconfig} includes ({@link NodeMirrorPlane}).
   */
  static final String NODE_GIT_TARGET = "/run/qits-node";

  /**
   * The command a RELEASE lease runs (qits-3372), as {@code /bin/sh -c <this>}: in {@code
   * /workspace}, stderr joined to stdout so the log reads in order from one stream ({@link
   * eu.wohlben.qits.systemrunner.protocol.DockerOp#LOG_PAGE}), then the step script from the
   * environment with bash where the image has it, else sh — qits-ci-daemon's choice. The script is
   * read from the environment by the shell, never spelled into the argv, and the shell is {@code
   * exec}'d, so the container's exit code is the script's.
   */
  static final String STEP_WRAPPER =
      "cd "
          + WORKSPACE_TARGET
          + " || exit\n"
          + "exec 2>&1\n"
          + "if command -v bash >/dev/null 2>&1; then exec bash -c \"$"
          + SystemRunnerProtocol.RELEASE_STEP
          + "\"; fi\n"
          + "exec sh -c \"$"
          + SystemRunnerProtocol.RELEASE_STEP
          + "\"\n";

  /**
   * The command a RELEASE lease runs when its spec has no {@link SystemRunnerProtocol#RELEASE_STEP}
   * (qits-3601): it holds the container open in {@code /workspace}, and the owner runs each step in
   * it as a command of its own ({@link LeaseExecs}).
   */
  static final String HOLD_WRAPPER = "cd " + WORKSPACE_TARGET + " || exit\nexec tail -f /dev/null\n";

  /**
   * The preparer's command (qits-3601), as {@code /bin/sh -c <this>}: in {@link
   * SystemRunnerProtocol#PREPARER_WORK_DIR}, stderr joined to stdout; its spec's {@link
   * SystemRunnerProtocol#RELEASE_STEP} with bash where the image has it, else sh — or, without
   * one, it holds the container open for commands of the owner's ({@link LeaseExecs}).
   */
  static final String PREPARER_WRAPPER =
      "cd "
          + SystemRunnerProtocol.PREPARER_WORK_DIR
          + " || exit\n"
          + "exec 2>&1\n"
          + "if [ -n \"$"
          + SystemRunnerProtocol.RELEASE_STEP
          + "\" ]; then\n"
          + "  if command -v bash >/dev/null 2>&1; then exec bash -c \"$"
          + SystemRunnerProtocol.RELEASE_STEP
          + "\"; fi\n"
          + "  exec sh -c \"$"
          + SystemRunnerProtocol.RELEASE_STEP
          + "\"\n"
          + "fi\n"
          + "exec tail -f /dev/null\n";

  /** Docker's default network: the one a CI lease runs on. */
  static final String NETWORK = "bridge";

  static final String BUILDKIT_HOST = "BUILDKIT_HOST";
  static final String QITS_CI_BUILDER_SLOTS = "QITS_CI_BUILDER_SLOTS";
  static final String HOME = "HOME";
  static final String CLAUDE_CONFIG_DIR = "CLAUDE_CONFIG_DIR";

  /** The environment keys the policy owns: a spec naming one is refused. */
  static final Set<String> OWNED_ENV =
      Set.of(BUILDKIT_HOST, QITS_CI_BUILDER_SLOTS, HOME, CLAUDE_CONFIG_DIR);

  /** A cache volume a type mounts, and where. */
  enum Cache {
    /** The agent maven cache: {@code …_M2_VOLUME} or {@code qits-system-runner-m2-<id8>}. */
    M2("/caches/m2"),
    /** The agent pnpm store: {@code …_PNPM_VOLUME} or {@code qits-system-runner-pnpm-<id8>}. */
    PNPM("/caches/pnpm"),
    /** CI's git cache: {@code qits-system-runner-ci-git-<id8>}. */
    CI_GIT("/cache/git"),
    /**
     * CI's qits-ci-daemon cache: {@code qits-system-runner-ci-daemon-<id8>}. qits-ci's lease
     * bootstrap caches the per-version daemon binary here instead of fetching it on every lease
     * (qits-1809); the ci-slot image already has a build-owned {@code /caches/ci-daemon} directory.
     */
    CI_DAEMON("/caches/ci-daemon");

    final String target;

    Cache(String target) {
      this.target = target;
    }
  }

  /**
   * The volumes a lease of a type that has them mounts, as the runner named them: the work volume,
   * the credential volume and the agent caches for WORKSPACE, DESK and AGENT, the CI caches for CI.
   * A type never mounts the others' — CI never the credential volume, the agent caches or a work
   * volume, and WORKSPACE, DESK and AGENT never a CI cache — whatever this record carries. {@code
   * nodeGit} (qits-3003) is the node's git routing volume, which WORKSPACE, DESK and AGENT mount at
   * {@value #NODE_GIT_TARGET} and CI never; null mounts nothing there. {@code workKey}
   * (qits-3601) is a RELEASE lease's request, {@code rel-<request>}: its work volume is mounted at
   * {@code /work/<workKey>} too ({@link #workAlias}); null for every other lease.
   */
  record Mounts(
      String workVolume,
      String credential,
      String m2,
      String pnpm,
      String ciGit,
      String ciDaemon,
      String nodeGit,
      String workKey) {

    /** Without a work key. */
    Mounts(
        String workVolume,
        String credential,
        String m2,
        String pnpm,
        String ciGit,
        String ciDaemon,
        String nodeGit) {
      this(workVolume, credential, m2, pnpm, ciGit, ciDaemon, nodeGit, null);
    }

    /** The agent types' volumes alone. */
    Mounts(String workVolume, String credential, String m2, String pnpm) {
      this(workVolume, credential, m2, pnpm, null, null, null, null);
    }

    /** These mounts for the request {@code key}. */
    Mounts withWorkKey(String key) {
      return new Mounts(workVolume, credential, m2, pnpm, ciGit, ciDaemon, nodeGit, key);
    }
  }

  /**
   * Where a RELEASE lease of request {@code workKey} sees its work volume a second time (qits-3601):
   * {@code /work/<workKey>}, the path the preparer sees the same directory at. Git writes absolute
   * paths into a worktree's links, so a worktree the preparer made there works in the request's
   * container only at the same path. Empty for a key that is not {@code rel-<word>}: it never
   * becomes a path.
   */
  static Optional<String> workAlias(String workKey) {
    return workKey != null && LeaseExecs.WORK_KEY.matcher(workKey).matches()
        ? Optional.of(SystemRunnerProtocol.PREPARER_WORK_DIR + "/" + workKey)
        : Optional.empty();
  }

  /**
   * The network a type's lease is created on — the spec's network, the {@code docker create}'s
   * {@code --network}, before any extra one is joined. Its own value, not a flag, so CI can move to
   * a network given at the create without the agent types' cell changing.
   */
  enum RunNetwork {
    /** Docker's default {@code bridge}, {@link #NETWORK}. */
    BRIDGE,
    /** The runner's own lease network ({@link LeaseNetwork}, qits-2269), named by the caller. */
    LEASE
  }

  /**
   * Where a lease of a type gets the node mirror's artifacts addresses (qits-3004, qits-3377): the
   * one cell where CI and RELEASE both put the node's values into the lease's environment, each
   * with the values reached from the networks it runs on.
   */
  enum NodeArtifacts {
    /**
     * The spec's environment as it is. WORKSPACE, DESK and AGENT read {@code
     * /run/qits-node/artifacts.env} themselves.
     */
    SPEC,
    /**
     * The node's values in the environment while they are reached from {@code bridge} and the
     * build network ({@link NodeMirrorPlane#ciArtifacts()}): CI.
     */
    CI_NETWORKS,
    /**
     * The node's values in the environment while they are reached from the lease network ({@link
     * NodeMirrorPlane#leaseArtifacts()}): RELEASE, whose steps get no token for the platform's
     * registries by design and so must read through the node (qits-3377). With them {@link
     * NodeMirrorPlane#NODE_GIT_URL} while the git routing is written ({@link
     * NodeMirrorPlane#leaseGit()}), so the checkout fetches most objects from the node.
     */
    LEASE_NETWORK;

    /** Whether the node's values replace the spec's own in the lease's environment. */
    boolean inEnvironment() {
      return this != SPEC;
    }
  }

  /**
   * The build plane a CI lease joins: its network, the {@code BUILDKIT_HOST} it dials, and the
   * width of the target-wide build gate it is handed as {@code QITS_CI_BUILDER_SLOTS}.
   */
  record Build(String network, String buildkitHost, int builderSlots) {}

  final SlotType type;
  final boolean enabled;
  final boolean credentialHome;
  final boolean workVolume;
  final List<Cache> caches;
  final boolean buildNetwork;
  final boolean injectsBuildkitHost;
  final boolean capDropAll;
  final boolean noNewPrivileges;
  final boolean init;
  final boolean restartUnlessStopped;
  final boolean nodeGit;
  final RunNetwork runNetwork;
  final String workKeyPrefix;
  final boolean step;
  final NodeArtifacts nodeArtifacts;

  SlotPolicy(
      SlotType type,
      boolean enabled,
      boolean credentialHome,
      boolean workVolume,
      List<Cache> caches,
      boolean buildNetwork,
      boolean injectsBuildkitHost,
      boolean capDropAll,
      boolean noNewPrivileges,
      boolean init,
      boolean restartUnlessStopped,
      boolean nodeGit,
      RunNetwork runNetwork,
      String workKeyPrefix,
      boolean step,
      NodeArtifacts nodeArtifacts) {
    this.type = type;
    this.enabled = enabled;
    this.credentialHome = credentialHome;
    this.workVolume = workVolume;
    this.caches = caches;
    this.buildNetwork = buildNetwork;
    this.injectsBuildkitHost = injectsBuildkitHost;
    this.capDropAll = capDropAll;
    this.noNewPrivileges = noNewPrivileges;
    this.init = init;
    this.restartUnlessStopped = restartUnlessStopped;
    this.nodeGit = nodeGit;
    this.runNetwork = runNetwork;
    this.workKeyPrefix = workKeyPrefix;
    this.step = step;
    this.nodeArtifacts = nodeArtifacts;
  }

  /** The policy of {@code entry}: {@link #PREPARER} for a release preparer, else its type's. */
  static SlotPolicy of(LeaseEntry entry) {
    if (gitImageBuild(entry)) {
      return IMAGE_BUILD_GIT;
    }
    return entry.slotType() == SlotType.RELEASE && entry.preparer() ? PREPARER : of(entry.slotType());
  }

  /**
   * Whether {@code entry} is an image build from the git host (qits-3952): an IMAGE_BUILD entry
   * that names a repository. qits-system names one only on such a lease, and then no work key.
   */
  static boolean gitImageBuild(LeaseEntry entry) {
    return entry.slotType() == SlotType.IMAGE_BUILD && entry.repository() != null;
  }

  /** Whether this is the release preparer's policy (qits-3601). */
  boolean preparer() {
    return this == PREPARER;
  }

  /**
   * What of the node git mirror's state volume a lease under this policy sees, read-only, at
   * {@link SystemRunnerProtocol#NODE_GIT_DIR} (qits-3545). Decided at create and never part of the
   * spec hash or mounts label: a lease keeps what it was created with.
   */
  enum NodeGitObjects {
    /** Nothing of it. */
    NONE,
    /**
     * The object store of the entry's {@code repository} alone, when the mirror holds it: a
     * request's own RELEASE lease, which runs repository code.
     */
    REPOSITORY,
    /** The whole volume: the preparer, which runs the platform's code for every request. */
    WHOLE
  }

  /** This policy's {@link NodeGitObjects} cell: RELEASE one repository, PREPARER the whole mirror. */
  NodeGitObjects nodeGitObjects() {
    return switch (this) {
      case RELEASE -> NodeGitObjects.REPOSITORY;
      case PREPARER -> NodeGitObjects.WHOLE;
      default -> NodeGitObjects.NONE;
    };
  }

  /** The policy of {@code type}. */
  static SlotPolicy of(SlotType type) {
    return switch (type) {
      case CI -> CI;
      case WORKSPACE -> WORKSPACE;
      case DESK -> DESK;
      case AGENT -> AGENT;
      case RELEASE -> RELEASE;
      case IMAGE_BUILD -> IMAGE_BUILD;
    };
  }

  /** {@code --restart unless-stopped} or none: the driver's lifecycle for this type. */
  LifecyclePolicy lifecycle() {
    return restartUnlessStopped ? LifecyclePolicy.explicitLifetime() : LifecyclePolicy.ephemeral(null);
  }

  /**
   * Why a RUNNING {@code entry} may not run under this policy, as the {@code FAILED} detail; empty
   * when it may. In this order: a type this runner version does not run, an image outside the
   * type's prefix, no user or root, a policy-owned environment key, a missing or misshapen work
   * key. A RELEASE spec without a step script is no longer refused (qits-3601): it is a lease the
   * owner runs commands in. Legacy adoption's names are {@link LegacyAdoption}'s.
   */
  Optional<String> refusal(LeaseEntry entry, SlotImages images) {
    if (!enabled) {
      return Optional.of(SystemRunnerProtocol.CI_NOT_ENABLED);
    }
    LeaseSpec spec = entry.spec();
    String prefix = images.of(type);
    if (prefix == null || prefix.isBlank()) {
      return Optional.of("no " + type + " image is pinned for this target yet");
    }
    if (!spec.image().startsWith(prefix)
        || ((step || type == SlotType.IMAGE_BUILD) && !underDirectory(spec.image(), prefix))) {
      return Optional.of(
          "image " + spec.image() + " is not a " + type + " image (" + prefix + "…)");
    }
    if (type == SlotType.IMAGE_BUILD) {
      if (entry.imageBuild() == null) {
        return Optional.of("an IMAGE_BUILD lease must declare imageBuild");
      }
      if (spec.env().containsKey(SystemRunnerProtocol.RELEASE_STEP)) {
        return Optional.of(
            "an IMAGE_BUILD lease may not set " + SystemRunnerProtocol.RELEASE_STEP);
      }
      if (this == IMAGE_BUILD_GIT) {
        Optional<String> git = gitRefusal(entry);
        if (git.isPresent()) {
          return git;
        }
      }
    }
    String user = spec.user();
    if (user == null || user.isBlank()) {
      return Optional.of("a " + type + " lease must name its user");
    }
    if (root(user)) {
      return Optional.of("a " + type + " lease may not run as user " + user);
    }
    for (String key : spec.env().keySet()) {
      if (OWNED_ENV.contains(key)) {
        return Optional.of("spec env " + key + " is set by the " + type + " slot policy");
      }
    }
    if (workVolume) {
      String key = entry.workVolume();
      if (key == null
          || !key.startsWith(workKeyPrefix)
          || !TargetNames.ID.matcher(key).matches()) {
        return Optional.of(
            "a " + type + " lease needs a work key " + workKeyPrefix + "<id>, not " + key);
      }
    }
    String builder = spec.env().get(SystemRunnerProtocol.RELEASE_IMAGE_BUILDER);
    if (builder != null) {
      if (this != RELEASE) {
        return Optional.of(
            SystemRunnerProtocol.RELEASE_IMAGE_BUILDER
                + " is a RELEASE request lease's alone, not a "
                + (preparer() ? "release preparer's" : type + " lease's"));
      }
      if (!spec.user().matches("[1-9][0-9]*")) {
        return Optional.of(
            "a RELEASE lease with its own image builder runs as a numeric uid that is not 0, not "
                + spec.user());
      }
      if (!SystemRunnerProtocol.IMAGE_BUILDER_ROOTLESS.equals(builder)) {
        return Optional.of(
            SystemRunnerProtocol.RELEASE_IMAGE_BUILDER
                + " takes only "
                + SystemRunnerProtocol.IMAGE_BUILDER_ROOTLESS
                + ", not "
                + builder);
      }
    }
    if (spec.mountPolicy() != null) {
      if (preparer()) {
        return Optional.of(
            "the release preparer writes every request's git store: it takes no mount policy "
                + spec.mountPolicy());
      }
      if (this != RELEASE) {
        return Optional.of(
            "mount policy " + spec.mountPolicy() + " is a RELEASE request lease's alone, not a "
                + type + " lease's");
      }
      if (workAlias(entry.workVolume()).isEmpty()) {
        return Optional.of(
            "mount policy " + spec.mountPolicy() + " needs a release work key, not "
                + entry.workVolume());
      }
    }
    return Optional.empty();
  }

  /**
   * Whether a lease of {@code entry} under this policy mounts its request's git store read-only
   * (qits-3510): a RELEASE request lease whose spec says {@link MountPolicy#GIT_READ_ONLY}. Only
   * for an entry {@link #refusal} passed.
   */
  boolean gitReadOnly(LeaseEntry entry) {
    return this == RELEASE
        && entry.spec() != null
        && entry.spec().mountPolicy() == MountPolicy.GIT_READ_ONLY;
  }

  /**
   * Whether a lease of {@code spec} under this policy builds its images itself (qits-3959): a
   * RELEASE request lease whose spec says {@link SystemRunnerProtocol#RELEASE_IMAGE_BUILDER} {@link
   * SystemRunnerProtocol#IMAGE_BUILDER_ROOTLESS}. Its container may make user namespaces (the
   * driver's {@link UserNamespaces}: a numeric uid and its gid, SETGID and SETUID back in the
   * bounding set, docker's default seccomp profile plus what runc needs in one; {@link
   * UserNamespaceProfile}, apparmor=unconfined on an AppArmor host) and runs without
   * no-new-privileges, which would make newuidmap's file capabilities do
   * nothing; every other cell stays RELEASE's. Decided by the spec, so in its hash.
   */
  boolean imageBuilder(LeaseSpec spec) {
    return this == RELEASE
        && spec != null
        && SystemRunnerProtocol.IMAGE_BUILDER_ROOTLESS.equals(
            spec.env().get(SystemRunnerProtocol.RELEASE_IMAGE_BUILDER));
  }


  /**
   * The read-only views of a request's git volume (qits-3510): over its work volume at {@code
   * /workspace/git}, and at {@code /work/<work key>/git} over the alias ({@link #workAlias}). Docker
   * mounts a deeper target after a shallower one, so each lies over the read-write work volume.
   *
   * @throws IllegalArgumentException for a key that is not a release work key
   */
  static List<VolumeView> gitViews(String gitVolume, String workKey) {
    String alias =
        workAlias(workKey)
            .orElseThrow(() -> new IllegalArgumentException("not a release work key: " + workKey));
    return List.of(
        VolumeView.readOnly(gitVolume, WORKSPACE_TARGET + "/" + ReleaseWork.GIT),
        VolumeView.readOnly(gitVolume, alias + "/" + ReleaseWork.GIT));
  }

  /**
   * {@link #containerSpec(String, LeaseSpec, Mounts, Build, String, Map)} for a type without a
   * build plane.
   */
  ContainerSpec containerSpec(String name, LeaseSpec spec, Mounts mounts, String leaseNetwork) {
    return containerSpec(name, spec, mounts, null, leaseNetwork);
  }

  /**
   * The driver's spec of a lease container under this policy. Only for an entry {@link #refusal}
   * passed. A RELEASE spec without a step script is held open ({@link #HOLD_WRAPPER}, qits-3601).
   * The spec's network is {@link #runNetwork}'s — the lease network for WORKSPACE, DESK and
   * AGENT (qits-2269), {@code bridge} for CI — the {@code docker create}'s {@code --network}, with
   * no extra network and no resolver: a CI lease's build network is {@link #networks}' and joined
   * by the runner's own connect ({@link BuildPlane#connect}) between the create and the start
   * (qits-2270), and {@code qits-private} with qits-dns's VIP as first resolver is {@link
   * PlatformDns}'s, added to this spec just before the create where the node's daemon has the
   * overlay (qits-2062, qits-3261).
   *
   * @param leaseNetwork {@link LeaseNetwork#name()}; may be null for a type that does not run on it
   * @throws IllegalStateException for a policy this runner version does not run, a CI lease
   *     without its build plane, or a type on the lease network without its name
   */
  ContainerSpec containerSpec(
      String name, LeaseSpec spec, Mounts mounts, Build build, String leaseNetwork) {
    return containerSpec(name, spec, mounts, build, leaseNetwork, Map.of());
  }

  /**
   * {@link #containerSpec(String, LeaseSpec, Mounts, Build, String)}, with the node mirror's
   * artifacts values (qits-3004) in place of the spec's own for a type whose {@link
   * #nodeArtifacts} puts them in the environment (CI, and RELEASE since qits-3377) — only a key the
   * spec sets, so a spec that names no {@code QITS_NPM_PROXY_URL} still names none. When the
   * node's {@code GOPROXY} replaces the spec's, the lease also gets {@link
   * NodeMirrorPlane#CI_GOPROXY} with the same value (qits-3308): the Go origin checks of qits-ci
   * and qits-release accept a plain {@code http} entry only when it is one of that variable's, so
   * only the runner may set it, and a spec's own is dropped on both types. {@link
   * NodeMirrorPlane#NODE_GIT_URL} is added, not replaced, when the values carry it (RELEASE while
   * the git routing is written, qits-3377), and a spec's own is dropped on CI and RELEASE.
   * WORKSPACE, DESK and AGENT ignore the node's values: they read {@code /run/qits-node/*}
   * themselves, so their environment stays the spec's. Never part of the spec-hash or mounts label, like {@link
   * PlatformDns}'s additions: a running lease keeps the URLs it was created with.
   *
   * @param nodeArtifacts the node's values by plain variable name, as reached from the networks of
   *     this type ({@link NodeArtifacts}); empty passes the spec through
   */
  ContainerSpec containerSpec(
      String name,
      LeaseSpec spec,
      Mounts mounts,
      Build build,
      String leaseNetwork,
      Map<String, String> nodeArtifacts) {
    return containerSpec(name, spec, mounts, build, leaseNetwork, nodeArtifacts, Map.of());
  }

  /**
   * {@link #containerSpec(String, LeaseSpec, Mounts, Build, String, Map)}, with the variables that
   * name what the lease sees of the node git mirror (qits-3545, {@link NodeGitObjectsView}) added
   * last. On a type whose {@link #nodeGitObjects} is not {@code NONE}, a spec's own {@link
   * SystemRunnerProtocol#NODE_GIT_OBJECTS} and {@link SystemRunnerProtocol#NODE_GIT_MIRROR} are
   * dropped: only the runner says where the mirror is. The views themselves are not a spec
   * component; the launcher passes them to the create beside it.
   *
   * @param nodeGitEnv the runner's variables for the mirror's objects; empty adds none
   */
  ContainerSpec containerSpec(
      String name,
      LeaseSpec spec,
      Mounts mounts,
      Build build,
      String leaseNetwork,
      Map<String, String> nodeArtifacts,
      Map<String, String> nodeGitEnv) {
    return containerSpec(name, spec, mounts, build, leaseNetwork, nodeArtifacts, nodeGitEnv, null);
  }

  ContainerSpec containerSpec(
      String name,
      LeaseSpec spec,
      Mounts mounts,
      Build build,
      String leaseNetwork,
      Map<String, String> nodeArtifacts,
      Map<String, String> nodeGitEnv,
      ImageBuild imageBuild) {
    return containerSpec(
        name, spec, mounts, build, leaseNetwork, nodeArtifacts, nodeGitEnv, imageBuild, null);
  }

  /**
   * The same, with the node's buildkitd registry tables for a lease that builds its own images
   * (qits-3959, {@link #imageBuilder}): {@code builderRegistries} — {@link
   * BuildPlane#registryToml()} of the plane the shared builder runs under now — is added as {@link
   * SystemRunnerProtocol#RELEASE_BUILDKIT_REGISTRY_CONFIG}, base64 of the TOML so the value is one
   * line. Only the runner says it: a spec's own is dropped on such a lease, and nothing is added for
   * any other lease, nor for null or empty tables. Decided at the create and never hashed, as
   * {@code nodeArtifacts} is: a running lease keeps the registries it was created with.
   */
  ContainerSpec containerSpec(
      String name,
      LeaseSpec spec,
      Mounts mounts,
      Build build,
      String leaseNetwork,
      Map<String, String> nodeArtifacts,
      Map<String, String> nodeGitEnv,
      ImageBuild imageBuild,
      String builderRegistries) {
    if (!enabled) {
      throw new IllegalStateException(SystemRunnerProtocol.CI_NOT_ENABLED);
    }
    if (injectsBuildkitHost && (build == null || build.buildkitHost() == null)) {
      throw new IllegalStateException("a " + type + " lease needs its build plane");
    }
    if (type == SlotType.IMAGE_BUILD && imageBuild == null) {
      throw new IllegalStateException("an IMAGE_BUILD lease needs its imageBuild");
    }
    ContainerSpec.Builder b =
        ContainerSpec.builder(spec.image())
            .name(name)
            .network(runNetwork(leaseNetwork))
            .user(spec.user())
            .init(init)
            .pullPolicy(ContainerSpec.PullPolicy.MISSING)
            .security(
                new ContainerSpec.SecurityPosture(
                    capDropAll,
                    noNewPrivileges && !imageBuilder(spec),
                    spec.limits().memory(),
                    spec.limits().memorySwap(),
                    spec.limits().pidsLimit(),
                    spec.limits().cpus(),
                    spec.limits().oomScoreAdj()));
    boolean nodeValues = this.nodeArtifacts.inEnvironment();
    boolean ownBuilder = imageBuilder(spec);
    spec.env()
        .forEach(
            (key, value) -> {
              if (nodeValues
                  && (NodeMirrorPlane.CI_GOPROXY.equals(key)
                      || NodeMirrorPlane.NODE_GIT_URL.equals(key))) {
                return;
              }
              if (nodeGitObjects() != NodeGitObjects.NONE
                  && (SystemRunnerProtocol.NODE_GIT_OBJECTS.equals(key)
                      || SystemRunnerProtocol.NODE_GIT_MIRROR.equals(key))) {
                return;
              }
              if (ownBuilder
                  && SystemRunnerProtocol.RELEASE_BUILDKIT_REGISTRY_CONFIG.equals(key)) {
                return;
              }
              b.env(
                  key,
                  nodeValues && nodeArtifacts.containsKey(key) ? nodeArtifacts.get(key) : value);
            });
    if (nodeValues && spec.env().containsKey("GOPROXY") && nodeArtifacts.containsKey("GOPROXY")) {
      b.env(NodeMirrorPlane.CI_GOPROXY, nodeArtifacts.get("GOPROXY"));
    }
    if (nodeValues && nodeArtifacts.containsKey(NodeMirrorPlane.NODE_GIT_URL)) {
      // qits-3377: not a spec key replaced but one the runner adds, only while the git routing is
      // written; NodeMirrorPlane#artifactsFor puts it in RELEASE's values alone.
      b.env(NodeMirrorPlane.NODE_GIT_URL, nodeArtifacts.get(NodeMirrorPlane.NODE_GIT_URL));
    }
    if (nodeGitObjects() != NodeGitObjects.NONE) {
      // qits-3545: only the runner's, in a fixed order
      for (String key :
          List.of(SystemRunnerProtocol.NODE_GIT_OBJECTS, SystemRunnerProtocol.NODE_GIT_MIRROR)) {
        if (nodeGitEnv.containsKey(key)) {
          b.env(key, nodeGitEnv.get(key));
        }
      }
    }
    if (ownBuilder && builderRegistries != null && !builderRegistries.isEmpty()) {
      // qits-3959: the shared builder's registry tables, for the request's rootless buildkitd
      b.env(
          SystemRunnerProtocol.RELEASE_BUILDKIT_REGISTRY_CONFIG,
          Base64.getEncoder().encodeToString(builderRegistries.getBytes(StandardCharsets.UTF_8)));
    }
    if (credentialHome) {
      b.env(CLAUDE_CONFIG_DIR, CLAUDE_CONFIG_DIR_VALUE);
    }
    if (injectsBuildkitHost) {
      b.env(BUILDKIT_HOST, build.buildkitHost());
      b.env(QITS_CI_BUILDER_SLOTS, String.valueOf(build.builderSlots()));
    }
    if (workVolume) {
      b.mount(mounts.workVolume(), WORKSPACE_TARGET);
      if (step || type == SlotType.IMAGE_BUILD) {
        workAlias(mounts.workKey()).ifPresent(alias -> b.mount(mounts.workVolume(), alias));
      }
    }
    if (step) {
      // qits-3601: without a step script the container is held open for the owner's commands
      String script = spec.env().get(SystemRunnerProtocol.RELEASE_STEP);
      b.entrypoint("/bin/sh")
          .args("-c", script == null || script.isBlank() ? HOLD_WRAPPER : STEP_WRAPPER);
    }
    if (type == SlotType.IMAGE_BUILD) {
      b.entrypoint("/bin/sh")
          .args("-c", imageBuildWrapper(imageBuild, nodeArtifacts, this == IMAGE_BUILD_GIT));
    }
    if (preparer()) {
      b.mount(mounts.workVolume(), SystemRunnerProtocol.PREPARER_WORK_DIR);
      b.entrypoint("/bin/sh").args("-c", PREPARER_WRAPPER);
    }
    if (credentialHome) {
      // The node's, not this lease's: the driver keeps the two apart for what a removal reads.
      b.shared(mounts.credential(), CLAUDE_HOME);
    }
    for (Cache cache : caches) {
      String volume =
          switch (cache) {
            case M2 -> mounts.m2();
            case PNPM -> mounts.pnpm();
            case CI_GIT -> mounts.ciGit();
            case CI_DAEMON -> mounts.ciDaemon();
          };
      if (volume != null) {
        b.shared(volume, cache.target);
      }
    }
    if (nodeGit && mounts.nodeGit() != null) {
      // qits-3003: the node's git routing. The driver's ContainerSpec has no read-only mount; the
      // volume's root and its one file are root's (0755, 0644) and a lease never runs as root, so
      // the lease's user reads it and cannot write it.
      b.shared(mounts.nodeGit(), NODE_GIT_TARGET);
    }
    return b.build();
  }

  /**
   * Whether a lease of this type mounts the credential volume or an agent cache — the node volumes
   * an operator may name externally. CI mounts none of them.
   */
  boolean agentVolumes() {
    return credentialHome || caches.contains(Cache.M2) || caches.contains(Cache.PNPM);
  }

  /**
   * The network a lease of this type is created on: {@code leaseNetwork} for
   * WORKSPACE, DESK and AGENT, {@code bridge} for CI.
   *
   * @throws IllegalStateException for a type on the lease network when it is not named
   */
  String runNetwork(String leaseNetwork) {
    return switch (runNetwork) {
      case BRIDGE -> NETWORK;
      case LEASE -> {
        if (leaseNetwork == null || leaseNetwork.isBlank()) {
          throw new IllegalStateException("a " + type + " lease needs its lease network");
        }
        yield leaseNetwork;
      }
    };
  }

  /**
   * Whether this type runs on the lease network: a lease of it found elsewhere — a container from
   * before qits-2269, on {@code bridge} — is reported stale until the owner refreshes it.
   */
  boolean onLeaseNetwork() {
    return runNetwork == RunNetwork.LEASE;
  }

  /**
   * The networks this policy puts a lease of this type on: the create's ({@link #runNetwork}, the
   * spec's at {@code docker create}) and for CI the build network joined before the start. {@code qits-private},
   * where the node has the overlay, is {@link PlatformDns}'s and not listed here.
   */
  List<String> networks(Build build, String leaseNetwork) {
    String run = runNetwork(leaseNetwork);
    if (!buildNetwork) {
      return List.of(run);
    }
    if (build == null || build.network() == null) {
      throw new IllegalStateException("a " + type + " lease needs its build plane");
    }
    return List.of(run, build.network());
  }

  /**
   * Whether {@code image} is in the repository directory {@code prefix}, or is that repository
   * itself: the next character after it is {@code /}, {@code :} or {@code @}. So {@code
   * qits/build-images} admits {@code qits/build-images/ci-slot:1} and not {@code
   * qits/build-images-other:1}.
   */
  static boolean underDirectory(String image, String prefix) {
    if (prefix.endsWith("/")) {
      return image.length() > prefix.length();
    }
    if (image.length() <= prefix.length()) {
      return false;
    }
    char next = image.charAt(prefix.length());
    return next == '/' || next == ':' || next == '@';
  }

  /**
   * The fixed platform script an {@link #IMAGE_BUILD} container runs (qits-3379): invokes {@code
   * buildctl} against {@link BuildPlane} using only validated {@link ImageBuild} fields and the
   * runner's node-mirror artifact URLs. Any push credential arrives in {@link
   * SystemRunnerProtocol#IMAGE_BUILD_REGISTRY_AUTH}, is written to a private temporary {@code
   * DOCKER_CONFIG/config.json} for BuildKit's client auth session alone, and is unset before {@code
   * buildctl} starts — never passed as a {@code --secret} into any Dockerfile {@code RUN} step.
   *
   * <p>qits-3883: {@link ImageBuild#tags()} are pushed by the same build as extra names of the one
   * image ({@code type=image,"name=a,b",push=true}); {@link ImageBuild#cacheFrom()} adds a registry
   * {@code --import-cache} (an unresolvable ref is a BuildKit warning, never a failure) and {@link
   * ImageBuild#cacheInline()} an inline {@code --export-cache}. An explicit build arg, even an
   * empty one, suppresses the node-mirror value for the same key.
   */
  static String imageBuildWrapper(ImageBuild b, Map<String, String> nodeArtifacts) {
    return imageBuildWrapper(b, nodeArtifacts, false);
  }

  /**
   * {@link #imageBuildWrapper(ImageBuild, Map)}, from the git host when {@code git} (qits-3952,
   * {@link #IMAGE_BUILD_GIT}): the wrapper fetches the one commit {@link
   * SystemRunnerProtocol#IMAGE_BUILD_GIT_SHA} of {@link SystemRunnerProtocol#IMAGE_BUILD_GIT_URL}
   * into a new repository in the container's {@code /tmp}, checks it out, removes {@code .git} and
   * builds there with the same context, Dockerfile, args, cache and output a worktree build has.
   * The token answers git for the address's host alone and is unset before {@code buildctl}.
   */
  static String imageBuildWrapper(ImageBuild b, Map<String, String> nodeArtifacts, boolean git) {
    String context = b.context() == null ? "." : b.context();
    String dockerfile = b.dockerfile() == null ? "Dockerfile" : b.dockerfile();
    StringBuilder s = new StringBuilder();
    s.append("set -eu\n");
    s.append("exec 2>&1\n");
    if (git) {
      s.append(GIT_CONTEXT);
    } else {
      String workdir =
          b.worktree() == null ? WORKSPACE_TARGET : WORKSPACE_TARGET + "/" + b.worktree();
      s.append("_src=''\n");
      s.append("cd ").append(shellQuote(workdir)).append(" || exit 1\n");
    }
    s.append("_cfg=''\n");
    s.append("_meta=$(mktemp /tmp/qits-build-meta.XXXXXX)\n");
    s.append("trap 'rm -rf -- \"$_cfg\" \"$_meta\" ${_src:+\"$_src\"}' EXIT\n");
    s.append("if [ -n \"${")
        .append(SystemRunnerProtocol.IMAGE_BUILD_REGISTRY_AUTH)
        .append(":-}\" ]; then\n");
    s.append("  _cfg=$(mktemp -d /tmp/qits-docker-cfg.XXXXXX)\n");
    s.append("  ( umask 077; printf '%s' \"$")
        .append(SystemRunnerProtocol.IMAGE_BUILD_REGISTRY_AUTH)
        .append("\" > \"$_cfg/config.json\" )\n");
    s.append("  export DOCKER_CONFIG=\"$_cfg\"\n");
    s.append("fi\n");
    s.append("unset ").append(SystemRunnerProtocol.IMAGE_BUILD_REGISTRY_AUTH).append('\n');
    if (b.dockerfileDir() != null) {
      s.append("_df_dir=").append(shellQuote(b.dockerfileDir())).append('\n');
    } else {
      s.append("if [ -f ").append(shellQuote(dockerfile)).append(" ]; then\n");
      s.append("  _df_dir=.\n");
      s.append("else\n");
      s.append("  _df_dir=docker\n");
      s.append("fi\n");
    }
    if (b.outputDir() != null) {
      s.append("mkdir -p -- ").append(shellQuote(b.outputDir())).append('\n');
    }
    s.append("buildctl build --frontend dockerfile.v0");
    s.append(" --local context=").append(shellQuote(context));
    s.append(" --local dockerfile=\"$_df_dir\"");
    s.append(" --opt filename=").append(shellQuote(dockerfile));
    if (b.target() != null) {
      s.append(" --opt target=").append(shellQuote(b.target()));
    }
    for (String key :
        List.of(
            "QITS_MAVEN_REPOSITORY_URL",
            "QITS_MAVEN_CENTRAL_URL",
            "QITS_NPM_REGISTRY_URL",
            "QITS_NPM_PROXY_URL",
            "GOPROXY")) {
      if (nodeArtifacts != null
          && nodeArtifacts.containsKey(key)
          && !b.buildArgs().containsKey(key)) {
        s.append(" --opt ").append(shellQuote("build-arg:" + key + "=" + nodeArtifacts.get(key)));
      }
    }
    if (nodeArtifacts != null
        && nodeArtifacts.containsKey("QITS_NPM_PROXY_URL")
        && !b.buildArgs().containsKey("QITS_NPM_REPLACE_REGISTRY_HOST")) {
      s.append(" --opt ").append(shellQuote("build-arg:QITS_NPM_REPLACE_REGISTRY_HOST=always"));
    }
    for (Map.Entry<String, String> arg : b.buildArgs().entrySet()) {
      s.append(" --opt ")
          .append(shellQuote("build-arg:" + arg.getKey() + "=" + arg.getValue()));
    }
    if (b.push()) {
      String names = b.image();
      if (b.tags().isEmpty()) {
        s.append(" --output ").append(shellQuote("type=image,name=" + names + ",push=true"));
      } else {
        // buildctl parses --output as CSV: a comma-separated name list must be one quoted field.
        names = names + "," + String.join(",", b.tags());
        s.append(" --output ")
            .append(shellQuote("type=image,\"name=" + names + "\",push=true"));
      }
    } else if (b.outputDir() != null) {
      s.append(" --output ").append(shellQuote("type=local,dest=" + b.outputDir()));
    }
    if (b.cacheFrom() != null) {
      s.append(" --import-cache ").append(shellQuote("type=registry,ref=" + b.cacheFrom()));
    }
    if (b.cacheInline()) {
      s.append(" --export-cache ").append(shellQuote("type=inline"));
    }
    s.append(" --metadata-file \"$_meta\"\n");
    s.append("if [ -s \"$_meta\" ]; then\n");
    s.append(
        "  _digest=$(sed -n 's/.*\"containerimage\\.digest\"[[:space:]]*:[[:space:]]*\"\\([^\"]*\\)\".*/\\1/p' \"$_meta\" | head -n 1)\n");
    s.append("  if [ -n \"$_digest\" ]; then\n");
    s.append("    printf '%s%s\\n' ")
        .append(shellQuote(SystemRunnerProtocol.IMAGE_DIGEST_PREFIX))
        .append(" \"$_digest\"\n");
    s.append("  fi\n");
    s.append("fi\n");
    return s.toString();
  }

  /**
   * The start of a git-context build's wrapper (qits-3952): checks the address and the commit,
   * fetches that commit alone (depth 1, three tries) with the token as git's credential for the
   * address's host only, checks it out in a new directory in {@code /tmp}, removes {@code .git}
   * and changes into it. A wrong address or commit exits 2; a fetch that fails, 1.
   */
  static final String GIT_CONTEXT =
      "_url=${"
          + SystemRunnerProtocol.IMAGE_BUILD_GIT_URL
          + ":-}\n"
          + "_sha=${"
          + SystemRunnerProtocol.IMAGE_BUILD_GIT_SHA
          + ":-}\n"
          + "case \"$_url\" in\n"
          + "  https://?*) ;;\n"
          + "  *) echo 'qits-system-runner: the image build names no https git address' >&2; exit 2 ;;\n"
          + "esac\n"
          + "case \"${_url#https://}\" in\n"
          + "  *[!A-Za-z0-9._~:/%-]* | *//* | */./* | */../* | */. | */..)\n"
          + "    echo 'qits-system-runner: the image build git address holds what a git address never holds' >&2; exit 2 ;;\n"
          + "esac\n"
          + "case \"$_sha\" in\n"
          + "  *[!0-9a-f]* | '') echo 'qits-system-runner: the image build names no commit id' >&2; exit 2 ;;\n"
          + "esac\n"
          + "[ \"${#_sha}\" -eq 40 ] || { echo 'qits-system-runner: the image build names no commit id' >&2; exit 2; }\n"
          + "_host=${_url#https://}\n"
          + "_host=${_host%%/*}\n"
          + "_src=$(mktemp -d /tmp/qits-build-src.XXXXXX)\n"
          + "trap 'rm -rf -- \"$_src\"' EXIT\n"
          + "export GIT_CONFIG_NOSYSTEM=1 GIT_CONFIG_GLOBAL=/dev/null GIT_TERMINAL_PROMPT=0\n"
          + "_git() {\n"
          + "  git -c credential.helper= -c safe.directory='*' -c advice.detachedHead=false \\\n"
          + "    -c \"credential.https://$_host.helper=!f() { [ \\\"\\$1\\\" = get ] || return 0; echo username=qits-image-build;"
          + " echo \\\"password=\\$"
          + SystemRunnerProtocol.IMAGE_BUILD_GIT_TOKEN
          + "\\\"; }; f\" \"$@\"\n"
          + "}\n"
          + "echo \"qits-system-runner: building $_sha of ${_url#https://*/}\"\n"
          + "_git init --quiet --template= -- \"$_src\"\n"
          + "_n=0\n"
          + "until _git -C \"$_src\" fetch --quiet --depth 1 --no-tags -- \"$_url\" \"+$_sha:refs/qits/build\"; do\n"
          + "  _n=$((_n + 1))\n"
          + "  [ \"$_n\" -lt 3 ] || { echo \"qits-system-runner: the git host did not serve $_sha\" >&2; exit 1; }\n"
          + "  sleep 5\n"
          + "done\n"
          + "unset "
          + SystemRunnerProtocol.IMAGE_BUILD_GIT_TOKEN
          + "\n"
          + "_git -C \"$_src\" checkout --quiet --detach \"$_sha\"\n"
          + "[ \"$(_git -C \"$_src\" rev-parse HEAD)\" = \"$_sha\" ] || { echo \"qits-system-runner: the checkout is not at $_sha\" >&2; exit 1; }\n"
          + "rm -rf -- \"$_src/.git\"\n"
          + "cd \"$_src\"\n";

  /**
   * Why an {@link #IMAGE_BUILD_GIT} entry may not run (qits-3952); empty when it may. Its build
   * names no worktree and no output directory (there is no volume to hold either), and its spec the
   * git address, a 40-digit commit and the token.
   */
  static Optional<String> gitRefusal(LeaseEntry entry) {
    ImageBuild b = entry.imageBuild();
    if (b != null && b.worktree() != null) {
      return Optional.of("an image build from the git host names no worktree");
    }
    if (b != null && b.outputDir() != null) {
      return Optional.of("an image build from the git host exports nothing: it has no volume");
    }
    Map<String, String> env = entry.spec().env();
    String url = env.get(SystemRunnerProtocol.IMAGE_BUILD_GIT_URL);
    if (url == null || !GIT_URL.matcher(url).matches() || url.indexOf("//", "https://".length()) >= 0
        || url.contains("/./")
        || url.contains("/../")
        || url.endsWith("/.")
        || url.endsWith("/..")) {
      return Optional.of(
          "an image build from the git host needs an https address in "
              + SystemRunnerProtocol.IMAGE_BUILD_GIT_URL);
    }
    String sha = env.get(SystemRunnerProtocol.IMAGE_BUILD_GIT_SHA);
    if (sha == null || !GIT_SHA.matcher(sha).matches()) {
      return Optional.of(
          "an image build from the git host needs a commit id in "
              + SystemRunnerProtocol.IMAGE_BUILD_GIT_SHA);
    }
    String token = env.get(SystemRunnerProtocol.IMAGE_BUILD_GIT_TOKEN);
    if (token == null || token.isBlank()) {
      return Optional.of(
          "an image build from the git host needs a token in "
              + SystemRunnerProtocol.IMAGE_BUILD_GIT_TOKEN);
    }
    return Optional.empty();
  }

  private static final java.util.regex.Pattern GIT_URL =
      java.util.regex.Pattern.compile("https://[A-Za-z0-9.-]+(:[0-9]{1,5})?/[A-Za-z0-9._~/%-]+");
  private static final java.util.regex.Pattern GIT_SHA =
      java.util.regex.Pattern.compile("[0-9a-f]{40}");

  private static String shellQuote(String value) {
    return "'" + value.replace("'", "'\\''") + "'";
  }

  /** {@code 0}, {@code root}, or either with a group: the one user no lease may be. */
  static boolean root(String user) {
    String uid = user.strip();
    int colon = uid.indexOf(':');
    if (colon >= 0) {
      uid = uid.substring(0, colon);
    }
    uid = uid.toLowerCase(Locale.ROOT);
    return uid.equals("root") || uid.matches("0+");
  }
}
