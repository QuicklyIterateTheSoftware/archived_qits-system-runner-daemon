package eu.wohlben.qits.systemrunner;

import eu.wohlben.qits.containers.driver.ContainersDriver;
import eu.wohlben.qits.containers.driver.docker.DockerArgv;
import eu.wohlben.qits.containers.driver.docker.HostRunArgv;
import eu.wohlben.qits.containers.driver.docker.SwarmArgv;
import eu.wohlben.qits.containers.driver.spec.HostRunSpec;
import eu.wohlben.qits.runner.toolkit.RunnerDocker;
import eu.wohlben.qits.runner.toolkit.RunnerIdentity;
import eu.wohlben.qits.systemrunner.protocol.SystemRunnerProtocol;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import org.jboss.logging.Logger;

/**
 * The target's release work (qits-3601): where the standing preparer reaches every request's
 * checkout, while a request's own lease reaches its own alone.
 *
 * <p><b>The shape.</b> One volume per target, {@code qits-system-runner-release-work-<id8>}, holds
 * one directory per request, {@code <work key>/}. The preparer mounts it whole at {@code /work}.
 * A request's work volume, {@code qits-system-runner-work-<work key>-<id8>}, is then not a volume
 * of its own data but a local volume bound to that directory ({@code type=none,o=bind,device=
 * <mountpoint>/<work key>}): a request's lease mounts it at {@code /workspace} as before, and the
 * kernel shows it that directory and nothing above it. Repository code runs in a request's lease,
 * so it must never see another request's files; the preparer runs the platform's own code.
 *
 * <p><b>Why not the alternatives.</b> A volume subpath mount ({@code volume-subpath}) needs Docker
 * 26 on every target and is not in the driver yet. Mounting docker's volume directory into the
 * preparer would show it every volume on the host. A bound volume works on every Docker version,
 * needs nothing new of the driver, and leaves a request's container spec as it was.
 *
 * <p><b>Made by two short helpers</b> from the runner's own image, root and {@code --rm}: one makes
 * the directory (refusing a symlink there) and keeps {@code /work} itself root's and 0755, so the
 * preparer cannot put a symlink in a request's place; the second mounts the bound volume once,
 * which makes it, labelled as any work volume. A purge removes the volume as before, then the
 * directory with a third helper.
 *
 * <p><b>A request's git store, read-only to its steps</b> (qits-3510): a request lease whose spec
 * says {@link eu.wohlben.qits.systemrunner.protocol.MountPolicy#GIT_READ_ONLY} also mounts a second
 * bound volume, {@code qits-system-runner-work-<work key>-git-<id8>}, bound to {@code <work
 * key>/git}, read-only over its work volume ({@link #ensureGit}). The directory helper makes {@code
 * <work key>/git} then too, refusing a symlink there as well, so the bind's source is there before
 * the request's container is created — which is before the preparer's checkout runs. Only for such a
 * lease: a request without the policy gets no {@code git} directory, so a checkout that takes the
 * directory as its lock (before qits-3510's checkout) is not stopped by it. A purge removes this
 * volume with the work volume, before the directory.
 *
 * <p>Every request volume the estate holds is bound, also on a node whose first preparer is yet to
 * come ({@link #bindsHeld}, qits-4724). One made for a lease alone, held by no estate, is bound only
 * while the estate has a preparer, or on a node where a request volume was bound before ({@link
 * #binds}). A plain one made earlier stays plain and is not seen by the preparer.
 *
 * <p><b>A request's directory is there only once it is {@link #made}</b>: its bound volume was made
 * here, or found bound. A preparer command for a request whose directory is not made yet is
 * refused, never started into a directory that is not there (qits-3601: a command that came
 * between the estate and its convergence failed to enter it).
 */
final class ReleaseWork {

  private static final Logger LOG = Logger.getLogger(ReleaseWork.class);

  /** The node volume's purpose: {@code qits-system-runner-release-work-<id8>}. */
  static final String PURPOSE = "release-work";

  /** Where a helper mounts the release work volume. */
  static final String ROOT = SystemRunnerProtocol.PREPARER_WORK_DIR;

  /** The directory of a request's git store below its own (qits-3510). */
  static final String GIT = "git";

  /**
   * {@code sh -c MKDIR sh <key> [git]}: the request's directory, never through a symlink; with
   * {@code git} (qits-3510) its {@link #GIT} directory in it too, never through a symlink either.
   */
  static final String MKDIR =
      "set -e\n"
          + "chown 0:0 "
          + ROOT
          + "\nchmod 0755 "
          + ROOT
          + "\nd="
          + ROOT
          + "/$1\n"
          + "if [ -L \"$d\" ]; then echo \"$d is a symlink\" >&2; exit 1; fi\n"
          + "mkdir -p \"$d\"\n"
          + "chmod 0777 \"$d\"\n"
          + "if [ \"${2:-}\" = "
          + GIT
          + " ]; then\n"
          + "  g=$d/"
          + GIT
          + "\n"
          + "  if [ -L \"$g\" ]; then echo \"$g is a symlink\" >&2; exit 1; fi\n"
          + "  mkdir -p \"$g\"\n"
          + "  chmod 0777 \"$g\"\n"
          + "fi\n";

  /** {@code sh -c REMOVE sh <key>}: the request's directory, gone. */
  static final String REMOVE = "rm -rf -- \"" + ROOT + "/$1\"\n";

  private final RunnerIdentity identity;
  private final String targetId;
  private final RunnerDocker docker;
  private final TargetVolumes volumes;
  private final Supplier<Optional<String>> ownImage;
  private volatile boolean active;

  /** Why docker could not say whether a preparer ran here, or null: {@link #unsure}. */
  private volatile String unsure;

  /**
   * The work keys whose directory a purge began to remove and nobody saw it done (qits-4383): half
   * a checkout may be left there. Under the converge lock.
   */
  private final Set<String> halfRemoved = ConcurrentHashMap.newKeySet();

  /** Whether a preparer ran on this node: its release work volume was seen here (qits-3956). */
  private volatile boolean ran;

  /** The work keys whose directory is made: their bound volume was made here, or found bound. */
  private final Set<String> madeKeys = ConcurrentHashMap.newKeySet();

  /** The work keys whose volume was found plain: made before a preparer ran, never bound. */
  private final Set<String> plain = ConcurrentHashMap.newKeySet();

  ReleaseWork(
      RunnerIdentity identity,
      String targetId,
      RunnerDocker docker,
      TargetVolumes volumes,
      Supplier<Optional<String>> ownImage) {
    this.identity = identity;
    this.targetId = targetId;
    this.docker = docker;
    this.volumes = volumes;
    this.ownImage = ownImage;
  }

  /** Whether the latest estate has a running preparer: request volumes are made bound then. */
  boolean active() {
    return active;
  }

  /** Set by each estate: whether it has a running preparer. */
  void active(boolean active) {
    this.active = active;
  }

  /** {@code qits-system-runner-release-work-<id8>}. */
  String volume() {
    return identity.nodeVolume(targetId, PURPOSE);
  }

  /** The release work volume, labelled with the runner's ownership label; idempotent. */
  ContainersDriver.OpResult ensureRoot(ContainersDriver driver, Duration deadline) {
    return volumes.ensureNode(driver, volume(), deadline);
  }

  /**
   * Whether a request's work volume is made bound: while the estate has a preparer, and also on a
   * node where one ran before, whose release work volume is there (qits-3956). A preparer is
   * replaced with a newer image now and then, and a volume made in that gap stayed plain for good:
   * the preparer never saw it, and refused every command of that request (qsyss-rr-47, qaged-rr-24
   * and qword-rr-18 on 2026-12-15 from 18:53Z). Only a node that never ran a preparer makes plain
   * volumes, as before. One whose docker cannot say whether the release work volume is there makes
   * none for now ({@link #unsure}, qits-4383) and is asked again next time.
   */
  boolean binds() {
    unsure = null;
    if (active || ran) {
      return true;
    }
    try {
      ran = TargetVolumes.exists(docker, volume());
      return ran;
    } catch (RuntimeException unknown) {
      // whatever docker's words: only "no such volume" means that no preparer ran here
      unsure = String.valueOf(unknown.getMessage());
      return false;
    }
  }

  /**
   * Whether a request volume the estate holds is made bound: where {@link #binds} says so, and on a
   * node whose first preparer is yet to come too (qits-4724). Its requests are held before it: on
   * workstation on 2026-12-22 four of them had plain volumes for good, which the preparer that came
   * a moment later never saw. While the runner does not know its own image, which it needs to make
   * one, none is made ({@link #unsure}): docker said nothing yet, and a plain one is plain for good.
   */
  boolean bindsHeld() {
    if (binds()) {
      return true;
    }
    if (unsure == null && ownImage.get().isEmpty()) {
      unsure = "docker did not say yet which image system-runner runs from";
    }
    return unsure == null;
  }

  /** Why the last {@link #binds} was no answer; empty when it was one. */
  Optional<String> unsure() {
    return Optional.ofNullable(unsure);
  }

  /** Whether the directory of {@code workKey} is made, so a preparer command may enter it. */
  boolean made(String workKey) {
    return madeKeys.contains(workKey);
  }

  /**
   * The work volume of {@code workKey}, bound to its directory in the release work volume. Nothing
   * when it exists already, bound or plain: a bound one is {@link #made}, a plain one never is.
   * Empty when it is there, else why not.
   */
  Optional<String> ensure(ContainersDriver driver, String workKey, Duration deadline) {
    if (madeKeys.contains(workKey) || plain.contains(workKey)) {
      return Optional.empty();
    }
    String name;
    try {
      name = volumes.work(workKey);
      Optional<String> device = device(name);
      if (device.isPresent()) {
        (device.get().endsWith("/" + workKey) ? madeKeys : plain).add(workKey);
        return Optional.empty();
      }
    } catch (RuntimeException e) {
      return Optional.of(e.getMessage());
    }
    ContainersDriver.OpResult root = ensureRoot(driver, deadline);
    if (!root.ok()) {
      return Optional.of(
          "docker could not create the volume " + volume() + ": " + LeaseLauncher.brief(root.detail()));
    }
    Optional<String> image = ownImage.get();
    if (image.isEmpty()) {
      return Optional.of(
          "system-runner knows no image of its own to make the release work directory with");
    }
    RunnerDocker.Result where =
        docker.run(DockerArgv.volumeInspect(docker.binary(), volume(), "{{.Mountpoint}}"));
    String mountpoint = where.stdout() == null ? "" : where.stdout().strip();
    if (!where.ok() || !mountpoint.startsWith("/")) {
      return Optional.of(
          "docker did not say where " + volume() + " is: " + LeaseLauncher.brief(where.detail()));
    }
    Optional<String> purging = purgeOver(image.get(), workKey, deadline);
    if (purging.isPresent()) {
      return purging;
    }
    RunnerDocker.Result made = docker.run(mkdirArgv(image.get(), workKey), deadline);
    if (!made.ok()) {
      return Optional.of(
          "could not make the release work directory " + workKey + ": "
              + LeaseLauncher.brief(made.detail()));
    }
    RunnerDocker.Result bound =
        docker.run(bindArgv(image.get(), name, mountpoint + "/" + workKey, workKey), deadline);
    if (!bound.ok()) {
      return Optional.of(
          "docker could not create the volume " + name + ": " + LeaseLauncher.brief(bound.detail()));
    }
    madeKeys.add(workKey);
    LOG.infof("system-runner made the work volume %s, bound to %s/%s", name, volume(), workKey);
    return Optional.empty();
  }

  /**
   * Whether nothing of an earlier purge of {@code workKey} is left (qits-4383): no helper that still
   * deletes in its directory, and no half of a checkout. A helper is found by what it mounts and
   * the key it was given, so one of a runner before this one counts too, whatever its name; never a
   * container with the lease label. One that runs is left to finish, one that does not is removed,
   * and what a purge did not finish is removed here. Empty when all is over, else why not.
   */
  private Optional<String> purgeOver(String image, String workKey, Duration deadline) {
    RunnerDocker.Result listed =
        docker.run(
            DockerArgv.ps(
                docker.binary(),
                true,
                List.of(
                    SwarmArgv.labelFilter(identity.ownerLabel(), targetId), "volume=" + volume()),
                "{{.ID}}|{{.State}}|{{.Label \"" + identity.workLabel() + "\"}}"),
            deadline);
    if (!listed.ok()) {
      return Optional.of(
          "docker could not say whether " + workKey + " is still being purged: "
              + LeaseLauncher.brief(listed.detail()));
    }
    for (String line : listed.stdout().lines().map(String::strip).toList()) {
      String[] fields = line.split("\\|", -1);
      if (fields.length != 3 || !fields[2].isBlank()) {
        continue; // a lease's own container
      }
      String id = fields[0];
      RunnerDocker.Result args =
          docker.run(
              DockerArgv.inspectTypeContainerFormat(docker.binary(), id, "{{json .Args}}"),
              LeaseContainers.inspectDeadline(docker));
      if (!args.ok()) {
        if (!args.timedOut() && TargetVolumes.absent(args.detail())) {
          continue;
        }
        return Optional.of(
            "docker did not say what the helper " + id + " does in " + volume() + ": "
                + LeaseLauncher.brief(args.detail()));
      }
      if (!args.stdout().contains("\"" + workKey + "\"") || !args.stdout().contains("rm -rf")) {
        continue; // another request's, or no purge
      }
      halfRemoved.add(workKey);
      if ("running".equals(fields[1])) {
        return Optional.of(
            "the helper " + id + " still purges the release work directory " + workKey);
      }
      RunnerDocker.Result gone =
          docker.run(DockerArgv.rm(docker.binary(), List.of(id)), deadline);
      if (!gone.ok() && (gone.timedOut() || !TargetVolumes.absent(gone.detail()))) {
        return Optional.of(
            "the helper that purged the release work directory " + workKey + " may still run: "
                + LeaseLauncher.brief(gone.detail()));
      }
    }
    if (halfRemoved.contains(workKey)) {
      RunnerDocker.Result removed = docker.run(removeArgv(image, workKey), deadline);
      if (!removed.ok()) {
        return Optional.of(
            "could not finish the purge of the release work directory " + workKey + ": "
                + LeaseLauncher.brief(removed.detail()));
      }
      halfRemoved.remove(workKey);
    }
    return Optional.empty();
  }

  /**
   * The bound git volume of {@code workKey} (qits-3510): {@code <work key>/git} made by the
   * directory helper, every time, so a symlink planted there since is refused before a container
   * mounts it, and the volume {@code qits-system-runner-work-<work key>-git-<id8>} bound to it when
   * it is not there. One already bound elsewhere is refused, never mounted. Only after {@link
   * #ensure} made the work volume bound. Empty when it is there, else why not.
   */
  Optional<String> ensureGit(ContainersDriver driver, String workKey, Duration deadline) {
    if (!madeKeys.contains(workKey)) {
      return Optional.of(
          "the work volume of " + workKey + " is not bound into " + volume()
              + ", so its git store cannot be mounted read-only");
    }
    String name;
    try {
      name = volumes.workGit(workKey);
    } catch (RuntimeException e) {
      return Optional.of(e.getMessage());
    }
    Optional<String> image = ownImage.get();
    if (image.isEmpty()) {
      return Optional.of(
          "system-runner knows no image of its own to make the release work directory with");
    }
    RunnerDocker.Result where =
        docker.run(DockerArgv.volumeInspect(docker.binary(), volume(), "{{.Mountpoint}}"));
    String mountpoint = where.stdout() == null ? "" : where.stdout().strip();
    if (!where.ok() || !mountpoint.startsWith("/")) {
      return Optional.of(
          "docker did not say where " + volume() + " is: " + LeaseLauncher.brief(where.detail()));
    }
    RunnerDocker.Result made = docker.run(mkdirArgv(image.get(), workKey, true), deadline);
    if (!made.ok()) {
      return Optional.of(
          "could not make the git directory of " + workKey + ": "
              + LeaseLauncher.brief(made.detail()));
    }
    String device = mountpoint + "/" + workKey + "/" + GIT;
    Optional<String> bound;
    try {
      bound = device(name);
    } catch (RuntimeException e) {
      return Optional.of(e.getMessage());
    }
    if (bound.isPresent()) {
      return bound.get().equals(device)
          ? Optional.empty()
          : Optional.of(
              "the volume " + name + " is not bound to " + device + ", so it is not mounted");
    }
    RunnerDocker.Result created =
        docker.run(bindArgv(image.get(), name, device, workKey), deadline);
    if (!created.ok()) {
      return Optional.of(
          "docker could not create the volume " + name + ": "
              + LeaseLauncher.brief(created.detail()));
    }
    LOG.infof("system-runner made the git volume %s, bound to %s/%s/%s", name, volume(), workKey, GIT);
    return Optional.empty();
  }

  /**
   * The device a volume is bound to ({@code ""} for a plain one), or empty when there is no such
   * volume. Throws when docker cannot say.
   */
  private Optional<String> device(String name) {
    RunnerDocker.Result answered =
        docker.run(
            DockerArgv.volumeInspect(
                docker.binary(), name, "{{.Name}}|{{index .Options \"device\"}}"));
    String out = answered.stdout() == null ? "" : answered.stdout().strip();
    if (answered.ok() && (out.equals(name) || out.startsWith(name + "|"))) {
      return Optional.of(out.substring(name.length()).replaceFirst("^\\|", ""));
    }
    if (!answered.ok() && !answered.timedOut() && TargetVolumes.absent(answered.detail())) {
      return Optional.empty();
    }
    throw new IllegalStateException(
        "docker could not say whether volume " + name + " exists: " + answered.detail());
  }

  /**
   * The directory of {@code workKey} removed, after its purge removed its volume: first its bound
   * git volume (qits-3510), when there is one, then the directory. Nothing more when there is no
   * release work volume. Never throws; a failure is logged. A helper that does not answer in time
   * goes on deleting; {@link #ensure} makes the directory again only when the purge is over.
   */
  void remove(ContainersDriver driver, String workKey, Duration deadline) {
    removeGit(driver, workKey, deadline);
    remove(workKey, deadline);
  }

  /** The bound git volume of {@code workKey} removed; one that is not there counts as gone. */
  private void removeGit(ContainersDriver driver, String workKey, Duration deadline) {
    try {
      String name = volumes.workGit(workKey);
      ContainersDriver.OpResult gone = driver.removeVolume(name, deadline);
      if (gone.ok()) {
        LOG.infof("system-runner purged %s", name);
      } else if (!TargetVolumes.absent(gone.detail())) {
        LOG.warnf("system-runner could not purge %s: %s", name, gone.detail());
      }
    } catch (RuntimeException e) {
      LOG.warnf("system-runner could not purge the git volume of %s: %s", workKey, e);
    }
  }

  /** {@link #remove(ContainersDriver, String, Duration)}'s directory alone. */
  void remove(String workKey, Duration deadline) {
    madeKeys.remove(workKey);
    plain.remove(workKey);
    halfRemoved.add(workKey);
    try {
      if (!TargetVolumes.exists(docker, volume())) {
        halfRemoved.remove(workKey);
        return;
      }
      volumes.work(workKey); // the key must be one a name can hold
      Optional<String> image = ownImage.get();
      if (image.isEmpty()) {
        LOG.warnf("system-runner kept the release work directory %s: no image of its own", workKey);
        return;
      }
      RunnerDocker.Result gone = docker.run(removeArgv(image.get(), workKey), deadline);
      if (gone.ok()) {
        halfRemoved.remove(workKey);
      } else {
        LOG.warnf(
            "system-runner could not remove the release work directory %s: %s",
            workKey, gone.detail());
      }
    } catch (RuntimeException e) {
      LOG.warnf("system-runner could not remove the release work directory %s: %s", workKey, e);
    }
  }

  /** The helper that makes the directory: root, the release work volume at {@link #ROOT}. */
  List<String> mkdirArgv(String image, String workKey) {
    return mkdirArgv(image, workKey, false);
  }

  /** {@link #mkdirArgv(String, String)}, with the request's {@link #GIT} directory when {@code git}. */
  List<String> mkdirArgv(String image, String workKey, boolean git) {
    List<String> args =
        git ? List.of("-c", MKDIR, "sh", workKey, GIT) : List.of("-c", MKDIR, "sh", workKey);
    return HostRunArgv.render(
        docker.binary(),
        helper(image)
            .volume(volume() + ":" + ROOT)
            .entrypoint("/bin/sh")
            .args(args)
            .build());
  }

  /** The name of the helper that removes the directory of {@code workKey}. */
  String removerName(String workKey) {
    return identity.nodeName(targetId, PURPOSE + "-remove") + "-" + workKey;
  }

  /** The helper that removes the directory. */
  List<String> removeArgv(String image, String workKey) {
    return HostRunArgv.render(
        docker.binary(),
        helper(image)
            .name(removerName(workKey))
            .volume(volume() + ":" + ROOT)
            .entrypoint("/bin/sh")
            .args("-c", REMOVE, "sh", workKey)
            .build());
  }

  /**
   * The helper whose one mount makes the bound work volume: docker creates a named volume a mount
   * names with its driver options when it does not exist, labelled as {@link
   * TargetVolumes#ensureWork} labels one.
   */
  List<String> bindArgv(String image, String name, String device, String workKey) {
    String mount =
        "type=volume,source="
            + name
            + ",target=/v,volume-driver=local,volume-opt=type=none,volume-opt=o=bind,"
            + "volume-opt=device="
            + device
            + ",volume-label="
            + identity.ownerLabel()
            + "="
            + targetId
            + ",volume-label="
            + identity.driverNamespace()
            + TargetVolumes.WORK_KEY_LABEL_SUFFIX
            + "="
            + workKey;
    return HostRunArgv.render(
        docker.binary(), helper(image).mount(mount).entrypoint("/bin/true").build());
  }

  private HostRunSpec.Builder helper(String image) {
    return HostRunSpec.removed(image).label(identity.ownerLabel(), targetId);
  }
}
