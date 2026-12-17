package eu.wohlben.qits.systemrunner;

import eu.wohlben.qits.containers.driver.docker.DockerArgv;
import eu.wohlben.qits.containers.driver.docker.ExecArgv;
import eu.wohlben.qits.containers.driver.spec.VolumeView;
import eu.wohlben.qits.runner.toolkit.RunnerDocker;
import eu.wohlben.qits.systemrunner.protocol.LeaseEntry;
import eu.wohlben.qits.systemrunner.protocol.LeaseRepository;
import eu.wohlben.qits.systemrunner.protocol.NodeMirror;
import eu.wohlben.qits.systemrunner.protocol.SystemRunnerProtocol;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import org.jboss.logging.Logger;

/**
 * What of the node git mirror a release container sees (qits-3545): the release checkout borrows
 * the mirror's objects through {@code objects/info/alternates} instead of fetching them again.
 *
 * <p><b>The mirror's layout</b> is qits-mirror-node-daemon's: one bare mirror per repository,
 * {@code <projectId>/<name>.git}, in the state volume {@link NodeMirrorPlane#stateVolume()}, which
 * the mirror mounts at {@link NodeMirrorPlane#DATA_DIR}. A clone lands in a hidden sibling and is
 * renamed into place, so a directory there is a whole mirror.
 *
 * <p><b>A request's lease</b> ({@link SlotPolicy.NodeGitObjects#REPOSITORY}) gets its entry's
 * repository's {@code objects} directory alone, read-only, at {@link
 * LeaseRepository#objectsPath()}, and that path in {@link SystemRunnerProtocol#NODE_GIT_OBJECTS}.
 * Only when every one of these holds; otherwise nothing, and the checkout fetches everything as
 * before:
 *
 * <ul>
 *   <li>the entry names a repository (qits-system checked it is the lease's own project's);
 *   <li>the {@code Ack}'s git option is on;
 *   <li>docker is 26 or newer: a volume subpath ({@code volume-subpath}) needs Engine 26.0;
 *   <li>the mirror holds the repository: {@code test -d} in the running mirror container. Docker
 *       refuses a subpath that does not exist, and the runner never makes one in the mirror's
 *       volume, which would look like a mirror to it.
 * </ul>
 *
 * <p><b>The preparer</b> ({@link SlotPolicy.NodeGitObjects#WHOLE}) gets the whole state volume,
 * read-only, at {@link SystemRunnerProtocol#NODE_GIT_DIR}, and that path in {@link
 * SystemRunnerProtocol#NODE_GIT_MIRROR}, while git is on and the volume exists. It runs the
 * platform's code for every request, and the checkout runs there, so a request's alternates line
 * names the same path in the preparer and in the request's own lease. Read-only works on every
 * docker version.
 *
 * <p>Decided at create and never part of the spec hash or the mounts label, like {@link
 * PlatformDns}'s additions: a running lease keeps what it was created with. Never throws: a docker
 * that cannot say is no mount.
 *
 * <p><b>No such container is made while git is on but not routed yet</b> ({@link #waits},
 * qits-4030): right after a runner start, or while the mirror is replaced, the mirror cannot say
 * what it holds. A request's container made then lacked the objects mount, and the preparer's
 * checkout made its store borrow them anyway, so every git read in it failed for its whole life.
 * Each lease that names a repository and gets no objects says why in one line.
 */
final class NodeGitObjectsView {

  private static final Logger LOG = Logger.getLogger(NodeGitObjectsView.class);

  /** The first docker Engine whose {@code --mount} takes {@code volume-subpath} (API 1.45). */
  static final int SUBPATH_ENGINE = 26;

  /** What a lease gets: its views and the variables that name them. */
  record Seen(List<VolumeView> views, Map<String, String> env) {
    static final Seen NONE = new Seen(List.of(), Map.of());
  }

  private final RunnerDocker docker;
  private final NodeMirrorPlane mirror;
  private final Supplier<NodeMirror> config;

  /** docker's major version once read; null until a read answered one. */
  private volatile Integer engine;

  NodeGitObjectsView(RunnerDocker docker, NodeMirrorPlane mirror, Supplier<NodeMirror> config) {
    this.docker = docker;
    this.mirror = mirror;
    this.config = config;
  }

  /** What a lease of {@code entry} under {@code policy} sees of the mirror. */
  Seen of(SlotPolicy policy, LeaseEntry entry) {
    try {
      return switch (policy.nodeGitObjects()) {
        case NONE -> Seen.NONE;
        case WHOLE -> whole(entry);
        case REPOSITORY -> repository(entry);
      };
    } catch (RuntimeException e) {
      LOG.warnf(
          "system-runner gives lease %s no node git objects: %s", entry.leaseId(), e.getMessage());
      return Seen.NONE;
    }
  }

  /**
   * Why a lease of {@code entry} under {@code policy} is not made now (qits-4030): it would see the
   * mirror's objects, and the mirror's git is on but not routed yet ({@link
   * NodeMirrorPlane#gitWaits}). Empty for a type that sees none, a request's lease that names no
   * repository, and a docker that cannot mount a volume subpath, which gets none either way.
   */
  Optional<String> waits(SlotPolicy policy, LeaseEntry entry) {
    try {
      return switch (policy.nodeGitObjects()) {
        case NONE -> Optional.empty();
        case WHOLE -> mirror.gitWaits(config.get());
        case REPOSITORY -> {
          if (entry.repository() == null) {
            yield Optional.empty();
          }
          Optional<String> waits = mirror.gitWaits(config.get());
          if (waits.isEmpty()) {
            yield waits;
          }
          Integer major = engine();
          yield major != null && major < SUBPATH_ENGINE ? Optional.empty() : waits;
        }
      };
    } catch (RuntimeException e) {
      return Optional.empty();
    }
  }

  private boolean gitOn() {
    NodeMirror wanted = config.get();
    return wanted != null && wanted.git();
  }

  private Seen whole(LeaseEntry entry) {
    if (!gitOn()) {
      return Seen.NONE;
    }
    String volume = mirror.stateVolume();
    if (!TargetVolumes.exists(docker, volume)) {
      LOG.infof(
          "system-runner gives the preparer %s no node git mirror: %s is not there yet",
          entry.leaseId(), volume);
      return Seen.NONE;
    }
    return new Seen(
        List.of(VolumeView.readOnly(volume, SystemRunnerProtocol.NODE_GIT_DIR)),
        Map.of(SystemRunnerProtocol.NODE_GIT_MIRROR, SystemRunnerProtocol.NODE_GIT_DIR));
  }

  private Seen repository(LeaseEntry entry) {
    LeaseRepository repository = entry.repository();
    if (repository == null) {
      return Seen.NONE;
    }
    if (!gitOn()) {
      LOG.infof(
          "system-runner gives lease %s no node git objects: the node mirror's git is off",
          entry.leaseId());
      return Seen.NONE;
    }
    Integer major = engine();
    if (major == null || major < SUBPATH_ENGINE) {
      LOG.infof(
          "system-runner gives lease %s no node git objects: docker %s cannot mount a volume"
              + " subpath (%d or newer can)",
          entry.leaseId(),
          major == null ? "of an unknown version" : major,
          SUBPATH_ENGINE);
      return Seen.NONE;
    }
    String held = NodeMirrorPlane.DATA_DIR + "/" + repository.objectsSubpath();
    RunnerDocker.Result found =
        docker.run(ExecArgv.exec(docker.binary(), mirror.container(), List.of("test", "-d", held)));
    if (!found.ok()) {
      LOG.infof(
          "system-runner gives lease %s no node git objects: the mirror does not hold %s/%s",
          entry.leaseId(), repository.projectId(), repository.name());
      return Seen.NONE;
    }
    return new Seen(
        List.of(
            VolumeView.readOnly(
                mirror.stateVolume(), repository.objectsSubpath(), repository.objectsPath())),
        Map.of(SystemRunnerProtocol.NODE_GIT_OBJECTS, repository.objectsPath()));
  }

  /** docker's major version, read once it answers; null while it does not. */
  Integer engine() {
    Integer known = engine;
    if (known != null) {
      return known;
    }
    RunnerDocker.Result answered =
        docker.run(DockerArgv.version(docker.binary(), "{{.Server.Version}}"));
    Integer major = answered.ok() ? major(answered.stdout()) : null;
    engine = major;
    return major;
  }

  /** The major version of docker's {@code 26.1.5+dfsg1}; null for anything else. */
  static Integer major(String version) {
    if (version == null) {
      return null;
    }
    String v = version.strip();
    int end = 0;
    while (end < v.length() && end < 4 && Character.isDigit(v.charAt(end))) {
      end++;
    }
    if (end == 0 || (end < v.length() && v.charAt(end) != '.')) {
      return null;
    }
    return Integer.parseInt(v.substring(0, end));
  }
}
