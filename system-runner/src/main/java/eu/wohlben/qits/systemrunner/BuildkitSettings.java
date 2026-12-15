package eu.wohlben.qits.systemrunner;

import eu.wohlben.qits.runner.toolkit.RunnerIdentity;
import eu.wohlben.qits.runner.toolkit.RunnerSettings;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * The build plane's own settings, parsed by {@link Main} beside {@link ExternalVolumes} from the
 * same environment — qits-ci-runner-daemon's {@code RunnerEnv} buildkit handling, with the target's
 * prefix:
 *
 * <ul>
 *   <li>{@code QITS_SYSTEM_RUNNER_BUILDKIT_IMAGE}: the builder's image, {@value #DEFAULT_IMAGE} when
 *       unset — the same pin qits-containers' {@code qits.containers.buildkit.image} and the {@code
 *       ci-slot} image's {@code buildctl} carry;
 *   <li>{@code …_BUILDKIT_MAX_PARALLELISM}: how many build operations the builder runs at once,
 *       {@code null} when unset, and then {@link BuildPlane} renders the runner's slot total. It is
 *       not what bounds concurrent builds: the build gate below lets only {@code
 *       …_BUILDER_CONCURRENT_BUILDS} builds reach the builder at a time (qits-1807), so this only
 *       sets how far the builds the gate admitted may fan out their own stages, and it can be as
 *       high as a host likes;
 *   <li>{@code …_BUILDKIT_HTTP_REGISTRIES}: a comma list of {@code host[:port]} buildkitd speaks plain
 *       HTTP to;
 *   <li>{@code …_BUILDKIT_REGISTRY_MIRRORS}: a comma list of {@code from=to}, {@code to} may carry a
 *       path prefix. The {@code Ack}'s {@code registryMirrors} are merged over these, per source host
 *       ({@link BuildPlane#withRegistryMirrors});
 *   <li>{@code …_BUILDER_CONCURRENT_BUILDS}: an operator's cap on how many image builds the shared
 *       builder runs at once, {@code null} when unset. It only ever lowers what the node's budget
 *       gives ({@link #budget}, qits-3957). This is not buildkitd's {@code max-parallelism} — that
 *       bounds operations inside the daemon, this bounds how many CI leases are let past
 *       qits-ci-daemon's own target-wide FIFO build gate ({@code SlotPolicy.QITS_CI_BUILDER_SLOTS},
 *       qits-1807): a lease waiting at that gate does not hold the builder and does not count
 *       against buildkitd's own semaphore.
 * </ul>
 *
 * <p><b>The builder's width and memory follow the node, never a constant</b> (qits-3957, replacing
 * qits-2503's fixed {@code 1 × 8 GiB}). A node's release memory is one budget: qits-system charges
 * every image build its MB of it and sends the figure in the {@code Ack} ({@code builderMemory}).
 * The builder runs under that whole figure ({@code --memory}), and the gate lets in as many builds
 * as it holds at {@link #MEMORY_PER_BUILD} each, at least one ({@link #budget}). So a 40000 MB node
 * runs four 8 GiB builds at once and six 6000 MB ones (qits-system's {@code builderFits}), a
 * 6000 MB laptop one. The operator's cap lowers both. A node that offers no release memory (and a
 * host before qits-3957) has no budget to derive from: its builder keeps the CI builder of
 * qits-2503, the operator's width or one, × {@link #MEMORY_PER_BUILD}. The builds a lease sends
 * there run in the builder's cgroup, outside the lease's own cap; the runner reports the cap as the
 * node's {@code builderMemoryBytes} and the width as {@code builderConcurrentBuilds}.
 *
 * <p>Every registry is checked against its charset here because it is rendered inside a TOML string:
 * a quote or a newline in it would be configuration nobody wrote. An invalid value is a refusal to
 * start ({@code RunnerExit.MISCONFIGURED}) naming the variable.
 *
 * <p>There is no state-volume override, unlike the CI runner's {@code
 * QITS_CI_RUNNER_BUILDKIT_STATE_VOLUME}: the state volume is always the derived {@code
 * qits-system-runner-buildkitd-state-<id8>}, so no setting can point this runner at {@code
 * qits-buildkitd-state}.
 */
record BuildkitSettings(
    String image,
    Integer maxParallelism,
    Integer concurrentBuilds,
    List<String> httpRegistries,
    List<String> registryMirrors) {

  static final String BUILDKIT_IMAGE = "BUILDKIT_IMAGE";
  static final String BUILDKIT_MAX_PARALLELISM = "BUILDKIT_MAX_PARALLELISM";
  static final String BUILDER_CONCURRENT_BUILDS = "BUILDER_CONCURRENT_BUILDS";
  static final String BUILDKIT_HTTP_REGISTRIES = "BUILDKIT_HTTP_REGISTRIES";
  static final String BUILDKIT_REGISTRY_MIRRORS = "BUILDKIT_REGISTRY_MIRRORS";

  /** The builder image when none is named. Bump it with qits-containers' and the ci-slot image's. */
  static final String DEFAULT_IMAGE = "moby/buildkit:v0.33.0";

  /**
   * The room one image build needs on the shared builder (qits-2503), and so how many builds a
   * budget admits at once (qits-3957): the estate's largest
   * native-image {@code RUN}, qits-projects-service's under {@code
   * -Dquarkus.native.native-image-xmx=6g} (its embedded SPA outgrew 4g), plus 2 GiB for
   * native-image's off-heap and the maven beside it. 6 GiB, the first figure, was the heap alone
   * and starved that build ({@code cannot allocate memory}); raise this with the largest heap.
   */
  static final long MEMORY_PER_BUILD = 8L * 1024 * 1024 * 1024;

  /** A registry as buildkitd.toml names it: {@code host[:port]}. */
  static final Pattern REGISTRY = Pattern.compile("[A-Za-z0-9][A-Za-z0-9.-]{0,252}(:[0-9]{1,5})?");

  /** A mirror target may carry a path prefix ({@code mirror:8080/hub}). */
  static final Pattern MIRROR_TARGET =
      Pattern.compile("[A-Za-z0-9][A-Za-z0-9.-]{0,252}(:[0-9]{1,5})?(/[A-Za-z0-9._-]+)*");

  private static final Pattern IMAGE = Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9._:/@+-]{0,511}");

  /**
   * Nothing named: the default image, no explicit parallelism — derived from the runner's slot
   * total at render time — and no registry configuration.
   */
  static final BuildkitSettings DEFAULTS =
      new BuildkitSettings(DEFAULT_IMAGE, null, null, List.of(), List.of());

  BuildkitSettings {
    httpRegistries = List.copyOf(httpRegistries);
    registryMirrors = List.copyOf(registryMirrors);
  }

  /** One mebibyte: qits-system counts release memory in these. */
  static final long MB = 1024L * 1024L;

  /**
   * What the builder may take and how many builds its gate lets on at once (qits-3957).
   *
   * @param memoryBytes the builder's {@code --memory}
   * @param width the build gate's width, {@code QITS_CI_BUILDER_SLOTS}; at least one
   */
  record Budget(long memoryBytes, int width) {}

  /**
   * The builder's budget on a node that offers {@code releaseMemoryMb} of release memory (qits-3957):
   * the whole figure, and as many {@link #MEMORY_PER_BUILD} builds as it holds, at least one. The
   * operator's {@code …_BUILDER_CONCURRENT_BUILDS} caps the width, and the memory at that many
   * builds. Null or not positive — no release memory, or a host before qits-3957 — is qits-2503's
   * builder: the operator's width or one, × {@link #MEMORY_PER_BUILD}.
   */
  Budget budget(Integer releaseMemoryMb) {
    if (releaseMemoryMb == null || releaseMemoryMb <= 0) {
      int width = concurrentBuilds == null ? 1 : concurrentBuilds;
      return new Budget(width * MEMORY_PER_BUILD, width);
    }
    long memory = releaseMemoryMb * MB;
    int width = (int) Math.max(1, Math.min(Integer.MAX_VALUE, memory / MEMORY_PER_BUILD));
    if (concurrentBuilds != null && concurrentBuilds < width) {
      width = concurrentBuilds;
      memory = Math.min(memory, width * MEMORY_PER_BUILD);
    }
    return new Budget(memory, width);
  }

  /**
   * The four out of {@code env}; {@code null} and blank both mean unset.
   *
   * @throws RunnerSettings.Invalid naming the variable when a value is malformed
   */
  static BuildkitSettings parse(RunnerIdentity identity, Function<String, String> env)
      throws RunnerSettings.Invalid {
    String imageVar = identity.env(BUILDKIT_IMAGE);
    String image = env.apply(imageVar);
    if (blank(image)) {
      image = DEFAULT_IMAGE;
    } else {
      image = image.strip();
      if (!IMAGE.matcher(image).matches()) {
        throw new RunnerSettings.Invalid(imageVar + " is not an image reference: '" + image + "'");
      }
    }
    String parallelismVar = identity.env(BUILDKIT_MAX_PARALLELISM);
    String rawParallelism = env.apply(parallelismVar);
    Integer parallelism = null;
    if (!blank(rawParallelism)) {
      int parsed;
      try {
        parsed = Integer.parseInt(rawParallelism.strip());
      } catch (NumberFormatException e) {
        parsed = 0;
      }
      if (parsed < 1) {
        throw new RunnerSettings.Invalid(
            parallelismVar + " is not a positive integer: '" + rawParallelism.strip() + "'");
      }
      parallelism = parsed;
    }
    String concurrentBuildsVar = identity.env(BUILDER_CONCURRENT_BUILDS);
    String rawConcurrentBuilds = env.apply(concurrentBuildsVar);
    Integer concurrentBuilds = null;
    if (!blank(rawConcurrentBuilds)) {
      int parsed;
      try {
        parsed = Integer.parseInt(rawConcurrentBuilds.strip());
      } catch (NumberFormatException e) {
        parsed = 0;
      }
      if (parsed < 1) {
        throw new RunnerSettings.Invalid(
            concurrentBuildsVar
                + " is not a positive integer: '"
                + rawConcurrentBuilds.strip()
                + "'");
      }
      concurrentBuilds = parsed;
    }
    return new BuildkitSettings(
        image,
        parallelism,
        concurrentBuilds,
        httpRegistries(identity.env(BUILDKIT_HTTP_REGISTRIES), env),
        mirrors(identity.env(BUILDKIT_REGISTRY_MIRRORS), env));
  }

  private static List<String> httpRegistries(String variable, Function<String, String> env)
      throws RunnerSettings.Invalid {
    List<String> registries = new ArrayList<>();
    for (String item : items(env.apply(variable))) {
      if (!REGISTRY.matcher(item).matches()) {
        throw new RunnerSettings.Invalid(
            variable + " has an entry that is not host[:port]: '" + item + "'");
      }
      registries.add(item);
    }
    return registries;
  }

  private static List<String> mirrors(String variable, Function<String, String> env)
      throws RunnerSettings.Invalid {
    List<String> mirrors = new ArrayList<>();
    for (String item : items(env.apply(variable))) {
      if (!mirror(item)) {
        throw new RunnerSettings.Invalid(
            variable + " has an entry that is not from=to: '" + item + "'");
      }
      mirrors.add(item);
    }
    return mirrors;
  }

  /** Whether {@code pair} is {@code from=to} with both sides in their charsets. */
  static boolean mirror(String pair) {
    int split = pair.indexOf('=');
    return split > 0
        && REGISTRY.matcher(pair.substring(0, split)).matches()
        && MIRROR_TARGET.matcher(pair.substring(split + 1)).matches();
  }

  private static List<String> items(String value) {
    List<String> items = new ArrayList<>();
    if (blank(value)) {
      return items;
    }
    for (String item : value.split(",")) {
      if (!item.isBlank()) {
        items.add(item.strip());
      }
    }
    return items;
  }

  private static boolean blank(String value) {
    return value == null || value.isBlank();
  }
}
