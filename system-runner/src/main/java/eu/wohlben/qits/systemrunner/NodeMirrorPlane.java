package eu.wohlben.qits.systemrunner;

import eu.wohlben.qits.containers.driver.docker.DockerArgv;
import eu.wohlben.qits.containers.driver.docker.HostRunArgv;
import eu.wohlben.qits.containers.driver.docker.SwarmArgv;
import eu.wohlben.qits.containers.driver.spec.ContainerSpec;
import eu.wohlben.qits.containers.driver.spec.HostRunSpec;
import eu.wohlben.qits.containers.driver.spec.LabelNamespace;
import eu.wohlben.qits.containers.driver.spec.LifecyclePolicy;
import eu.wohlben.qits.containers.driver.spec.VolumeSpec;
import eu.wohlben.qits.runner.toolkit.RunnerDocker;
import eu.wohlben.qits.runner.toolkit.RunnerIdentity;
import eu.wohlben.qits.runner.toolkit.SelfContainer;
import eu.wohlben.qits.runner.toolkit.TeardownItem;
import eu.wohlben.qits.systemrunner.protocol.NodeMirror;
import eu.wohlben.qits.systemrunner.protocol.NodeMirrorResets;
import io.vertx.core.json.JsonObject;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.jboss.logging.Logger;

/**
 * The node mirror — its git part (qits-3003), its artifacts part (qits-3004) and its image part
 * (qits-3005) — and the routing files that point the node's leases at it.
 *
 * <p><b>The mirror</b> is one container the {@code Ack}'s {@code nodeMirror} asks for while either
 * option is on, modelled on {@link BuildPlane}'s builder:
 *
 * <ul>
 *   <li>container {@code qits-system-runner-mirror-<id8>}, {@code --restart unless-stopped}, under
 *       {@value #MEMORY_BYTES} bytes of memory, its image the {@code Ack}'s;
 *   <li>{@code --network host}, listening only on the lease network's gateway address ({@code
 *       QITS_MIRROR_NODE_BIND_ADDRESS}, read from {@code docker network inspect}) at port {@value
 *       #PORT}. Not on the lease network itself: that bridge has {@code enable_icc=false}
 *       (qits-2269), which drops traffic between two containers on it, while a container reaching
 *       its own bridge's gateway is traffic to the host. So no alias and no {@code --dns}: the
 *       mirror resolves with the host's resolver, and nothing off the node can reach it unless the
 *       node routes to that bridge;
 *   <li>its environment: the client always; git's addresses and data directory while git is on
 *       (the mirror requires them only then); while artifacts is on {@code QITS_MIRROR_NODE_GIT},
 *       {@code QITS_MIRROR_NODE_ARTIFACTS=true}, the registry and mirror bases and the artifacts
 *       directory. A git-only mirror's environment is exactly the one before qits-3004 — the
 *       mirror's defaults say git on, artifacts off — so its stamp holds across the upgrade;
 *   <li>state volume {@code qits-system-runner-mirror-state-<id8>} at {@value #DATA_DIR} while git
 *       is on, artifacts volume {@code qits-system-runner-mirror-artifacts-<id8>} at {@value
 *       #ARTIFACTS_DIR} while artifacts is on: one per option, so one option's reset never drops
 *       the other's cache. Each outlives every replacement and its option going off — only that
 *       option's reset (below) and the decommission remove it;
 *   <li>ownership is the stamp label {@code qits.system.runner.mirror}, never the owner label,
 *       which the toolkit's reconcile removes every non-lease container by. The stamp hashes the
 *       image, the environment — both option flags and both URLs with it, the client secret only
 *       as its own SHA-256, so the label never carries it, the bind address and the port with it —
 *       the network, the memory cap and the volumes mounted: a change to any, a moved gateway or
 *       an option turned on or off included, replaces the container. A container under the name
 *       without the label is somebody else's and is left alone.
 * </ul>
 *
 * <p><b>The image part</b> (qits-3005) is a pull-through cache in front of the platform registry
 * and image mirror for the node's builder ({@link BuildPlane}) alone; it routes no lease. While
 * {@code images} is on the container also carries {@code QITS_MIRROR_NODE_IMAGES=true}, the shared
 * registry base, the image mirror base ({@code imageMirrorUrl}) and an images listener bound to the
 * <b>build network's</b> gateway ({@code qits-system-runner-build-<id8>}, made first through {@link
 * BuildPlane#ensureNetwork} when no image build has made it yet, read the way the lease gateway is) at
 * port {@value #IMAGES_PORT}: buildkitd is on that network and is the cache's only client, and
 * reaching its own bridge's gateway is traffic to the host. Its cache is a third volume, {@code
 * qits-system-runner-mirror-images-<id8>} at {@value #IMAGES_DIR}, mounted while images is on and
 * reset alone. The builder learns of it through {@link #nodeCache}, not gated on health; the git
 * and artifacts routings do not change, so an images-only mirror leaves both files empty.
 *
 * <p>All off ({@code git: false} without {@code artifacts} or {@code images}, or an {@code Ack}
 * without the key) stops and removes the container; the volumes stay, so turning an option on
 * again does not fetch everything again.
 *
 * <p><b>A reset</b> (qits-3021) drops one option's cache on demand, whether the option is on or
 * off: to free the disk after turning it off, or to make a broken or stale cache start afresh. It
 * is pulled, not pushed — the node may be offline when it is asked — so the {@code Ack}'s {@code
 * nodeMirrorResets.git}, {@code .artifacts} (qits-3004) and {@code .images} (qits-3005) each carry
 * a generation the host raises on each ask, and the plane resets an option when it sees one newer
 * than the one it last applied.
 * In order, each step only after the one before it succeeded: both routing files are emptied and
 * new RELEASE leases get the platform's URLs again (so every lease reads from the platform before the
 * mirror goes away — it serves both options), the mirror container is stopped and removed, the
 * option's own volume is removed (absent counts as removed) — the state volume for git, the
 * artifacts volume for artifacts, the image cache for images, never another's — and the generation
 * is recorded. Anything that
 * fails records nothing and is tried again at the next look; a container of somebody else's under
 * the name refuses the reset the same way. The ordinary reconcile follows at once: with either
 * option on it creates the missing volume and a fresh container, and each routing comes back only
 * once that mirror is healthy and reachable — the state before a first start. The routing volume
 * is never removed: running leases mount it. What was applied is kept in {@value #RESETS_FILE} in
 * the runner's own state directory, never in a volume it deletes, so a restart, an upgrade or a
 * reinstall does not reset again; an absent record is generation 0, so a reset asked before the
 * runner understood resets is applied once it does, and a record that cannot be read counts as 0
 * too — a rebuilt cache is cheaper than a reset that never happens.
 *
 * <p><b>The routing files</b> live in the node volume {@code qits-system-runner-node-git-<id8>},
 * which every WORKSPACE and DESK lease mounts at {@code /run/qits-node} ({@link
 * SlotPolicy}):
 *
 * <ul>
 *   <li>{@value #FILE}, which the workspace image's {@code /etc/qits-gitconfig} includes, holds
 *       {@link #routing(String, String)} — reads through {@code http://<gateway>:47380/git/},
 *       pushes where the container points them — only while git is on, the mirror
 *       container's own health check says {@code healthy} <b>and</b> a probe from the lease
 *       network reached its git part: {@value #READY_GIT} while artifacts is also on, so a broken
 *       artifacts part never withdraws git; plain {@value #READY} while artifacts is off, exactly
 *       as before qits-3004, so a mirror image that predates it — which answers {@value
 *       #READY_GIT} with a 403 — still routes a git-only node once the runner upgrades ahead of
 *       the image's own pin;
 *   <li>{@value #ARTIFACTS_FILE} (qits-3004), which the workspace profile and npm shim read on
 *       every invocation, holds {@link #artifactsEnv} — five {@code QITS_NODE_*} lines through
 *       {@code http://<gateway>:47380/artifacts/} — only while artifacts is on, the mirror healthy
 *       and a probe from the lease network reached its artifacts part ({@value
 *       #READY_ARTIFACTS}).
 * </ul>
 *
 * <p>Otherwise each is empty, so a mirror that dies or is not ready yet sends every fetch back to
 * the platform within one look. The mirror's health check is its {@code /live} (qits-mirror-node
 * 2026.1206.212517 on), so one part that is not ready never withdraws the other's routing; each
 * part's readiness is the lease-network probe's to judge. A probe ({@link
 * #reachable}) is a {@code docker run --rm --network <network>} of the runner's own image, busybox
 * {@code wget}, kept per stamp and gateway and asked again after the mirror was unhealthy or
 * replaced. Each file is written only when what it should hold differs from what this process last
 * wrote (and once after the start), by one short {@code docker run --rm} of the runner's own image
 * ({@link #ownImage}), never a long-running helper: a temp file, {@code chmod 0644}, a rename. The
 * volume's root stays root's, {@code 0755}, so a lease's user (never root, {@link SlotPolicy#root})
 * can read the files and cannot write them.
 *
 * <p><b>RELEASE leases</b> (qits-3377) mount neither file, and run on the lease network. Their
 * steps get no token, and the platform's registries answer 401 without one, so they must read
 * through the node: while {@value #ARTIFACTS_FILE} is written — reached from the lease network —
 * {@link #leaseArtifacts()} hands {@link LeaseLauncher} the node's values for the five plain
 * variables the spec carries ({@link #ARTIFACTS_VARIABLES}), which replace the spec's at the
 * lease's create; with {@code GOPROXY} the lease also gets {@value #NODE_GOPROXY} (qits-3308). A
 * running lease keeps its URLs: a mirror that dies mid-run fails that run's cache misses, and the
 * next lease is created with the platform's.
 *
 * <p>A RELEASE lease also gets {@value #NODE_GIT_URL} — {@code http://<gateway>:47380/git/}, the
 * base the git routing reads through — while {@value #FILE} holds the routing, so the release
 * checkout fetches most objects from the node before it asks the githost for the rest
 * (qits-3377). The step runs no {@code /etc/qits-gitconfig}, so it gets the address, not the file:
 * the checkout script decides how to use it and sends the mirror no credential. The mirror is
 * read-only and unauthenticated, so the address carries no secret.
 *
 * <p>Every call goes through {@link RunnerDocker} under its deadline; the pull under its pull
 * deadline. {@link #converge} is synchronized: the domain runs it on one thread of its own, never
 * under the converge lock, because a cold pull of the mirror image must not hold up a lease.
 */
final class NodeMirrorPlane {

  private static final Logger LOG = Logger.getLogger(NodeMirrorPlane.class);

  /** The mirror container's purpose in {@code <namePrefix>-<purpose>-<id8>}. */
  static final String MIRROR = "mirror";

  /** The mirror's state volume's purpose. */
  static final String STATE = "mirror-state";

  /** The artifacts cache volume's purpose (qits-3004): {@code qits-system-runner-mirror-artifacts-<id8>}. */
  static final String ARTIFACTS = "mirror-artifacts";

  /** The image cache volume's purpose (qits-3005): {@code <namePrefix>-mirror-images-<id8>}. */
  static final String IMAGES = "mirror-images";

  /** The routing volume's purpose: {@code qits-system-runner-node-git-<id8>}. */
  static final String NODE_GIT = "node-git";

  /** The routing file writer's purpose: a {@code --rm} container, gone after each write. */
  static final String WRITER = "node-git-write";

  /** The stamp label's suffix: {@code qits.system.runner.mirror}. */
  static final String STAMP_LABEL_SUFFIX = "mirror";

  /** The reachability probe's purpose: a {@code --rm} container on the lease network. */
  static final String PROBE = "mirror-probe";

  /** What the runner last reset, in its state directory: {@code {"git": <generation>}}. */
  static final String RESETS_FILE = "node-mirror-resets.json";

  /** The port the mirror listens on, at the lease network's gateway address. */
  static final int PORT = 47380;

  /** The port the image cache listens on, at the build network's gateway address (qits-3005). */
  static final int IMAGES_PORT = 47381;

  /** An IPv4 address, as a gateway must be before it goes into a config file and an argv. */
  static final Pattern IPV4 =
      Pattern.compile(
          "(25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])"
              + "(\\.(25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])){3}");

  /** How long the probe's {@code wget} waits for {@code /ready}, in seconds. */
  static final int PROBE_TIMEOUT_SECONDS = 5;

  /** Where the state volume is mounted, and the mirror's data directory. */
  static final String DATA_DIR = "/var/lib/qits-mirror-node";

  /** Where the artifacts volume is mounted, and the mirror's artifacts directory (qits-3004). */
  static final String ARTIFACTS_DIR = "/var/lib/qits-mirror-node-artifacts";

  /** Where the image cache volume is mounted, and the mirror's images directory (qits-3005). */
  static final String IMAGES_DIR = "/var/lib/qits-mirror-node-images";

  /**
   * The mirror's overall readiness: every part that is on. The git routing's probe asks for this
   * instead of {@value #READY_GIT} while artifacts is off, byte-identical to before qits-3004, so
   * a mirror image that predates it — which has no {@code /ready/git} route and answers it 403 —
   * still routes a git-only node when the runner rolls out ahead of the image's own pin.
   */
  static final String READY = "/ready";

  /**
   * The git part's own readiness, asked instead of {@value #READY} only while artifacts is also
   * on (qits-3004): a broken artifacts part must not withdraw a healthy git part.
   */
  static final String READY_GIT = "/ready/git";

  /** The artifacts part's readiness, which the artifacts routing's probes ask for (qits-3004). */
  static final String READY_ARTIFACTS = "/ready/artifacts";

  /** 512 MiB: the mirror holds bare repositories on disk, not in memory. */
  static final long MEMORY_BYTES = 512L * 1024 * 1024;

  /** Where a lease mounts the routing volume, and where the writer mounts it. */
  static final String LEASE_TARGET = SlotPolicy.NODE_GIT_TARGET;

  static final String WRITER_TARGET = "/node-git";

  /** The routing file's name inside the volume. */
  static final String FILE = "gitconfig";

  /** The writer's environment key carrying the file's content. */
  static final String CONTENT_ENV = "QITS_NODE_GITCONFIG";

  /** The writer's last argument: {@code $0} of its script, and what a log line names it by. */
  static final String WRITER_ARG0 = "qits-node-gitconfig";

  /** Writes {@code $QITS_NODE_GITCONFIG} to the file whole: a temp file, its mode, a rename. */
  static final String WRITE_SCRIPT = writeScript(CONTENT_ENV, FILE);

  /** The artifacts routing file's name inside the same volume (qits-3004). */
  static final String ARTIFACTS_FILE = "artifacts.env";

  /** The writer's environment key carrying the artifacts routing file's content. */
  static final String ARTIFACTS_CONTENT_ENV = "QITS_NODE_ARTIFACTS_ENV";

  /** The artifacts writer's last argument: its script's {@code $0}. */
  static final String ARTIFACTS_WRITER_ARG0 = "qits-node-artifacts-env";

  /** Where the opener mounts the git state volume (qits-3986). */
  static final String OPENER_TARGET = "/state";

  /** The opener's last argument: its script's {@code $0}. */
  static final String OPENER_ARG0 = "qits-node-git-open";

  /**
   * Makes the git state volume's root {@code 0755} (qits-3986). The mirror image makes {@value
   * #DATA_DIR} {@code 0750} for its own uid, and docker copies that mode into a new volume, so the
   * preparer, which mounts the volume whole at {@code /qits-node-git} as another uid, could not
   * read it and every checkout fetched the whole repository again. Root's, as the writer's.
   */
  static final String OPEN_SCRIPT = "chmod 0755 " + OPENER_TARGET + "\n";

  /** Writes {@code $QITS_NODE_ARTIFACTS_ENV} to {@value #ARTIFACTS_FILE} the same way. */
  static final String ARTIFACTS_WRITE_SCRIPT = writeScript(ARTIFACTS_CONTENT_ENV, ARTIFACTS_FILE);

  /** The routing volume's two files: git's {@value #FILE} and {@value #ARTIFACTS_FILE}. */
  record RoutingFile(String file, String contentEnv, String arg0, String script) {}

  static final RoutingFile GIT_ROUTING = new RoutingFile(FILE, CONTENT_ENV, WRITER_ARG0, WRITE_SCRIPT);

  static final RoutingFile ARTIFACTS_ROUTING =
      new RoutingFile(
          ARTIFACTS_FILE, ARTIFACTS_CONTENT_ENV, ARTIFACTS_WRITER_ARG0, ARTIFACTS_WRITE_SCRIPT);

  /**
   * A script writing {@code $<env>} to {@code /node-git/<file>} whole: the volume root {@code
   * 0755}, a temp file, {@code 0644}, a rename — root's, since the writer runs as the runner's own
   * image's root, so a lease reads it and cannot write it.
   */
  static String writeScript(String env, String file) {
    return "set -e\n"
        + "umask 022\n"
        + "chmod 0755 /node-git\n"
        + "printf '%s' \"$"
        + env
        + "\" > /node-git/"
        + file
        + ".tmp\n"
        + "chmod 0644 /node-git/"
        + file
        + ".tmp\n"
        + "mv -f /node-git/"
        + file
        + ".tmp /node-git/"
        + file
        + "\n";
  }

  /**
   * The five variables a lease resolves artifacts through, in {@value #ARTIFACTS_FILE}'s order:
   * the plain name a RELEASE lease's spec carries, the {@code QITS_NODE_}-prefixed one {@value
   * #ARTIFACTS_FILE} spells it as, and the path under the mirror's {@code /artifacts/} — {@code
   * registry/…} for qits-artifacts, {@code mirror/…} for qits-mirror, the platform URL's own path
   * after it (the workspace profile and npm shim).
   *
   * <p>{@code GOPROXY} since qits-3308: the node mirror's hosted Go path, then its proxy Go path,
   * then {@code off}. qits-release's Go origin check accepts a plain {@code http} entry only when it
   * is one of {@value #NODE_GOPROXY}'s, which {@link SlotPolicy} sets to the same value on a
   * RELEASE lease it routes. Go falls through only on 404 or 410, so a mirror that fails mid-run fails
   * that run's misses, exactly as for Maven and npm.
   */
  static final List<String> ARTIFACTS_VARIABLES =
      List.of(
          "QITS_MAVEN_REPOSITORY_URL",
          "QITS_MAVEN_CENTRAL_URL",
          "QITS_MAVEN_GOOGLE_URL",
          "QITS_NPM_REGISTRY_URL",
          "QITS_NPM_PROXY_URL",
          "GOPROXY");

  /**
   * The variable a routed RELEASE lease names the node's {@code GOPROXY} in, besides {@code
   * GOPROXY} itself (qits-3308): the one plain-http value qits-release's Go origin check accepts. Only the runner
   * sets it; a spec's own is dropped.
   */
  static final String NODE_GOPROXY = "QITS_NODE_GOPROXY";

  /**
   * The variable a RELEASE lease gets the node mirror's git base in (qits-3377): {@code
   * http://<gateway>:47380/git/}, set while the git routing is written, absent otherwise. Only the
   * runner sets it; a spec's own is dropped.
   */
  static final String NODE_GIT_URL = "QITS_NODE_GIT_URL";

  /** The prefix {@value #ARTIFACTS_FILE} spells each of {@link #ARTIFACTS_VARIABLES} with. */
  static final String NODE_PREFIX = "QITS_NODE_";

  /**
   * {@code QITS_MAVEN_REPOSITORY_URL} as {@value #ARTIFACTS_FILE} spells it: {@code
   * QITS_NODE_MAVEN_REPOSITORY_URL} — {@code QITS_} becomes {@code QITS_NODE_}.
   */
  static String nodeName(String variable) {
    return NODE_PREFIX + (variable.startsWith("QITS_") ? variable.substring(5) : variable);
  }

  /**
   * What a {@code githostUrl} may be before it goes into a git config file every lease includes: an
   * https URL of host, port and plain path characters — no quote, space, bracket or newline that
   * could close the section and open another ({@code core.sshCommand} and the like).
   */
  static final Pattern GITHOST_URL =
      Pattern.compile("https://[A-Za-z0-9.-]+(:[0-9]{1,5})?(/[A-Za-z0-9._~-]+)*/?");

  /** The mirror's environment keys. */
  static final String ENV_CLIENT_ID = "QITS_MIRROR_NODE_CLIENT_ID";

  static final String ENV_CLIENT_SECRET = "QITS_MIRROR_NODE_CLIENT_SECRET";
  static final String ENV_TOKEN_URL = "QITS_MIRROR_NODE_TOKEN_URL";
  static final String ENV_GITHOST_URL = "QITS_MIRROR_NODE_GITHOST_URL";
  static final String ENV_EVENTS_URL = "QITS_MIRROR_NODE_EVENTS_URL";
  static final String ENV_PROJECTS_URL = "QITS_MIRROR_NODE_PROJECTS_URL";
  static final String ENV_DATA_DIR = "QITS_MIRROR_NODE_DATA_DIR";
  static final String ENV_BIND_ADDRESS = "QITS_MIRROR_NODE_BIND_ADDRESS";
  static final String ENV_PORT = "QITS_MIRROR_NODE_PORT";

  /** The artifacts part's keys (qits-3004), set only while artifacts is on. */
  static final String ENV_GIT = "QITS_MIRROR_NODE_GIT";

  static final String ENV_ARTIFACTS = "QITS_MIRROR_NODE_ARTIFACTS";
  static final String ENV_REGISTRY_URL = "QITS_MIRROR_NODE_REGISTRY_URL";
  static final String ENV_MIRROR_URL = "QITS_MIRROR_NODE_MIRROR_URL";
  static final String ENV_ARTIFACTS_DIR = "QITS_MIRROR_NODE_ARTIFACTS_DIR";

  /**
   * The platform's Go module prefix (qits-3357), set only while artifacts is on and the host sent
   * one: the mirror then answers hosted Go lookups for any other module itself. A host before
   * qits-3357 sends none, and the variable is left out, so the environment and the stamp are the
   * ones before it.
   */
  static final String ENV_GO_MODULE_PREFIX = "QITS_MIRROR_NODE_GO_MODULE_PREFIX";

  /**
   * The image part's keys (qits-3005), set only while images is on — with {@link #ENV_GIT} and
   * {@link #ENV_REGISTRY_URL}, which it shares with the artifacts part.
   */
  static final String ENV_IMAGES = "QITS_MIRROR_NODE_IMAGES";

  static final String ENV_IMAGE_MIRROR_URL = "QITS_MIRROR_NODE_IMAGE_MIRROR_URL";
  static final String ENV_IMAGES_BIND_ADDRESS = "QITS_MIRROR_NODE_IMAGES_BIND_ADDRESS";
  static final String ENV_IMAGES_PORT = "QITS_MIRROR_NODE_IMAGES_PORT";
  static final String ENV_IMAGES_DIR = "QITS_MIRROR_NODE_IMAGES_DIR";

  /** The mirror container as docker sees it now. */
  record Mirror(BuildPlane.Presence presence, String stamp, String status, String health, String detail) {

    /**
     * {@code absent}, {@code healthy}, {@code starting} (its health check has not decided yet) or
     * {@code unhealthy} — anything else: unhealthy, stopped, restarting, or an image without a
     * health check. {@code unknown} when docker did not answer.
     */
    String state() {
      return switch (presence) {
        case ABSENT -> "absent";
        case UNKNOWN -> "unknown";
        case FOREIGN -> "foreign";
        case PRESENT -> {
          if (!"running".equals(status)) {
            yield "unhealthy";
          }
          yield switch (health == null ? "" : health) {
            case "healthy" -> "healthy";
            case "starting" -> "starting";
            default -> "unhealthy";
          };
        }
      };
    }

    boolean healthy() {
      return "healthy".equals(state());
    }
  }

  /**
   * The container the configuration asks for, the gateway it binds to, the build network's gateway
   * its image part binds (qits-3005; null while images is off), and its stamp.
   */
  record Desired(ContainerSpec spec, String gateway, String buildGateway, String stamp) {}

  private final RunnerIdentity identity;
  private final String targetId;
  private final RunnerDocker docker;
  private final LeaseNetwork leaseNetwork;
  private final Supplier<Optional<String>> helperImage;
  private final String container;
  private final String stateVolume;
  private final String artifactsVolume;
  private final String imagesVolume;
  private final String nodeGitVolume;
  private final String writer;
  private final String prober;

  /**
   * The build network the image part binds the gateway of (qits-3005): the one given, or {@link
   * BuildPlane.Names#of}'s when none was given — never null, since images needs it.
   */
  private final String imagesNetwork;

  /** {@link BuildPlane#ensureNetwork}: the build network made before its gateway is read. */
  private final Supplier<Optional<String>> ensureBuildNetwork;

  /** What the last convergence of an on configuration built; null when off or not buildable. */
  private volatile Desired built;

  /**
   * One reachability question — a network and a readiness path — and its answer: the {@code
   * stamp@gateway} a probe last reached (null until one does, or after the mirror was unhealthy or
   * replaced), and whether the last probe since the mirror turned healthy failed.
   */
  private static final class Reach {
    final String what;
    volatile String reachedFor;

    /**
     * The build and gateway it was reached for when a probe last ran, null when that one failed;
     * kept while the mirror is unhealthy.
     */
    String provenFor;

    volatile boolean unreachable;

    Reach(String what) {
      this.what = what;
    }

    void forget() {
      reachedFor = null;
      unreachable = false;
    }
  }

  /** The git part, from the lease network: {@value #READY_GIT}. */
  private final Reach gitReach = new Reach("git");

  /** The artifacts part, from the lease network: {@value #READY_ARTIFACTS}. */
  private final Reach artifactsReach = new Reach("artifacts");

  /** A helper container that may be left: the file it writes, or null, and the tries to remove it. */
  private record Left(RoutingFile file, int looks) {}

  /**
   * The helper containers a docker call that timed out may have left, by name (qits-4386). Their
   * names are taken, so the next helper gets another one.
   */
  private final Map<String, Left> leftHelpers = new java.util.concurrent.ConcurrentHashMap<>();

  /**
   * The files a left writer may have written over since: written again, though this process wrote
   * what they should hold. What is published stays meanwhile (qits-4383).
   */
  private final java.util.Set<RoutingFile> writeAgain = new java.util.HashSet<>();

  /** How many looks try to remove a left helper: docker may still be making it at the first. */
  private static final int LEFT_HELPER_LOOKS = 3;

  /** What this process last wrote to the routing file; null until the first write. */
  private volatile String written;

  /** What this process last wrote to {@value #ARTIFACTS_FILE}; null until the first write. */
  private volatile String writtenArtifacts;

  /**
   * The five artifacts variables a RELEASE lease created now gets (qits-3377): empty unless the
   * artifacts routing is written, which needs the mirror reached from the lease network, the one
   * a RELEASE lease runs on. Read by {@link LeaseLauncher} on its own thread.
   */
  private volatile Map<String, String> leaseArtifacts = Map.of();

  /**
   * The git base a RELEASE lease created now gets as {@value #NODE_GIT_URL} (qits-3377): null
   * unless the git routing is written, which needs the mirror's git part reached from the lease
   * network. Read by {@link LeaseLauncher} on its own thread.
   */
  private volatile String leaseGit;

  /**
   * Whether this process made the git state volume's root readable for every user since the
   * mirror container was last created ({@link #OPEN_SCRIPT}, qits-3986).
   */
  private volatile boolean stateOpen;

  /** The last configuration refused, so it is warned of once. */
  private NodeMirror refused;

  /** The runner's registry pull: empty on success, else why not. */
  private final Function<String, Optional<String>> pull;

  /** The last foreign container warned of. */
  private boolean foreignWarned;

  /** {@code <stateDir>/}{@value #RESETS_FILE}. */
  private final Path resetsFile;

  /** The reset generations applied; null until read from {@link #resetsFile}. */
  private volatile NodeMirrorResets applied;

  /** The reset generation last warned of as not done, so each is warned of once. */
  private long resetWarned;

  /**
   * @param helperImage the image the routing file's writer runs: the runner's own ({@link
   *     #ownImage}) in production — always on the node, and it has a shell
   * @param pull the runner's own registry pull ({@code RunnerSession#registry()}, the one a lease's
   *     image comes through): empty on success, else docker's words. The mirror's image lives in the
   *     platform registry, which refuses an anonymous pull (qits-3003 verification)
   * @param stateDir the runner's own state directory, where {@value #RESETS_FILE} is kept
   */
  NodeMirrorPlane(
      RunnerIdentity identity,
      String targetId,
      RunnerDocker docker,
      LeaseNetwork leaseNetwork,
      Supplier<Optional<String>> helperImage,
      Function<String, Optional<String>> pull,
      Path stateDir) {
    this(identity, targetId, docker, leaseNetwork, helperImage, pull, stateDir, null);
  }

  /**
   * @param buildNetwork the build plane's network ({@code BuildPlane.Names#network()}), buildkitd's
   *     only network, whose gateway the image part binds; null: {@link BuildPlane.Names#of}'s
   */
  NodeMirrorPlane(
      RunnerIdentity identity,
      String targetId,
      RunnerDocker docker,
      LeaseNetwork leaseNetwork,
      Supplier<Optional<String>> helperImage,
      Function<String, Optional<String>> pull,
      Path stateDir,
      String buildNetwork) {
    this(
        identity,
        targetId,
        docker,
        leaseNetwork,
        helperImage,
        pull,
        stateDir,
        buildNetwork,
        new BuildPlane(identity, targetId, docker, BuildkitSettings.DEFAULTS, 1)::ensureNetwork);
  }

  /**
   * @param ensureBuildNetwork the build network's ensure (qits-3005): {@link
   *     BuildPlane#ensureNetwork} of the domain's plane in production, so the image part and the
   *     builder make that network the one same way, whichever asks first
   */
  NodeMirrorPlane(
      RunnerIdentity identity,
      String targetId,
      RunnerDocker docker,
      LeaseNetwork leaseNetwork,
      Supplier<Optional<String>> helperImage,
      Function<String, Optional<String>> pull,
      Path stateDir,
      String buildNetwork,
      Supplier<Optional<String>> ensureBuildNetwork) {
    this.identity = identity;
    this.imagesNetwork =
        buildNetwork != null ? buildNetwork : BuildPlane.Names.of(identity, targetId).network();
    this.ensureBuildNetwork = ensureBuildNetwork;
    this.resetsFile = stateDir.resolve(RESETS_FILE);
    this.pull = pull;
    this.targetId = targetId;
    this.docker = docker;
    this.leaseNetwork = leaseNetwork;
    this.helperImage = helperImage;
    this.container = owned(identity.nodeName(targetId, MIRROR));
    this.stateVolume = owned(identity.nodeVolume(targetId, STATE));
    this.artifactsVolume = owned(identity.nodeVolume(targetId, ARTIFACTS));
    this.imagesVolume = owned(identity.nodeVolume(targetId, IMAGES));
    this.nodeGitVolume = nodeGitVolume(identity, targetId);
    this.writer = owned(identity.nodeName(targetId, WRITER));
    this.prober = owned(identity.nodeName(targetId, PROBE));
  }

  /** {@code qits-system-runner-node-git-<id8>}: what {@link TargetVolumes#nodeGit()} names too. */
  static String nodeGitVolume(RunnerIdentity identity, String targetId) {
    return owned(identity, identity.nodeVolume(targetId, NODE_GIT));
  }

  private String owned(String name) {
    return owned(identity, name);
  }

  private static String owned(RunnerIdentity identity, String name) {
    if (BuildPlane.PLATFORM_NAMES.contains(name) || !identity.ownsName(name)) {
      throw new IllegalStateException(name + " is not this runner's to create");
    }
    return name;
  }

  String container() {
    return container;
  }

  String stateVolume() {
    return stateVolume;
  }

  String nodeGitVolume() {
    return nodeGitVolume;
  }

  String artifactsVolume() {
    return artifactsVolume;
  }

  /** {@code qits-system-runner-mirror-images-<id8>}: the image cache (qits-3005). */
  String imagesVolume() {
    return imagesVolume;
  }

  /**
   * The values a RELEASE lease created now puts in place of its spec's artifacts variables
   * (qits-3377): the node's while the artifacts routing is written — reached from the lease
   * network, as for {@value #ARTIFACTS_FILE} — else empty. A running lease keeps what it was
   * created with.
   */
  Map<String, String> leaseArtifacts() {
    return leaseArtifacts;
  }

  /**
   * The git base a RELEASE lease created now gets as {@value #NODE_GIT_URL} (qits-3377): {@code
   * http://<gateway>:47380/git/} while the git routing is written, else null.
   */
  String leaseGit() {
    return leaseGit;
  }

  /**
   * The values a lease of a type with {@code route} gets in its environment now: {@link
   * #leaseArtifacts()} and {@link #leaseGit()} for RELEASE, nothing
   * for a type that reads {@value #ARTIFACTS_FILE} and {@value #FILE} itself.
   */
  Map<String, String> artifactsFor(SlotPolicy.NodeArtifacts route) {
    return switch (route) {
      case SPEC -> Map.of();
      case LEASE_NETWORK -> {
        Map<String, String> artifacts = leaseArtifacts;
        String git = leaseGit;
        if (git == null) {
          yield artifacts;
        }
        Map<String, String> values = new LinkedHashMap<>(artifacts);
        values.put(NODE_GIT_URL, git);
        yield Map.copyOf(values);
      }
    };
  }

  /** What this process last wrote to {@value #ARTIFACTS_FILE}; null before the first write. */
  String writtenArtifacts() {
    return writtenArtifacts;
  }

  /** {@code qits.system.runner.mirror}. */
  String stampLabel() {
    return identity.driverNamespace() + STAMP_LABEL_SUFFIX;
  }

  /** What this process last wrote to the routing file; null before the first write. */
  String written() {
    return written;
  }

  /**
   * The mirror container, the state volume and the routing volume — and the writer, should a write
   * have been cut off — in the order the decommission removes them: containers first.
   */
  List<TeardownItem> teardownContainers() {
    List<TeardownItem> items = new java.util.ArrayList<>();
    for (String name : List.of(container, writer, prober)) {
      items.add(new TeardownItem(TeardownItem.Type.CONTAINER, name));
    }
    leftHelpers.keySet().stream()
        .filter(name -> !name.equals(writer) && !name.equals(prober))
        .forEach(name -> items.add(new TeardownItem(TeardownItem.Type.CONTAINER, name)));
    return List.copyOf(items);
  }

  /**
   * One run of a helper, {@code argv} of its container's name: {@code base}, or another name while
   * a container under that one may be left (qits-4386). One that timed out, or whose name was taken
   * by an earlier process, is removed by {@link #removeLeftHelpers} and never waited for. {@code
   * file} is what it writes, or null.
   */
  private RunnerDocker.Result help(
      String base,
      RoutingFile file,
      java.util.function.Function<String, List<String>> argv) {
    String name = leftHelpers.containsKey(base) ? base + "-" + System.nanoTime() : base;
    RunnerDocker.Result ran = docker.run(argv.apply(name));
    if (!ran.timedOut() && !ran.ok() && ran.detail().contains("is already in use")) {
      leftHelpers.put(name, new Left(file, 0));
      name = base + "-" + System.nanoTime();
      ran = docker.run(argv.apply(name));
    }
    if (ran.timedOut()) {
      leftHelpers.put(name, new Left(file, 0));
    }
    return ran;
  }

  /**
   * A helper's {@code docker run}. One under another than its fixed name, which no later process
   * could find by that, carries the owner label, so that what is left of it is removed as every
   * container of no lease is ({@link SystemRunnerDomain#STRAY_AFTER}, qits-4383).
   */
  private HostRunSpec.Builder helper(String name, String image) {
    HostRunSpec.Builder run = HostRunSpec.removed(image).name(name);
    return name.equals(writer) || name.equals(prober)
        ? run
        : run.label(identity.ownerLabel(), targetId);
  }

  /**
   * The left helpers removed, after the routing. A left writer may have written its old content
   * over a newer one before it went, so its file is written again at the next look.
   */
  private void removeLeftHelpers() {
    for (Map.Entry<String, Left> left : leftHelpers.entrySet()) {
      String name = left.getKey();
      RunnerDocker.Result gone = docker.run(DockerArgv.rm(docker.binary(), List.of(name)));
      if (gone.timedOut()) {
        return; // docker is slow: the next look tries again
      }
      if (gone.ok() || left.getValue().looks() + 1 >= LEFT_HELPER_LOOKS) {
        leftHelpers.remove(name);
        if (left.getValue().file() != null) {
          writeAgain.add(left.getValue().file());
        }
      } else {
        leftHelpers.put(name, new Left(left.getValue().file(), left.getValue().looks() + 1));
      }
    }
  }

  /**
   * The state volume, the artifacts volume (qits-3004), the image cache volume (qits-3005) and the
   * routing volume, after every container that mounts them.
   */
  List<TeardownItem> teardownVolumes() {
    return List.of(
        new TeardownItem(TeardownItem.Type.VOLUME, stateVolume),
        new TeardownItem(TeardownItem.Type.VOLUME, artifactsVolume),
        new TeardownItem(TeardownItem.Type.VOLUME, imagesVolume),
        new TeardownItem(TeardownItem.Type.VOLUME, nodeGitVolume));
  }

  /**
   * Bring the mirror to {@code config} and the routing file after it, the lease network's gateway
   * read afresh each time (one inspect), so a moved gateway replaces the mirror at the next look.
   * Never throws.
   */
  synchronized void converge(NodeMirror config) {
    converge(config, null);
  }

  /**
   * {@link #converge(NodeMirror)}, a reset {@code resets} asks for first ({@code null}: none asked).
   * Never throws.
   */
  synchronized void converge(NodeMirror config, NodeMirrorResets resets) {
    NodeMirror wanted = config == null ? NodeMirror.OFF : config;
    try {
      reset(resets == null ? NodeMirrorResets.NONE : resets);
    } catch (RuntimeException e) {
      LOG.warnf("system-runner could not reset its node mirror: %s", e.getMessage());
    }
    try {
      reconcile(wanted);
    } catch (RuntimeException e) {
      LOG.warnf("system-runner could not reconcile its node mirror: %s", e.getMessage());
    }
    try {
      route(wanted);
    } catch (RuntimeException e) {
      LOG.warnf("system-runner could not write its node's routing: %s", e.getMessage());
    }
    removeLeftHelpers();
  }

  // --- the reset (qits-3021) ---------------------------------------------------------------------

  /** The reset generations applied so far, read once from {@link #resetsFile}. */
  NodeMirrorResets applied() {
    NodeMirrorResets known = applied;
    if (known == null) {
      known = readApplied();
      applied = known;
    }
    return known;
  }

  private NodeMirrorResets readApplied() {
    if (!Files.exists(resetsFile)) {
      return NodeMirrorResets.NONE;
    }
    try {
      return NodeMirrorResets.of(
          new JsonObject(Files.readString(resetsFile, StandardCharsets.UTF_8)).getMap());
    } catch (IOException | RuntimeException e) {
      LOG.warnf(
          "system-runner cannot read %s, so it counts no node mirror reset as applied: %s",
          resetsFile,
          e.getMessage());
      return NodeMirrorResets.NONE;
    }
  }

  /** Each option {@code asked} resets whose generation is newer than the one applied. */
  private void reset(NodeMirrorResets asked) {
    NodeMirrorResets done = applied();
    if (asked.git() > done.git()) {
      resetOption(
          "git mirror",
          stateVolume,
          asked.git(),
          done.git(),
          new NodeMirrorResets(asked.git(), done.artifacts(), done.images()));
    }
    done = applied();
    if (asked.artifacts() > done.artifacts()) {
      resetOption(
          "artifacts cache",
          artifactsVolume,
          asked.artifacts(),
          done.artifacts(),
          new NodeMirrorResets(done.git(), asked.artifacts(), done.images()));
    }
    done = applied();
    if (asked.images() > done.images()) {
      resetOption(
          "image cache",
          imagesVolume,
          asked.images(),
          done.images(),
          new NodeMirrorResets(done.git(), done.artifacts(), asked.images()));
    }
  }

  /**
   * One option's reset (qits-3021, qits-3004): both routings emptied, the mirror container gone,
   * the option's own volume gone, then {@code now} recorded. Each option's volume is its own, so
   * the git reset never touches the artifacts volume and the artifacts reset never the state
   * volume; neither ever removes the routing volume.
   */
  private void resetOption(
      String option, String volume, long generation, long before, NodeMirrorResets now) {
    LOG.infof(
        "system-runner resets its node %s: generation %d asked, %d applied",
        option,
        generation,
        before);
    Optional<String> notDone = resetVolume(volume);
    if (notDone.isPresent()) {
      if (resetWarned != generation) {
        resetWarned = generation;
        LOG.warnf(
            "system-runner could not reset its node %s yet (generation %d), it tries again"
                + " at the next look: %s",
            option,
            generation,
            notDone.get());
      }
      return;
    }
    Optional<String> unrecorded = record(now);
    applied = now;
    built = null;
    forgetReaches();
    if (unrecorded.isPresent()) {
      LOG.warnf(
          "system-runner reset its node %s (generation %d) but could not record it, so a"
              + " restart resets it once more: %s",
          option,
          generation,
          unrecorded.get());
      return;
    }
    LOG.infof(
        "system-runner reset its node %s (generation %d): %s and %s are gone",
        option,
        generation,
        container,
        volume);
  }

  private void forgetReaches() {
    forgetProbes();
    leaseArtifacts = Map.of();
    leaseGit = null;
  }

  /**
   * The routings emptied, the mirror container gone, {@code volume} gone: empty when all three are
   * done, else what stopped it. Both routings go back to the platform first, since the container
   * that goes away serves both; a new RELEASE lease gets the platform's URLs from here on too.
   */
  private Optional<String> resetVolume(String volume) {
    Mirror seen = mirror();
    if (seen.presence() == BuildPlane.Presence.UNKNOWN) {
      return Optional.of("docker did not say whether " + container + " exists: " + seen.detail());
    }
    if (seen.presence() == BuildPlane.Presence.FOREIGN) {
      return Optional.of("a container named " + container + " is not this runner's node mirror");
    }
    Optional<String> held = heldBy(volume);
    if (held.isPresent()) {
      return held;
    }
    Optional<String> routed = unroute();
    if (routed.isPresent() && !stopped(seen, routed.get())) {
      return routed;
    }
    if (seen.presence() == BuildPlane.Presence.PRESENT && !remove()) {
      return Optional.of(container + " could not be removed");
    }
    RunnerDocker.Result gone = docker.run(DockerArgv.volumeRm(docker.binary(), volume));
    if (!gone.ok() && !TargetVolumes.absent(gone.detail())) {
      return Optional.of(volume + " could not be removed: " + gone.detail());
    }
    return Optional.empty();
  }

  /**
   * Why {@code volume} cannot go yet: the containers other than the mirror that mount it, else
   * empty (qits-3545). A release lease and the preparer read the git mirror's state volume
   * read-only, and docker refuses to remove a volume a container mounts; asked first, so a reset
   * that has to wait leaves the mirror and its routing alone rather than removing them at every
   * look. The reset goes on once they are gone: a request's lease when it ends, the preparer when
   * the target stops offering release memory.
   */
  private Optional<String> heldBy(String volume) {
    RunnerDocker.Result users =
        docker.run(
            DockerArgv.ps(docker.binary(), true, List.of("volume=" + volume), "{{.Names}}"));
    if (!users.ok()) {
      return Optional.of("docker did not say which containers mount " + volume + ": " + users.detail());
    }
    List<String> others =
        users.stdout().lines().map(String::strip).filter(n -> !n.isEmpty() && !n.equals(container)).toList();
    return others.isEmpty()
        ? Optional.empty()
        : Optional.of(volume + " is mounted by " + String.join(", ", others) + "; it waits for them");
  }

  /**
   * Both routings sent back to the platform and new RELEASE leases handed the platform's URLs: empty
   * when done, else what stopped it. Called before the mirror container is removed for any reason
   * (off, replaced, reset), since that container serves both parts: a lease must never be routed
   * to a mirror that is not there. Without it a replace (an option switched, a new image) left both
   * files naming the stopped mirror until the next look saw it unhealthy, about 20 s in which a
   * cache miss or a git fetch failed (found verifying qits-3004).
   */
  private Optional<String> unroute() {
    leaseArtifacts = Map.of();
    leaseGit = null;
    // Without an image of its own the runner never wrote the routing, so there is none to empty.
    if (helperImage.get().isPresent()) {
      if (!"".equals(written)) {
        Optional<String> notRouted = write(GIT_ROUTING, "");
        if (notRouted.isPresent()) {
          return Optional.of("the routing could not be sent back to githost: " + notRouted.get());
        }
      }
      if (!"".equals(writtenArtifacts)) {
        Optional<String> notRouted = write(ARTIFACTS_ROUTING, "");
        if (notRouted.isPresent()) {
          return Optional.of(
              "the artifacts routing could not be sent back to the platform: " + notRouted.get());
        }
      }
    }
    return Optional.empty();
  }

  /**
   * Whether {@code seen} is a mirror that does not run, so it may go although its routing could not
   * be sent back ({@code why}). The routing waits only to keep a lease off a mirror that is about to
   * go away; a stopped one serves nothing already, and the new one comes up at the same address.
   * Without this a routing write that kept failing held a stopped mirror forever: on qits-laptop a
   * replace began, the runner that stopped the old mirror was retired before it removed it, and its
   * successor could not write the routing on a node whose disk was full, so every git fetch and
   * module download met a closed port (qits-3545).
   */
  private boolean stopped(Mirror seen, String why) {
    if (seen.presence() != BuildPlane.Presence.PRESENT
        || "running".equals(seen.status())
        || "restarting".equals(seen.status())) {
      return false;
    }
    LOG.warnf(
        "system-runner goes on without sending its routing back: its node mirror %s is %s and"
            + " serves nothing (%s)",
        container,
        seen.status(),
        why);
    return true;
  }

  /** {@code resets} written to {@link #resetsFile} whole: a temp file moved over it. */
  private Optional<String> record(NodeMirrorResets resets) {
    String text = new JsonObject(resets.toWire()).encode() + "\n";
    Path temp = resetsFile.resolveSibling(RESETS_FILE + ".tmp");
    try {
      Files.createDirectories(resetsFile.getParent());
      Files.writeString(temp, text, StandardCharsets.UTF_8);
      try {
        Files.move(
            temp, resetsFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
      } catch (AtomicMoveNotSupportedException e) {
        Files.move(temp, resetsFile, StandardCopyOption.REPLACE_EXISTING);
      }
      return Optional.empty();
    } catch (IOException e) {
      return Optional.of("cannot write " + resetsFile + ": " + e.getMessage());
    }
  }

  // --- the mirror ---------------------------------------------------------------------------------

  private void reconcile(NodeMirror config) {
    Optional<String> why = refusal(config);
    if (why.isPresent()) {
      if (!config.equals(refused)) {
        refused = config;
        LOG.warnf("system-runner runs no node mirror: %s", why.get());
      }
    } else {
      refused = null;
    }
    Mirror seen = mirror();
    if (!config.any() || why.isPresent()) {
      built = null;
      if (seen.presence() == BuildPlane.Presence.PRESENT) {
        LOG.infof("system-runner removes its node mirror %s: the option is off", container);
        Optional<String> routed = unroute();
        if (routed.isPresent() && !stopped(seen, routed.get())) {
          LOG.warnf("system-runner keeps its node mirror until its routing is gone: %s", routed.get());
          return;
        }
        remove();
      }
      return;
    }
    Optional<String> network = leaseNetwork.ensure();
    if (network.isPresent()) {
      built = null;
      LOG.warnf("system-runner runs no node mirror: %s", network.get());
      return;
    }
    Optional<String> gateway = gateway();
    if (gateway.isEmpty()) {
      built = null;
      return;
    }
    // qits-3005: the image part binds the build network's gateway, buildkitd's only network, made
    // first the builder's way when no image build has made it yet
    String buildGateway = null;
    if (config.images()) {
      Optional<String> noBuildNetwork = ensureBuildNetwork.get();
      if (noBuildNetwork.isPresent()) {
        built = null;
        LOG.warnf("system-runner runs no node mirror: %s", noBuildNetwork.get());
        return;
      }
      Optional<String> read = gateway(imagesNetwork);
      if (read.isEmpty()) {
        built = null;
        return;
      }
      buildGateway = read.get();
    }
    built = desired(config, gateway.get(), buildGateway);
    switch (seen.presence()) {
      case UNKNOWN -> {
        LOG.warnf("system-runner could not inspect its node mirror %s: %s", container, seen.detail());
        return;
      }
      case FOREIGN -> {
        if (!foreignWarned) {
          foreignWarned = true;
          LOG.warnf(
              "a container named %s exists and is not this runner's node mirror; it was left alone",
              container);
        }
        return;
      }
      case PRESENT -> {
        foreignWarned = false;
        if (built.stamp().equals(seen.stamp())) {
          if (!"running".equals(seen.status()) && !"restarting".equals(seen.status())) {
            RunnerDocker.Result started =
                docker.run(DockerArgv.startByReference(docker.binary(), container));
            if (!started.ok()) {
              LOG.warnf("system-runner could not start its node mirror: %s", started.detail());
            }
          }
          return;
        }
        LOG.infof(
            "system-runner replaces its node mirror: stamp %s, configured %s",
            seen.stamp(),
            built.stamp());
        Optional<String> routed = unroute();
        if (routed.isPresent() && !stopped(seen, routed.get())) {
          LOG.warnf("system-runner keeps its node mirror until its routing is gone: %s", routed.get());
          return;
        }
        if (!remove()) {
          return;
        }
      }
      case ABSENT -> foreignWarned = false;
    }
    create(config);
  }

  /**
   * Why {@code config} cannot run; empty for one that can, and for off. Either option needs the
   * image and the client; git its three platform addresses, the githost one plain enough for a git
   * config file; artifacts the registry and mirror bases (qits-3004), plain https URLs too.
   */
  static Optional<String> refusal(NodeMirror config) {
    if (!config.any()) {
      return Optional.empty();
    }
    Optional<String> images = imagesRefusal(config);
    if (images.isPresent()) {
      return images;
    }
    List<Map.Entry<String, String>> required =
        new java.util.ArrayList<>(
            List.of(
                Map.entry("image", String.valueOf(config.image())),
                Map.entry("clientId", String.valueOf(config.clientId())),
                Map.entry("clientSecret", String.valueOf(config.clientSecret())),
                Map.entry("tokenUrl", String.valueOf(config.tokenUrl()))));
    if (config.git()) {
      required.add(Map.entry("eventsUrl", String.valueOf(config.eventsUrl())));
      required.add(Map.entry("projectsUrl", String.valueOf(config.projectsUrl())));
    }
    for (Map.Entry<String, String> one : required) {
      if (one.getValue().equals("null") || one.getValue().isBlank()) {
        return Optional.of("the Ack's nodeMirror has no " + one.getKey());
      }
    }
    if (config.git()
        && (config.githostUrl() == null || !GITHOST_URL.matcher(config.githostUrl()).matches())) {
      return Optional.of(
          "the Ack's nodeMirror.githostUrl is not an https URL of plain characters: "
              + config.githostUrl());
    }
    if (config.artifacts()) {
      for (Map.Entry<String, String> base :
          List.of(
              Map.entry("registryUrl", String.valueOf(config.registryUrl())),
              Map.entry("mirrorUrl", String.valueOf(config.mirrorUrl())))) {
        if (!GITHOST_URL.matcher(base.getValue()).matches()) {
          return Optional.of(
              "the Ack's nodeMirror."
                  + base.getKey()
                  + " is not an https URL of plain characters: "
                  + base.getValue());
        }
      }
      if (config.goModulePrefix() != null
          && !GO_MODULE_PREFIX.matcher(config.goModulePrefix()).matches()) {
        return Optional.of(
            "the Ack's nodeMirror.goModulePrefix is not a Go module path such as qits.example.org: "
                + config.goModulePrefix());
      }
    }
    return Optional.empty();
  }

  /**
   * A Go module prefix the mirror accepts (qits-3357): a lower-case host name with a dot, then path
   * elements. The mirror refuses to start on anything else, so it is refused here first.
   */
  private static final Pattern GO_MODULE_PREFIX =
      Pattern.compile("[a-z0-9-]+(\\.[a-z0-9-]+)+(/[A-Za-z0-9._~-]+)*/?");

  /**
   * Why the image part of {@code config} cannot run (qits-3005): its {@code registryUrl} and {@code
   * imageMirrorUrl} must be https URLs of plain characters, as the git and artifacts bases are;
   * empty while images is off.
   */
  private static Optional<String> imagesRefusal(NodeMirror config) {
    if (!config.images()) {
      return Optional.empty();
    }
    for (Map.Entry<String, String> base :
        List.of(
            Map.entry("registryUrl", String.valueOf(config.registryUrl())),
            Map.entry("imageMirrorUrl", String.valueOf(config.imageMirrorUrl())))) {
      if (!GITHOST_URL.matcher(base.getValue()).matches()) {
        return Optional.of(
            "the Ack's nodeMirror."
                + base.getKey()
                + " is not an https URL of plain characters: "
                + base.getValue());
      }
    }
    return Optional.empty();
  }

  /** The lease network's gateway: {@link #gateway(String)} of it. */
  Optional<String> gateway() {
    return gateway(leaseNetwork.name());
  }

  /**
   * A network's gateway IPv4 address — the lease network's, and the build network's for the image
   * part (qits-3005) — from one {@code docker network inspect} ({@code {{range
   * .IPAM.Config}}{{.Gateway}} {{end}}}, the first IPv4 of it); empty, logged, when docker does not
   * answer or names none.
   */
  Optional<String> gateway(String network) {
    RunnerDocker.Result inspected =
        docker.run(
            SwarmArgv.networkInspect(
                docker.binary(), network, "{{range .IPAM.Config}}{{.Gateway}} {{end}}"));
    if (!inspected.ok()) {
      LOG.warnf(
          "system-runner runs no node mirror: docker did not say %s's gateway: %s",
          network,
          inspected.detail());
      return Optional.empty();
    }
    for (String address : inspected.stdout().strip().split("\\s+")) {
      if (IPV4.matcher(address).matches()) {
        return Optional.of(address);
      }
    }
    LOG.warnf(
        "system-runner runs no node mirror: %s names no IPv4 gateway (%s)",
        network,
        inspected.stdout().strip());
    return Optional.empty();
  }

  /** The container {@code config} asks for, bound to {@code gateway}: no build gateway. */
  Desired desired(NodeMirror config, String gateway) {
    return desired(config, gateway, null);
  }

  /**
   * The container {@code config} asks for, bound to {@code gateway} and, while images is on, its
   * image part to {@code buildGateway} (qits-3005), and its stamp.
   */
  Desired desired(NodeMirror config, String gateway, String buildGateway) {
    ContainerSpec.Builder b =
        ContainerSpec.builder(config.image())
            .name(container)
            .network("host")
            .pullPolicy(ContainerSpec.PullPolicy.MISSING)
            .security(
                new ContainerSpec.SecurityPosture(
                    false, false, String.valueOf(MEMORY_BYTES), null, null, null, null));
    environment(config, gateway, buildGateway).forEach(b::env);
    if (config.git()) {
      b.shared(stateVolume, DATA_DIR);
    }
    if (config.artifacts()) {
      b.shared(artifactsVolume, ARTIFACTS_DIR);
    }
    if (config.images()) {
      b.shared(imagesVolume, IMAGES_DIR);
    }
    ContainerSpec spec = b.build();
    return new Desired(spec, gateway, buildGateway, stamp(spec, config));
  }

  /**
   * The mirror's environment, in a fixed order. Git's addresses and data directory only while git
   * is on — the mirror requires them only then. The artifacts keys and both option flags only
   * while artifacts is on (qits-3004): a git-only mirror keeps exactly the environment, and so the
   * stamp, it had before, and the mirror's own defaults ({@code GIT} true, {@code ARTIFACTS} false)
   * say the same.
   */
  static Map<String, String> environment(NodeMirror config, String gateway) {
    return environment(config, gateway, null);
  }

  /**
   * {@link #environment(NodeMirror, String)}, and while images is on (qits-3005) {@code
   * QITS_MIRROR_NODE_GIT}, {@code QITS_MIRROR_NODE_IMAGES=true}, the shared registry base, the
   * image mirror base, and the image listener's address — the build network's gateway {@code
   * buildGateway} — port and directory. Without images the environment is the one before
   * qits-3005, and so is the stamp.
   */
  static Map<String, String> environment(
      NodeMirror config, String gateway, String buildGateway) {
    Map<String, String> env = new LinkedHashMap<>();
    env.put(ENV_CLIENT_ID, config.clientId());
    env.put(ENV_CLIENT_SECRET, config.clientSecret());
    env.put(ENV_TOKEN_URL, config.tokenUrl());
    if (config.git()) {
      env.put(ENV_GITHOST_URL, trimSlash(config.githostUrl()));
      env.put(ENV_EVENTS_URL, config.eventsUrl());
      env.put(ENV_PROJECTS_URL, config.projectsUrl());
      env.put(ENV_DATA_DIR, DATA_DIR);
    }
    env.put(ENV_BIND_ADDRESS, gateway);
    env.put(ENV_PORT, String.valueOf(PORT));
    if (config.artifacts()) {
      env.put(ENV_GIT, String.valueOf(config.git()));
      env.put(ENV_ARTIFACTS, "true");
      env.put(ENV_REGISTRY_URL, trimSlash(config.registryUrl()));
      env.put(ENV_MIRROR_URL, trimSlash(config.mirrorUrl()));
      env.put(ENV_ARTIFACTS_DIR, ARTIFACTS_DIR);
      if (config.goModulePrefix() != null) {
        env.put(ENV_GO_MODULE_PREFIX, config.goModulePrefix());
      }
    }
    if (config.images()) {
      env.put(ENV_GIT, String.valueOf(config.git()));
      env.put(ENV_IMAGES, "true");
      env.put(ENV_REGISTRY_URL, trimSlash(config.registryUrl()));
      env.put(ENV_IMAGE_MIRROR_URL, trimSlash(config.imageMirrorUrl()));
      env.put(ENV_IMAGES_BIND_ADDRESS, buildGateway);
      env.put(ENV_IMAGES_PORT, String.valueOf(IMAGES_PORT));
      env.put(ENV_IMAGES_DIR, IMAGES_DIR);
    }
    return env;
  }

  /**
   * The stamp over everything that shapes the container. The client secret goes in as its own
   * SHA-256, so a rotated secret replaces the container while the label, which {@code docker
   * inspect} shows anyone, never carries it. The volumes mounted go in too: the state volume while
   * git is on, the artifacts volume while artifacts is on, the image cache while images is on
   * (qits-3005) — a git-only material is the one before qits-3004, so its stamp holds across the
   * upgrade.
   */
  String stamp(ContainerSpec spec, NodeMirror config) {
    StringBuilder material = new StringBuilder();
    material.append(spec.image()).append('\n');
    spec.env()
        .forEach(
            (key, value) ->
                material
                    .append(key)
                    .append('=')
                    .append(ENV_CLIENT_SECRET.equals(key) ? "sha256:" + sha256(value) : value)
                    .append('\n'));
    material.append("network=").append(spec.network()).append('\n');
    material.append("memory=").append(MEMORY_BYTES).append('\n');
    if (config.git()) {
      material.append("state=").append(stateVolume);
    }
    if (config.artifacts()) {
      material.append("\nartifacts=").append(artifactsVolume);
    }
    if (config.images()) {
      material.append("\nimages=").append(imagesVolume);
    }
    return sha256(material.toString()).substring(0, 16);
  }

  private void create(NodeMirror config) {
    if (config.git() && !createVolume(stateVolume, "state")) {
      return;
    }
    if (config.artifacts() && !createVolume(artifactsVolume, "artifacts")) {
      return;
    }
    if (config.images() && !createVolume(imagesVolume, "images")) {
      return;
    }
    Optional<String> notHere = NodeImages.ensure(docker, pull, config.image());
    if (notHere.isPresent()) {
      LOG.warnf(
          "system-runner could not pull its node mirror's image %s: %s",
          config.image(),
          LeaseLauncher.brief(notHere.get()));
      return;
    }
    ContainerSpec spec = built.spec();
    Map<String, String> labels = new LinkedHashMap<>();
    labels.put(stampLabel(), built.stamp());
    List<String> argv;
    try {
      argv =
          DockerArgv.create(
              docker.binary(),
              new LabelNamespace(identity.driverNamespace()),
              container,
              spec,
              labels,
              LifecyclePolicy.explicitLifetime());
    } catch (RuntimeException refusedSpec) {
      LOG.warnf("system-runner runs no node mirror: %s", refusedSpec.getMessage());
      return;
    }
    // Never logged: the argv carries the client secret.
    RunnerDocker.Result created = docker.run(argv);
    if (!created.ok()) {
      LOG.warnf(
          "system-runner could not create its node mirror: %s",
          LeaseLauncher.brief(created.detail()));
      discard();
      return;
    }
    RunnerDocker.Result started =
        docker.run(DockerArgv.startByReference(docker.binary(), container));
    if (!started.ok()) {
      LOG.warnf("system-runner could not start its node mirror: %s", started.detail());
      discard();
      return;
    }
    // a new container may have filled a new state volume with the image's 0750 root
    stateOpen = false;
    LOG.infof(
        "system-runner runs its node mirror %s on the host network at %s:%d, %s's gateway",
        container,
        built.gateway(),
        PORT,
        leaseNetwork.name());
    if (config.images()) {
      LOG.infof(
          "system-runner's node mirror caches images for the builder at %s:%d, %s's gateway",
          built.buildGateway(),
          IMAGES_PORT,
          imagesNetwork);
    }
  }

  /** {@code volume} made, stamp-labelled {@code purpose}, before {@code -v} would make it bare. */
  private boolean createVolume(String volume, String purpose) {
    RunnerDocker.Result made =
        docker.run(
            DockerArgv.volumeCreate(
                docker.binary(),
                new LabelNamespace(identity.driverNamespace()),
                new VolumeSpec(volume),
                Map.of(stampLabel(), purpose)));
    if (!made.ok()) {
      LOG.warnf("system-runner could not create %s: %s", volume, made.detail());
      return false;
    }
    return true;
  }

  /** A graceful stop, then the removal. True when the container is gone. */
  private boolean remove() {
    RunnerDocker.Result stopped =
        docker.run(DockerArgv.stopByReference(docker.binary(), container, 10));
    if (!stopped.ok() && !TargetVolumes.absent(stopped.detail())) {
      LOG.warnf("system-runner could not stop its node mirror: %s", stopped.detail());
    }
    RunnerDocker.Result gone = docker.run(DockerArgv.rm(docker.binary(), List.of(container)));
    if (!gone.ok() && !TargetVolumes.absent(gone.detail())) {
      LOG.warnf("system-runner could not remove its node mirror: %s", gone.detail());
      return false;
    }
    return true;
  }

  private void discard() {
    RunnerDocker.Result gone = docker.run(DockerArgv.rm(docker.binary(), List.of(container)));
    if (!gone.ok() && !TargetVolumes.absent(gone.detail())) {
      LOG.warnf("system-runner could not remove %s after a failed start: %s", container, gone.detail());
    }
  }

  /**
   * The mirror's presence, stamp, state and health status — read-only, one inspect. Also the
   * {@code nodeMirror} health check's and the routing's question.
   */
  Mirror mirror() {
    RunnerDocker.Result inspected =
        docker.run(
            DockerArgv.inspectTypeContainerFormat(
                docker.binary(),
                container,
                "{{index .Config.Labels \""
                    + stampLabel()
                    + "\"}}|{{.State.Status}}|{{if .State.Health}}{{.State.Health.Status}}{{end}}"));
    if (!inspected.ok()) {
      return BuildPlane.absent(inspected)
          ? new Mirror(BuildPlane.Presence.ABSENT, null, null, null, null)
          : new Mirror(BuildPlane.Presence.UNKNOWN, null, null, null, inspected.detail());
    }
    String line = inspected.stdout().strip();
    if (line.isEmpty()) {
      return new Mirror(BuildPlane.Presence.ABSENT, null, null, null, null);
    }
    String[] answer = line.split("\\|", 3);
    String stamp = answer[0];
    String status = answer.length > 1 ? answer[1] : "";
    String health = answer.length > 2 && !answer[2].isBlank() ? answer[2].strip() : null;
    if (stamp.isEmpty() || stamp.equals("<no value>")) {
      return new Mirror(BuildPlane.Presence.FOREIGN, null, status, health, null);
    }
    return new Mirror(BuildPlane.Presence.PRESENT, stamp, status, health, null);
  }

  // --- the routing file ---------------------------------------------------------------------------

  /**
   * The routing file's content for a githost git base: fetches and clones through the mirror,
   * pushes never redirected.
   *
   * <p>Git applies {@code insteadOf} to pushes too, so without a push rule every push from a
   * container on a mirrored node would be rewritten to the read-only node mirror and fail. The
   * base's scheme and host root therefore gets an identity {@code pushInsteadOf}: a push keeps
   * the URL it has. That holds regardless of how many githosts exist (qits-3300): the mirror
   * still redirects fetches and clones on its own, so a push still needs this rule to stay on
   * its own URL. The root is shorter than any {@code <base>/git/} push rule a container sets
   * itself, and git takes the longest matching prefix, so a container's own rule wins, while a
   * container without one pushes to its origin.
   */
  static String routing(String gateway, String githostUrl) {
    String root = root(githostUrl);
    return "[url \"http://"
        + gateway
        + ":"
        + PORT
        + "/git/\"]\n\tinsteadOf = "
        + trimSlash(githostUrl)
        + "/\n[url \""
        + root
        + "\"]\n\tpushInsteadOf = "
        + root
        + "\n";
  }

  /** {@code https://host[:port]/} of a git base. */
  static String root(String base) {
    java.net.URI uri = java.net.URI.create(trimSlash(base));
    return uri.getScheme() + "://" + uri.getRawAuthority() + "/";
  }

  /**
   * The {@value #ARTIFACTS_FILE} content for the lease network's {@code gateway} (qits-3004): one
   * {@code QITS_NODE_<variable>=<url>} line per {@link #ARTIFACTS_VARIABLES} entry, no secret.
   */
  static String artifactsEnv(String gateway) {
    StringBuilder out = new StringBuilder();
    nodeArtifacts(gateway)
        .forEach((key, value) -> out.append(nodeName(key)).append('=').append(value).append('\n'));
    return out.toString();
  }

  /**
   * Each of {@link #ARTIFACTS_VARIABLES} as the node mirror at {@code gateway} serves it: the
   * platform URL's path under {@code http://<gateway>:47380/artifacts/registry/} (qits-artifacts,
   * {@code registry.qits.<d>}) or {@code …/artifacts/mirror/} (qits-mirror, {@code
   * mirror.qits.<d>}).
   */
  static Map<String, String> nodeArtifacts(String gateway) {
    String registry = "http://" + gateway + ":" + PORT + "/artifacts/registry";
    Map<String, String> values = new LinkedHashMap<>();
    values.put("QITS_MAVEN_REPOSITORY_URL", registry + "/artifacts/maven/maven");
    values.put("QITS_MAVEN_CENTRAL_URL", registry + "/artifacts/maven/central");
    values.put("QITS_MAVEN_GOOGLE_URL", registry + "/artifacts/maven/google");
    values.put("QITS_NPM_REGISTRY_URL", registry + "/artifacts/npm/npm/");
    values.put("QITS_NPM_PROXY_URL", registry + "/artifacts/npm/npmjs/");
    values.put("GOPROXY", registry + "/artifacts/go/go," + registry + "/artifacts/go/golang,off");
    return values;
  }

  /**
   * Whether the mirror can serve a routing now: {@code config} runs, this process built it, and
   * the container under the name is that build and healthy. A mirror that is not forgets every
   * probe it passed, so a mirror that was down, or replaced, is probed afresh.
   */
  private boolean serving(NodeMirror config, Desired now, Mirror seen) {
    if (!config.any() || refusal(config).isPresent() || now == null || seen == null) {
      forgetProbes();
      return false;
    }
    if (!seen.healthy() || !now.stamp().equals(seen.stamp())) {
      forgetProbes();
      return false;
    }
    return true;
  }

  /** Every probe passed, forgotten: the next look asks each afresh. */
  private void forgetProbes() {
    for (Reach reach : List.of(gitReach, artifactsReach)) {
      reach.forget();
    }
  }

  /**
   * What the git routing file should hold now: the routing while git is on, the mirror healthy and
   * its git part reached from the lease network — probed at {@value #READY_GIT} while artifacts is
   * also on, so a broken artifacts part never withdraws a healthy git one, or at plain {@value
   * #READY} while artifacts is off (qits-3004): byte-identical to before it, so a mirror image that
   * predates qits-3004 — which answers {@value #READY_GIT} 403 — still routes a git-only node when
   * the runner rolls out ahead of the image's own pin; else empty.
   */
  private String desiredRouting(NodeMirror config, Desired now, boolean serving) {
    if (!serving || !config.git()) {
      gitReach.forget();
      return "";
    }
    String path = config.artifacts() ? READY_GIT : READY;
    return reachable(gitReach, leaseNetwork.name(), path, now)
        ? routing(now.gateway(), config.githostUrl())
        : "";
  }

  /**
   * What {@value #ARTIFACTS_FILE} should hold now: {@link #artifactsEnv} while artifacts is on,
   * the mirror healthy and its artifacts part reached from the lease network ({@value
   * #READY_ARTIFACTS}); else empty.
   */
  private String desiredArtifacts(NodeMirror config, Desired now, boolean serving) {
    if (!serving || !config.artifacts()) {
      artifactsReach.forget();
      return "";
    }
    return reachable(artifactsReach, leaseNetwork.name(), READY_ARTIFACTS, now)
        ? artifactsEnv(now.gateway())
        : "";
  }

  /**
   * Whether a container on {@code network} reaches the mirror's {@code path}: one {@code docker
   * run --rm --network <network>} of the runner's own image, busybox {@code wget}, which exits
   * non-zero on anything but a 2xx. A success is kept for this stamp and gateway; a failure is
   * asked again at the next look and reported ({@code routing: unreachable} for git).
   */
  private boolean reachable(Reach reach, String network, String path, Desired now) {
    String key = now.stamp() + "@" + now.gateway();
    if (key.equals(reach.reachedFor)) {
      return true;
    }
    Optional<String> image = helperImage.get();
    if (image.isEmpty()) {
      LOG.debugf("system-runner cannot probe its node mirror: it has no image of its own");
      return false;
    }
    String url = "http://" + now.gateway() + ":" + PORT + path;
    RunnerDocker.Result probed =
        help(prober, null, name -> probeArgv(name, image.get(), network, url));
    if (probed.timedOut() || DockerSilence.in(probed.detail())) {
      // qits-4386: docker did not run the probe, which says nothing about the mirror. Healthy, and
      // reached before as this build at this address, it is taken as reached; else it is asked again.
      boolean proven = key.equals(reach.provenFor);
      LOG.warnf(
          "system-runner does not know whether its healthy node mirror's %s is reachable from %s,"
              + " %s: %s",
          reach.what,
          network,
          proven ? "and goes on as it was reached before" : "and asks again",
          LeaseLauncher.brief(probed.detail()));
      if (proven) {
        reach.reachedFor = key;
      }
      return proven;
    }
    if (!probed.ok()) {
      if (!reach.unreachable) {
        LOG.warnf(
            "system-runner's node mirror is healthy but its %s is not reachable from %s at %s: %s",
            reach.what,
            network,
            url,
            LeaseLauncher.brief(probed.detail()));
      }
      reach.unreachable = true;
      reach.provenFor = null; // the last real answer decides what a later silence means
      return false;
    }
    reach.unreachable = false;
    reach.reachedFor = key;
    reach.provenFor = key;
    return true;
  }

  /**
   * {@code docker run --rm --name <prober> --network <network> --entrypoint wget <image> -q -O
   * /dev/null -T 5 <url>}.
   */
  List<String> probeArgv(String name, String image, String network, String url) {
    return HostRunArgv.render(
        docker.binary(),
        helper(name, image)
            .network(network)
            .entrypoint("wget")
            .args("-q", "-O", "/dev/null", "-T", String.valueOf(PROBE_TIMEOUT_SECONDS), url)
            .build());
  }

  /**
   * Both routing files and the RELEASE values brought to what the mirror can serve now: one inspect
   * when the mirror should run, none when it should not.
   */
  private void route(NodeMirror config) {
    Desired now = built;
    Mirror seen =
        config.any() && refusal(config).isEmpty() && now != null ? mirror() : null;
    if (seen != null && seen.presence() == BuildPlane.Presence.UNKNOWN) {
      // qits-4386: docker did not answer, which says nothing about the mirror: the routing stays
      LOG.warnf("system-runner does not know how its node mirror is: %s", seen.detail());
      return;
    }
    boolean serving = serving(config, now, seen);
    String git = desiredRouting(config, now, serving);
    String artifacts = desiredArtifacts(config, now, serving);
    if (!git.isEmpty()) {
      // before a RELEASE lease is told the git base: the preparer reads the volume's objects
      openState();
    }
    if (git.isEmpty()) {
      // withdrawn from new RELEASE leases before the workspaces' file goes empty
      publishReleaseGit(null);
    }
    boolean gitRouted = writeIfChanged(GIT_ROUTING, git) && !git.isEmpty();
    publishReleaseGit(gitRouted ? nodeGitUrl(now.gateway()) : null);
    if (artifacts.isEmpty()) {
      // withdrawn from new RELEASE leases before the workspaces' file goes empty
      publishRelease(Map.of());
    }
    boolean artifactsRouted = writeIfChanged(ARTIFACTS_ROUTING, artifacts) && !artifacts.isEmpty();
    publishRelease(artifactsRouted ? nodeArtifacts(now.gateway()) : Map.of());
  }

  /**
   * The git state volume's root made {@code 0755} once per mirror container and process
   * (qits-3986): {@link #OPEN_SCRIPT}, run by the writer's container. A failure is warned of and
   * tried again at the next look; the routing goes on regardless, as only the borrowed objects
   * need it.
   */
  private void openState() {
    if (stateOpen) {
      return;
    }
    Optional<String> image = helperImage.get();
    if (image.isEmpty()) {
      return;
    }
    RunnerDocker.Result opened = help(writer, null, name -> openerArgv(name, image.get()));
    if (!opened.ok()) {
      LOG.warnf(
          "system-runner could not make %s readable for its release leases, so their checkouts"
              + " borrow no objects from it: %s",
          stateVolume,
          LeaseLauncher.brief(opened.detail()));
      return;
    }
    stateOpen = true;
    LOG.infof("system-runner made %s readable for its release leases", stateVolume);
  }

  /**
   * {@code docker run --rm --name <writer> --network none -v <state>:/state --entrypoint /bin/sh
   * <image> -c <OPEN_SCRIPT> qits-node-git-open}.
   */
  List<String> openerArgv(String name, String image) {
    return HostRunArgv.render(
        docker.binary(),
        helper(name, image)
            .network("none")
            .volume(stateVolume + ":" + OPENER_TARGET)
            .entrypoint("/bin/sh")
            .args("-c", OPEN_SCRIPT, OPENER_ARG0)
            .build());
  }

  /**
   * Why a RELEASE command must not start now (qits-3986): the parts of the node mirror that {@code
   * config} runs but that are not routed yet — artifacts, git, the image cache. Empty when every
   * part it runs is routed, and when it runs none (off, or refused): only then does a command read
   * from the platform. A command started in that gap got the platform's URLs: on 2026-12-16
   * 11:19Z, right after the runners rolled over, steps 77135 and 77113 did, and a 401 of the
   * platform failed both requests. So the command waits until the mirror serves.
   */
  Optional<String> releaseWaits(NodeMirror config) {
    if (config == null || !config.any() || refusal(config).isPresent()) {
      return Optional.empty();
    }
    List<String> parts = new java.util.ArrayList<>();
    if (config.artifacts() && leaseArtifacts.isEmpty()) {
      parts.add("artifacts");
    }
    if (config.git() && leaseGit == null) {
      parts.add("git");
    }
    if (config.images() && nodeCache(config) == null) {
      parts.add("image cache");
    }
    if (parts.isEmpty()) {
      return Optional.empty();
    }
    return Optional.of(
        "the node mirror does not serve its "
            + String.join(", ", parts)
            + " yet; a release command reads through it only, so it waits");
  }

  /**
   * Why a release container that would see the git mirror's objects is not made now (qits-4030):
   * {@code config} runs git, and git is not routed yet. Empty while git is routed, off or refused.
   * A container made in that gap, right after a runner start or during a mirror replacement, could
   * miss the objects mount the preparer's checkout then makes its store borrow, and it keeps that
   * for its whole life. So the create waits until the mirror serves git.
   */
  Optional<String> gitWaits(NodeMirror config) {
    if (config == null || !config.git() || refusal(config).isPresent() || leaseGit != null) {
      return Optional.empty();
    }
    return Optional.of(
        "the node mirror does not serve its git yet; a release container that reads its objects"
            + " is made once it does");
  }

  /** {@code http://<gateway>:47380/git/}: the git base the routing reads through. */
  static String nodeGitUrl(String gateway) {
    return "http://" + gateway + ":" + PORT + "/git/";
  }

  /** The RELEASE git base from now on (qits-3377), logged when it changes. */
  private void publishReleaseGit(String url) {
    if (java.util.Objects.equals(url, leaseGit)) {
      return;
    }
    leaseGit = url;
    if (url == null) {
      LOG.infof("system-runner's new RELEASE leases fetch git from the githost alone");
    } else {
      LOG.infof("system-runner's new RELEASE leases fetch git through the node mirror first: %s", url);
    }
  }

  /** The RELEASE values from now on (qits-3377), logged when they change. */
  private void publishRelease(Map<String, String> values) {
    if (values.equals(leaseArtifacts)) {
      return;
    }
    leaseArtifacts = values;
    if (values.isEmpty()) {
      LOG.infof("system-runner's new RELEASE leases resolve artifacts from the platform");
    } else {
      LOG.infof(
          "system-runner's new RELEASE leases resolve artifacts through the node mirror: %s",
          values.get("QITS_MAVEN_REPOSITORY_URL"));
    }
  }

  /**
   * {@code content} written to {@code file} unless this process already wrote exactly that and
   * nothing may have written over it. True when the file holds {@code content} afterwards; also
   * when only the second write of the same content failed, which is tried again at the next look:
   * the mirror serves as before, and what new RELEASE leases are told does not come from the file.
   */
  private boolean writeIfChanged(RoutingFile file, String content) {
    boolean same = content.equals(writtenOf(file));
    if (same && !writeAgain.contains(file)) {
      return true;
    }
    if (helperImage.get().isEmpty()) {
      LOG.debugf(
          "system-runner writes no %s: it has no image of its own to write with", file.file());
      return same;
    }
    Optional<String> failed = write(file, content);
    failed.ifPresent(LOG::warn);
    if (failed.isEmpty()) {
      writeAgain.remove(file);
    }
    return same || failed.isEmpty();
  }

  private String writtenOf(RoutingFile file) {
    return file == GIT_ROUTING ? written : writtenArtifacts;
  }

  /** {@code content} written to {@code file}: empty when it was, else why not. */
  private Optional<String> write(RoutingFile file, String content) {
    Optional<String> image = helperImage.get();
    if (image.isEmpty()) {
      return Optional.of("the runner has no image of its own to write it with");
    }
    RunnerDocker.Result volume =
        docker.run(
            DockerArgv.volumeCreate(
                docker.binary(),
                new LabelNamespace(identity.driverNamespace()),
                new VolumeSpec(nodeGitVolume),
                Map.of(identity.ownerLabel(), targetId)));
    if (!volume.ok()) {
      return Optional.of(
          "system-runner could not create " + nodeGitVolume + ": " + volume.detail());
    }
    RunnerDocker.Result wrote =
        help(writer, file, name -> writerArgv(name, file, image.get(), content));
    if (!wrote.ok()) {
      return Optional.of(
          "system-runner could not write "
              + nodeGitVolume
              + "/"
              + file.file()
              + ": "
              + LeaseLauncher.brief(wrote.detail()));
    }
    String before = writtenOf(file);
    if (file == GIT_ROUTING) {
      written = content;
      if (content.isEmpty()) {
        LOG.infof(
            "system-runner routes its leases' git to githost%s",
            before == null ? "" : ": the node mirror is off or not healthy");
      } else {
        LOG.infof(
            "system-runner routes its leases' git reads to the node mirror: %s",
            content.lines().findFirst().orElse(""));
      }
    } else {
      writtenArtifacts = content;
      if (content.isEmpty()) {
        LOG.infof(
            "system-runner routes its leases' artifacts to the platform%s",
            before == null ? "" : ": the node mirror's artifacts part is off or not ready");
      } else {
        LOG.infof(
            "system-runner routes its leases' artifacts through the node mirror: %s",
            content.lines().findFirst().orElse(""));
      }
    }
    return Optional.empty();
  }

  /** {@link #writerArgv(RoutingFile, String, String)} for the git routing file. */
  List<String> writerArgv(String image, String content) {
    return writerArgv(writer, GIT_ROUTING, image, content);
  }

  /**
   * {@code docker run --rm --name <writer> --network none -v <node-git>:/node-git -e
   * <contentEnv>=<content> --entrypoint /bin/sh <image> -c <script> <arg0>}.
   */
  List<String> writerArgv(String name, RoutingFile file, String image, String content) {
    return HostRunArgv.render(
        docker.binary(),
        helper(name, image)
            .network("none")
            .volume(nodeGitVolume + ":" + WRITER_TARGET)
            .env(file.contentEnv(), content)
            .entrypoint("/bin/sh")
            .args("-c", file.script(), file.arg0())
            .build());
  }

  // --- reporting ----------------------------------------------------------------------------------

  /**
   * The {@code nodeMirror} health check's data — read-only, one inspect: {@code {option, container,
   * state, health, stamp, configuredStamp, gateway, routing, resets}}, {@code resets} the reset
   * generations applied ({@code {"git": n, "artifacts": m, "images": k}}, qits-3021, qits-3004,
   * qits-3005), {@code
   * artifacts} the artifacts part's {@code {on, ready, routed}} (qits-3004: the option,
   * whether its {@value #READY_ARTIFACTS} was reached from the lease network for the running build,
   * whether {@value #ARTIFACTS_FILE} names the mirror), {@code images} the image part's {@code {on, ready, buildGateway, volume, builder}}
   * (qits-3005: the option, whether the mirror is healthy under the build that binds the build
   * network's gateway, that gateway, the image cache volume, whether the builder's toml lists the
   * cache), {@code routing} {@code unreachable}
   * while the mirror is healthy and the last probe from the lease network failed. Always ok: the mirror is an optimisation, and
   * a failed check would quarantine the target out of the very leases it serves.
   */
  // --- the builder's node cache (qits-3005) ------------------------------------------------------

  /**
   * The image cache the builder should pull through first for {@code config}: while images is on,
   * the configuration runs and the last convergence read the build network's gateway; else null.
   * Not gated on the container's health — BuildKit falls through to the next mirror by itself — so
   * the builder's toml follows the option, not the cache's ups and downs.
   */
  BuildPlane.NodeCache nodeCache(NodeMirror config) {
    Desired now = built;
    if (config == null
        || !config.images()
        || refusal(config).isPresent()
        || now == null
        || now.buildGateway() == null) {
      return null;
    }
    return BuildPlane.NodeCache.of(
        now.buildGateway(), config.registryUrl(), config.imageMirrorUrl());
  }

  Map<String, Object> report(NodeMirror config) {
    Mirror seen = mirror();
    Map<String, Object> data = new LinkedHashMap<>();
    NodeMirror wanted = config == null ? NodeMirror.OFF : config;
    data.put("option", wanted.git());
    data.put("container", container);
    data.put("state", seen.state());
    data.put("health", seen.health());
    data.put("stamp", seen.stamp());
    Desired last = built;
    data.put("configuredStamp", last == null ? null : last.stamp());
    data.put("gateway", last == null ? null : last.gateway());
    String routed = written;
    data.put(
        "routing",
        routed == null
            ? "unwritten"
            : !routed.isEmpty() ? "mirror" : gitReach.unreachable ? "unreachable" : "githost");
    Map<String, Object> artifacts = new LinkedHashMap<>();
    artifacts.put("on", wanted.artifacts());
    String key = last == null ? null : last.stamp() + "@" + last.gateway();
    artifacts.put(
        "ready",
        wanted.artifacts()
            && seen.healthy()
            && last != null
            && last.stamp().equals(seen.stamp())
            && key.equals(artifactsReach.reachedFor));
    String artifactsRouted = writtenArtifacts;
    artifacts.put("routed", artifactsRouted != null && !artifactsRouted.isEmpty());
    data.put("artifacts", artifacts);
    Map<String, Object> images = new LinkedHashMap<>();
    images.put("on", wanted.images());
    // the mirror's health check is its /ready, every part that is on: healthy is images ready
    images.put(
        "ready",
        wanted.images()
            && seen.healthy()
            && last != null
            && last.buildGateway() != null
            && last.stamp().equals(seen.stamp()));
    images.put("buildGateway", last == null ? null : last.buildGateway());
    images.put("volume", imagesVolume);
    images.put("builder", nodeCache(wanted) != null);
    data.put("images", images);
    Map<String, Object> resets = new LinkedHashMap<>();
    resets.put("git", applied().git());
    resets.put("artifacts", applied().artifacts());
    resets.put("images", applied().images());
    data.put("resets", resets);
    return data;
  }

  // --- helpers ------------------------------------------------------------------------------------

  private static String trimSlash(String url) {
    String s = url == null ? "" : url;
    while (s.endsWith("/")) {
      s = s.substring(0, s.length() - 1);
    }
    return s;
  }

  private static String sha256(String text) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is missing from this JVM", e);
    }
  }

  /**
   * The runner's own image, as {@link NodeTunnelUpdate}'s helpers find it: its container from
   * {@link SelfContainer}, then one inspect, kept once read. Empty off a container, or while docker
   * cannot say — asked again the next time.
   */
  static Supplier<Optional<String>> ownImage(RunnerDocker docker) {
    return new Supplier<>() {
      private String image;

      @Override
      public synchronized Optional<String> get() {
        if (image != null) {
          return Optional.of(image);
        }
        Optional<String> self = SelfContainer.detect();
        if (self.isEmpty()) {
          return Optional.empty();
        }
        RunnerDocker.Result inspected =
            docker.run(
                DockerArgv.inspectTypeContainerFormat(
                    docker.binary(), self.get(), "{{.Config.Image}}"));
        String found = inspected.ok() ? inspected.stdout().strip() : "";
        if (found.isEmpty()) {
          return Optional.empty();
        }
        image = found;
        return Optional.of(image);
      }
    };
  }
}
