package eu.wohlben.qits.systemrunner;

import eu.wohlben.qits.containers.driver.docker.DockerArgv;
import eu.wohlben.qits.runner.toolkit.HousekeepingContext;
import eu.wohlben.qits.runner.toolkit.HousekeepingPass;
import eu.wohlben.qits.runner.toolkit.RunnerDocker;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;
import org.jboss.logging.Logger;

/**
 * Platform images this node no longer needs. An image is in scope when its repository is one of
 * these:
 *
 * <ul>
 *   <li>the repository of a current image — the latest {@code estate}'s spec images and {@code
 *       warmImages}, and the {@code Ack}'s {@code probeImage};
 *   <li>under one of the {@code Ack}'s slot image prefixes ({@code slotImages}: workspace,
 *       desk, release), whether or not this node runs such leases now (qits-3545). A node
 *       whose desk slots went to 0 kept its last project-agent image for good before;
 *   <li>the node mirror's repository ({@code nodeMirror.image}) and the runner's own repository,
 *       whose tags other than the running ones nothing else removed — the toolkit's {@code
 *       RunnerImagesPass} removes the runner's tags, but no {@code <none>} row.
 * </ul>
 *
 * <p>The last two only inside the platform's registry: a repository must start with {@code
 * <host>/<namespace>/} of one of the slot prefixes ({@code registry.qits.<d>/qits/}). An image
 * outside it is never looked at.
 *
 * <p>An in-scope image goes when it is not current — the current images, the mirror's image and
 * the runner's own — and no container, running or stopped, this runner's or anybody's, was created
 * from it. Every workspace and project-agent release leaves one behind on every node, and nothing
 * else removes it. qits-projects-desk-runner-daemon's {@code DeskImagesPass}, keeping a set rather
 * than one image.
 *
 * <p><b>{@code <none>} rows.</b> On the containerd image store, a repository row with tag {@code
 * <none>} is an image only its digest names. {@code docker image prune} does not remove it, and the
 * laptop target kept a 3.35 GB release-tools and a 3.32 GB ci-slot image that way (qits-3545). Such
 * a row is removed by its id, unless the same id has a tag somewhere: then the tagged row is the
 * one to handle, and {@code image rm <id>} without {@code -f} would refuse anyway.
 *
 * <p>The three belts of the toolkit's {@code RunnerImages}, for the same reasons: a kept image is
 * skipped by reference and by id; an image some container uses is skipped by {@code docker ps -a
 * --filter ancestor=}; and {@code docker image rm} without {@code -f} refuses one a container uses
 * anyway. Never {@code system prune}, never {@code image prune -a}. Nothing is in scope until an
 * {@code estate} has been taken (qits-2513): the toolkit starts housekeeping right after the first
 * {@code Ack}, before the first estate, and until then the probe image alone would be the only
 * "current" image, so a pass run in that gap could remove images the coming estate is about to keep
 * warm or run.
 */
final class LeaseImagesPass implements HousekeepingPass {

  /**
   * What the pass may look at and what it keeps.
   *
   * @param keep the image references kept: the current images, the mirror's and the runner's own
   * @param repositories the repositories in scope by name
   * @param prefixes the slot image prefixes: a repository that starts with one is in scope
   */
  record Scope(Set<String> keep, Set<String> repositories, List<String> prefixes) {

    /** Nothing in scope: no estate yet. */
    static final Scope NONE = new Scope(Set.of(), Set.of(), List.of());

    /** The scope before qits-3545: the current images and their repositories only. */
    static Scope ofCurrent(Set<String> current) {
      return of(current, List.of(), List.of());
    }

    /**
     * The scope for {@code current} images, the {@code Ack}'s {@code slotPrefixes} and the {@code
     * platformImages} (the mirror's, the runner's own). {@link #NONE} while {@code current} is
     * empty. Blank and null entries are skipped. A slot prefix or a platform image outside the
     * platform's registry — no {@code <host>/<namespace>/} root that a slot prefix names — adds
     * nothing to the scope; a platform image is kept all the same.
     */
    static Scope of(
        Collection<String> current,
        Collection<String> slotPrefixes,
        Collection<String> platformImages) {
      Set<String> keep = new LinkedHashSet<>();
      current.stream().filter(LeaseImagesPass::named).map(String::strip).forEach(keep::add);
      if (keep.isEmpty()) {
        return NONE;
      }
      Set<String> repositories = new LinkedHashSet<>();
      keep.forEach(image -> repositories.add(repository(image)));
      Set<String> roots = new LinkedHashSet<>();
      List<String> prefixes = new ArrayList<>();
      for (String prefix : slotPrefixes) {
        if (!named(prefix)) {
          continue;
        }
        String root = root(prefix.strip());
        if (root != null) {
          roots.add(root);
          prefixes.add(prefix.strip());
        }
      }
      for (String image : platformImages) {
        if (!named(image)) {
          continue;
        }
        keep.add(image.strip());
        String repository = repository(image.strip());
        if (roots.stream().anyMatch(repository::startsWith)) {
          repositories.add(repository);
        }
      }
      return new Scope(Set.copyOf(keep), Set.copyOf(repositories), List.copyOf(prefixes));
    }

    /**
     * A repository named in scope, or one a slot prefix names: the prefix itself, or below it at a
     * name boundary. {@code …/qits/workspace} covers {@code …/qits/workspace} and {@code
     * …/qits/workspace/x}, never {@code …/qits/workspaces}; a prefix that ends in {@code -} or
     * {@code /}, such as {@code …/qits/workspace-}, is a partial name and covers what starts with it.
     */
    boolean covers(String repository) {
      return repositories.contains(repository)
          || prefixes.stream().anyMatch(prefix -> under(repository, prefix));
    }

    private static boolean under(String repository, String prefix) {
      if (repository.equals(prefix)) {
        return true;
      }
      boolean partial = prefix.endsWith("-") || prefix.endsWith("/");
      return repository.startsWith(partial ? prefix : prefix + "/");
    }
  }

  private final RunnerDocker docker;
  private final Supplier<Scope> scope;

  /**
   * @param scope what the pass looks at and keeps; {@link Scope#NONE} until an estate has been
   *     taken (qits-2513), so a pass that runs between the {@code Ack} and the first estate removes
   *     nothing
   */
  LeaseImagesPass(Supplier<Scope> scope, RunnerDocker docker) {
    this.docker = docker;
    this.scope = scope;
  }

  /** The pass before qits-3545: only the repositories of {@code currentImages}. */
  LeaseImagesPass(RunnerDocker docker, Supplier<Set<String>> currentImages) {
    this(() -> Scope.ofCurrent(currentImages.get()), docker);
  }

  @Override
  public String name() {
    return "lease-images";
  }

  @Override
  public void run(HousekeepingContext context) {
    sweep(context.log());
  }

  /**
   * The pass itself, logging to {@code log}: the housekeeping's, every 6 hours, and on the
   * platform host also right after a pull succeeded (qits-4266, {@code
   * SystemRunnerDomain#afterPull}), so the image a new version superseded goes at once.
   *
   * @return how many images it removed
   */
  int sweep(Logger log) {
    Scope now = scope.get();
    if (now.keep().isEmpty()) {
      return 0;
    }
    Set<String> keepIds = new HashSet<>();
    for (String image : now.keep()) {
      RunnerDocker.Result id;
      try {
        id = docker.run(DockerArgv.imageInspectFormat(docker.binary(), image, "{{.Id}}"));
      } catch (IllegalArgumentException notAnImage) {
        log.warnf("system-runner ignored an image reference: %s", notAnImage.getMessage());
        continue;
      }
      if (id.ok() && !id.stdout().isBlank()) {
        keepIds.add(id.stdout().strip());
      }
    }
    RunnerDocker.Result listed =
        docker.run(DockerArgv.imageLs(docker.binary(), "{{.Repository}}:{{.Tag}}|{{.ID}}"));
    if (!listed.ok() || listed.stdoutTruncated()) {
      log.warnf("system-runner could not list the node's images: %s", listed.detail());
      return 0;
    }
    List<String[]> rows = new ArrayList<>();
    Set<String> taggedIds = new HashSet<>();
    for (String line : listed.stdout().split("\\R")) {
      String[] fields = line.strip().split("\\|", -1);
      if (fields.length < 2) {
        continue;
      }
      String ref = fields[0].strip();
      String id = fields[1].strip();
      if (ref.lastIndexOf(':') <= 0 || id.isEmpty()) {
        continue;
      }
      rows.add(new String[] {ref, id});
      if (!ref.endsWith(":<none>")) {
        taggedIds.add(id);
      }
    }
    int removed = 0;
    for (String[] row : rows) {
      String ref = row[0];
      String id = row[1];
      String repository = ref.substring(0, ref.lastIndexOf(':'));
      if (repository.equals("<none>") || !now.covers(repository)) {
        continue;
      }
      if (now.keep().contains(ref) || keepIds.stream().anyMatch(keep -> sameImage(id, keep))) {
        continue;
      }
      boolean untagged = ref.endsWith(":<none>");
      if (untagged && taggedIds.stream().anyMatch(tagged -> sameImage(id, tagged))) {
        continue;
      }
      if (remove(log, ref, id, untagged)) {
        removed++;
      }
    }
    if (removed > 0) {
      log.infof("system-runner removed %d old platform image(s)", removed);
    }
    return removed;
  }

  /** Remove {@code ref}, or for an untagged row the image {@code id}, if no container uses it. */
  private boolean remove(Logger log, String ref, String id, boolean untagged) {
    try {
      RunnerDocker.Result users = docker.run(DockerArgv.psAncestor(docker.binary(), id));
      if (!users.ok()) {
        log.warnf("system-runner left %s: could not ask which containers use it", ref);
        return false;
      }
      if (!users.stdout().isBlank()) {
        return false;
      }
      RunnerDocker.Result gone =
          docker.run(
              untagged
                  ? DockerArgv.imageRm(docker.binary(), id)
                  : DockerArgv.imageRmRefs(docker.binary(), List.of(ref)));
      if (!gone.ok()) {
        log.warnf("system-runner could not remove %s: %s", ref, gone.detail());
        return false;
      }
      log.infof("system-runner removed %s %s (an old platform image)", ref, id);
      return true;
    } catch (IllegalArgumentException notAnImage) {
      log.warnf("system-runner ignored an image reference: %s", notAnImage.getMessage());
      return false;
    }
  }

  /** {@code registry.qits.<d>/qits/workspace} of {@code registry.qits.<d>/qits/workspace:<tag>}. */
  static String repository(String image) {
    int at = image.indexOf('@');
    String named = at >= 0 ? image.substring(0, at) : image;
    int colon = named.lastIndexOf(':');
    int slash = named.lastIndexOf('/');
    return colon > slash ? named.substring(0, colon) : named;
  }

  /**
   * {@code registry.qits.<d>/qits/} of {@code registry.qits.<d>/qits/build-images}: the host and
   * the first path segment, with the slash after it. Null when the prefix has no such root.
   */
  static String root(String prefix) {
    int first = prefix.indexOf('/');
    int second = first < 0 ? -1 : prefix.indexOf('/', first + 1);
    if (first <= 0 || second <= first + 1) {
      return null;
    }
    return prefix.substring(0, second + 1);
  }

  private static boolean named(String value) {
    return value != null && !value.isBlank();
  }

  /** Two image ids, either possibly without its {@code sha256:} prefix or truncated. */
  static boolean sameImage(String a, String b) {
    String x = a.startsWith("sha256:") ? a.substring(7) : a;
    String y = b.startsWith("sha256:") ? b.substring(7) : b;
    return !x.isEmpty() && !y.isEmpty() && (x.startsWith(y) || y.startsWith(x));
  }
}
