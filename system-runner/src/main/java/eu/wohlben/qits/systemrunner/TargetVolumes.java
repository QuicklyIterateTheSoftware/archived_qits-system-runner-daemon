package eu.wohlben.qits.systemrunner;

import eu.wohlben.qits.containers.driver.ContainersDriver;
import eu.wohlben.qits.containers.driver.docker.DockerArgv;
import eu.wohlben.qits.containers.driver.spec.VolumeSpec;
import eu.wohlben.qits.runner.toolkit.RunnerDocker;
import eu.wohlben.qits.runner.toolkit.RunnerIdentity;
import eu.wohlben.qits.systemrunner.protocol.MountPolicy;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * The volumes a lease mounts, named from the runner's {@link RunnerIdentity} and never from a frame
 * (qits-projects-desk-runner-daemon's {@code NodeVolumes}, with the target's names):
 *
 * <ul>
 *   <li>the <b>credential volume</b> ({@code /claude-home}): {@code
 *       QITS_SYSTEM_RUNNER_CREDENTIAL_VOLUME} when set — external, must exist, never created or
 *       removed — else {@code qits-system-runner-dot-claude-<id8>}, created labelled at {@code
 *       onAck}, before an operator's login command could create it unlabelled;
 *   <li>the <b>agent caches</b> ({@code /caches/m2}, {@code /caches/pnpm}): {@code …_M2_VOLUME} /
 *       {@code …_PNPM_VOLUME} when set, else {@code qits-system-runner-m2-<id8>} and {@code
 *       qits-system-runner-pnpm-<id8>};
 *   <li>a lease's <b>work volume</b> ({@code /workspace}): {@code
 *       qits-system-runner-work-<workKey>-<id8>}, labelled {@code qits.system.runner=<id>} and
 *       {@code qits.system.runner.work-key=<workKey>}, made for its lease or, held with no lease,
 *       from {@code estate.workVolumes} (qits-3372), kept when its lease ends — it is the work —
 *       and removed only on an {@code estate.purges} entry or with the runner at decommission;
 *   <li>the <b>git routing volume</b> ({@code /run/qits-node} of a WORKSPACE or DESK lease,
 *       qits-3003): {@code qits-system-runner-node-git-<id8>}, always the runner's own, holding the
 *       {@code gitconfig} {@link NodeMirrorPlane} keeps.
 * </ul>
 *
 * <p>The removed CI slot type's caches ({@code ci-git}, {@code ci-daemon}, {@code ci-m2}, {@code
 * ci-pnpm}, {@code ci-gomod}) are no lease's any more: the runner removes them once no container
 * uses them ({@link #retiredCiCaches}, qits-3463, qits-4010).
 *
 * <p>The node volumes are labelled with the runner's ownership label alone: they belong to no
 * lease, so nothing but the decommission removes them, and an external one carries neither the
 * label nor the runner's name prefix, so even the decommission cannot reach it.
 */
final class TargetVolumes {

  static final String DOT_CLAUDE = "dot-claude";
  static final String M2 = "m2";
  static final String PNPM = "pnpm";
  /** The removed CI slot type's node caches (qits-3463, qits-4010), each removed once unused. */
  static final List<String> RETIRED_CI_CACHES =
      List.of("ci-git", "ci-daemon", "ci-m2", "ci-pnpm", "ci-gomod");

  /** The label a work volume's key rides under: {@code qits.system.runner.work-key}. */
  static final String WORK_KEY_LABEL_SUFFIX = "work-key";

  /** An external node volume and the variable that named it. */
  record External(String name, String variable) {}

  private final RunnerIdentity identity;
  private final String targetId;
  private final TargetNames names;
  private final ExternalVolumes external;

  TargetVolumes(RunnerIdentity identity, String targetId, ExternalVolumes external) {
    this.identity = identity;
    this.targetId = targetId;
    this.names = new TargetNames(identity, targetId);
    this.external = external;
  }

  /** The credential volume: external when named, else {@code qits-system-runner-dot-claude-<id8>}. */
  String credential() {
    return external.credential().orElseGet(() -> identity.nodeVolume(targetId, DOT_CLAUDE));
  }

  /** The maven cache: external, else {@code qits-system-runner-m2-<id8>}. */
  String m2() {
    return external.m2().orElseGet(() -> identity.nodeVolume(targetId, M2));
  }

  /** The pnpm store: external, else {@code qits-system-runner-pnpm-<id8>}. */
  String pnpm() {
    return external.pnpm().orElseGet(() -> identity.nodeVolume(targetId, PNPM));
  }

  /**
   * The removed CI slot type's node caches, as this runner named them: {@code
   * qits-system-runner-ci-git-<id8>} and the rest of {@link #RETIRED_CI_CACHES}. A CI lease could
   * write the shared ones, so a branch build could plant a jar or module there that a later release
   * build read with no check (qits-3419, qits-3463); since qits-4010 no lease mounts any of them,
   * and the runner removes them ({@link #removeUnused}).
   */
  List<String> retiredCiCaches() {
    return RETIRED_CI_CACHES.stream().map(c -> identity.nodeVolume(targetId, c)).toList();
  }

  /** What {@link #removeUnused} did. */
  enum Removal {
    /** Docker removed the volume now. */
    REMOVED,
    /** The volume was not there. */
    ABSENT,
    /** The volume stays: a container still uses it, or docker failed or did not answer. */
    KEPT
  }

  /**
   * {@code docker volume rm} of {@code name}, one of the runner's own node volumes, never forced:
   * docker refuses to remove a volume that any container mounts, running or stopped, so a lease
   * that still mounts it keeps it ({@link Removal#KEPT}). Idempotent.
   */
  static Removal removeUnused(RunnerDocker docker, String name) {
    RunnerDocker.Result gone = docker.run(DockerArgv.volumeRm(docker.binary(), name));
    if (gone.ok()) {
      return Removal.REMOVED;
    }
    return !gone.timedOut() && absent(gone.detail()) ? Removal.ABSENT : Removal.KEPT;
  }

  /**
   * The node's git routing volume (qits-3003): {@code qits-system-runner-node-git-<id8>}, always
   * the runner's own, made labelled with the other node volumes and mounted into every WORKSPACE
   * and DESK lease at {@code /run/qits-node} ({@link NodeMirrorPlane}). Not in {@link
   * #mountsHash}: a lease running when the runner that brings it
   * starts would otherwise be stopped and started again only to gain it; it gains it at its next
   * recreate.
   */
  String nodeGit() {
    return NodeMirrorPlane.nodeGitVolume(identity, targetId);
  }

  /** Every volume a lease of any type may mount, as {@link SlotPolicy.Mounts}. */
  SlotPolicy.Mounts mounts(String workVolume) {
    return new SlotPolicy.Mounts(
        workVolume,
        credential(),
        m2(),
        pnpm(),
        nodeGit());
  }

  /** {@code qits-system-runner-work-<workKey>-<id8>}. */
  String work(String workKey) {
    return names.workVolume(workKey);
  }

  /**
   * {@code qits-system-runner-work-<workKey>-git-<id8>} (qits-3510): a RELEASE request's git store,
   * bound to {@code <workKey>/git} in the release work volume ({@link ReleaseWork#ensureGit}).
   */
  String workGit(String workKey) {
    return names.workGitVolume(workKey);
  }

  /** Whether {@code name} is spelled as one of this runner's work volumes. */
  boolean isWork(String name) {
    return names.isWorkVolume(name);
  }

  /** The node volumes that are the runner's own: those no external one replaces. */
  List<String> owned() {
    List<String> own = new ArrayList<>();
    if (external.credential().isEmpty()) {
      own.add(credential());
    }
    if (external.m2().isEmpty()) {
      own.add(m2());
    }
    if (external.pnpm().isEmpty()) {
      own.add(pnpm());
    }
    return List.copyOf(own);
  }

  /** The external node volumes, each with the variable that named it. */
  List<External> external() {
    List<External> named = new ArrayList<>();
    external
        .credential()
        .ifPresent(
            n -> named.add(new External(n, identity.env(ExternalVolumes.CREDENTIAL_VOLUME))));
    external.m2().ifPresent(n -> named.add(new External(n, identity.env(ExternalVolumes.M2_VOLUME))));
    external
        .pnpm()
        .ifPresent(n -> named.add(new External(n, identity.env(ExternalVolumes.PNPM_VOLUME))));
    return List.copyOf(named);
  }

  /** Whether the credential volume is an external one. */
  boolean credentialExternal() {
    return external.credential().isPresent();
  }

  /**
   * {@code qits.system.runner.mounts}' value: a short hash of the volumes a lease container is run
   * with — its work volume and the node's. A container carrying another one (or none) was run with
   * other volumes and is recreated like one of another spec hash.
   */
  String mountsHash(String workVolume) {
    return hash(String.join("\n", workVolume == null ? "-" : workVolume, credential(), m2(), pnpm()));
  }

  /**
   * {@link #mountsHash(String)} for a lease of {@code policy}: an agent type's is over its work
   * volume and the node's, a RELEASE lease's over its work volume alone, and one that mounts no
   * volume (an image build from the git host) over {@link #NO_VOLUMES}.
   */
  String mountsHash(SlotPolicy policy, String workVolume) {
    return mountsHash(policy, workVolume, null);
  }

  /**
   * {@link #mountsHash(SlotPolicy, String)} with the spec's mount policy (qits-3510): a RELEASE
   * lease's hash gains it only when it has one, so a lease without one keeps the hash it had, and
   * one whose policy came or went is recreated even before its owner's spec hash says so.
   */
  String mountsHash(SlotPolicy policy, String workVolume, MountPolicy mountPolicy) {
    if (policy.preparer()) {
      // qits-3601: the preparer mounts the release work volume alone
      return hash(String.join("\n", "PREPARER", workVolume == null ? "-" : workVolume));
    }
    if (!policy.agentVolumes() && policy.workVolume) {
      // qits-3372: a RELEASE lease mounts its work volume alone
      String work = workVolume == null ? "-" : workVolume;
      return mountPolicy == null
          ? hash(String.join("\n", policy.type.name(), work))
          : hash(String.join("\n", policy.type.name(), work, mountPolicy.name()));
    }
    if (!policy.agentVolumes()) {
      return hash(String.join("\n", NO_VOLUMES, volume("ci-git"), volume("ci-m2"), volume("ci-pnpm")));
    }
    return mountsHash(workVolume);
  }

  /**
   * The hash input's head for a lease that mounts no volume. Its value and the three names after it
   * are what the removed CI branch hashed (qits-4010), kept so the runner that removes it does not
   * read a running image build as carrying other volumes and recreate it.
   */
  static final String NO_VOLUMES = "ci";

  /** {@code qits-system-runner-<suffix>-<id8>}. */
  private String volume(String suffix) {
    return identity.nodeVolume(targetId, suffix);
  }

  private static String hash(String mounts) {
    try {
      byte[] digest =
          MessageDigest.getInstance("SHA-256").digest(mounts.getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(digest, 0, 6);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("no SHA-256 in this JVM", e);
    }
  }

  /**
   * Why a lease cannot run yet: the first external volume docker does not have (or could not say
   * it has); empty when every one is there. Asked with a {@code docker volume inspect}, never a
   * create.
   */
  Optional<String> missing(RunnerDocker docker) {
    for (External named : external()) {
      Optional<String> why = missing(docker, named.name(), "node volume", named.variable());
      if (why.isPresent()) {
        return why;
      }
    }
    return Optional.empty();
  }

  /** {@link #missing(RunnerDocker)} for the credential volume alone: what the login probe needs. */
  Optional<String> credentialMissing(RunnerDocker docker) {
    if (!credentialExternal()) {
      return Optional.empty();
    }
    return missing(
        docker, credential(), "node volume", identity.env(ExternalVolumes.CREDENTIAL_VOLUME));
  }

  /** Why an adopted volume cannot be mounted: it is not on the node, or docker could not say. */
  Optional<String> adoptedMissing(RunnerDocker docker, String volume) {
    return missing(docker, volume, "adopted volume", null);
  }

  /** Whether docker has a volume {@code name}; false when it has none, throws when it cannot say. */
  static boolean exists(RunnerDocker docker, String name) {
    return exists(docker, name, docker.deadline());
  }

  /** {@link #exists(RunnerDocker, String)} under a deadline of its own. */
  static boolean exists(RunnerDocker docker, String name, Duration deadline) {
    RunnerDocker.Result answered = inspect(docker, name, deadline);
    if (answered.ok() && name.equals(answered.stdout().strip())) {
      return true;
    }
    if (!answered.ok() && !answered.timedOut() && absent(answered.detail())) {
      return false;
    }
    throw new IllegalStateException(
        "docker could not say whether volume " + name + " exists: " + answered.detail());
  }

  private static Optional<String> missing(
      RunnerDocker docker, String name, String what, String variable) {
    RunnerDocker.Result answered = inspect(docker, name, docker.deadline());
    String named = variable == null ? "" : " named by " + variable;
    if (answered.ok() && name.equals(answered.stdout().strip())) {
      return Optional.empty();
    }
    if (!answered.ok() && !answered.timedOut() && absent(answered.detail())) {
      return Optional.of(what + " " + name + named + " does not exist");
    }
    return Optional.of(
        "docker could not say whether "
            + what
            + " "
            + name
            + named
            + " exists: "
            + LeaseLauncher.brief(answered.ok() ? answered.stdout() : answered.detail()));
  }

  private static RunnerDocker.Result inspect(
      RunnerDocker docker, String name, Duration deadline) {
    return docker.run(DockerArgv.volumeInspect(docker.binary(), name, "{{.Name}}"), deadline);
  }

  /** A work volume, labelled with the owner label and its work key; idempotent. */
  ContainersDriver.OpResult ensureWork(ContainersDriver driver, String workKey, Duration deadline) {
    return DockerSilence.worded(
        driver.ensureVolume(
            new VolumeSpec(work(workKey)),
            Map.of(
                identity.ownerLabel(),
                targetId,
                identity.driverNamespace() + WORK_KEY_LABEL_SUFFIX,
                workKey),
            deadline),
        "volume create",
        deadline);
  }

  /** One of the node's volumes, labelled with the runner's ownership label alone; idempotent. */
  ContainersDriver.OpResult ensureNode(ContainersDriver driver, String name, Duration deadline) {
    return DockerSilence.worded(
        driver.ensureVolume(
            new VolumeSpec(name), Map.of(identity.ownerLabel(), targetId), deadline),
        "volume create",
        deadline);
  }

  /**
   * Docker's own words for "there is no such thing". {@code docker volume rm} of a volume that was
   * never created answers {@code volume <name> not found}, not {@code no such volume}: without it a
   * node mirror reset on a node whose cache was never made retried forever and never recorded its
   * generation (found verifying qits-3004).
   */
  static boolean absent(String detail) {
    String text = detail == null ? "" : detail.toLowerCase(Locale.ROOT);
    return text.contains("no such container")
        || text.contains("no such object")
        || text.contains("no such volume")
        || VOLUME_NOT_FOUND.matcher(text).find();
  }

  private static final Pattern VOLUME_NOT_FOUND =
      Pattern.compile("\\bvolume \\S+ not found");
}
