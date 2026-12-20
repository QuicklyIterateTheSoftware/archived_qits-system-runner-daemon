package eu.wohlben.qits.systemrunner;

import eu.wohlben.qits.containers.driver.ContainersDriver.ImageSummary;
import eu.wohlben.qits.containers.driver.docker.DockerArgv;
import eu.wohlben.qits.containers.driver.docker.ExecArgv;
import eu.wohlben.qits.containers.driver.gc.ImageKeepRules;
import eu.wohlben.qits.runner.toolkit.DockerCommand;
import eu.wohlben.qits.runner.toolkit.RunnerDocker;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The host cleanups (qits-4261): the {@code GC_IMAGES}, {@code GC_VOLUMES} and {@code
 * GC_BUILD_CACHE} docker ops and the scheduled {@link HostCleanupPass}. What the retired
 * qits-containers-service did for the platform host alone ({@code POST /containers/api/gc/{images,volumes,build-cache}}),
 * on every target's own node, with its decisions and its report shapes.
 *
 * <p><b>These are the only node-wide removals the runner makes</b>, beside the toolkit's
 * dangling-image prune: every other op and pass selects by the runner's own label or a name it
 * derived. So each is bounded twice — by its own rule, and by the target's {@link Scope}:
 *
 * <ul>
 *   <li><b>images</b>: every image ({@code docker image ls --all}) no container, running or stopped,
 *       names ({@code docker ps -a}), the runner does not use itself ({@code PROTECTED}: its
 *       estate's images, the mirror's, the builder's, its own), the request did not pin and that is
 *       older than {@code minAge} — qits-containers-driver's {@link ImageKeepRules}, so every
 *       embedder decides the same way. A dangling image is removed by its id, a tagged one by every
 *       tag that names it, never forced, so docker's own in-use refusal is the last belt. On {@link
 *       Scope#OWN} only a {@code DANGLING} one goes; an {@code UNPINNED} one is kept {@code
 *       OUT_OF_SCOPE}.
 *   <li><b>volumes</b>: an anonymous volume — docker's 64-hex name, or its {@code
 *       com.docker.volume.anonymous} label — no container mounts ({@code dangling=true}) and older
 *       than {@code minAge}. A named volume is never removed here. On {@link Scope#OWN} nothing
 *       goes: every volume is kept {@code OUT_OF_SCOPE}.
 *   <li><b>build cache</b>, on every target: docker's builder cache down to {@code keepStorageBytes}
 *       and the runner's own buildkitd's ({@link BuildPlane}; it keeps its own content store) down
 *       to the same, and on {@link Scope#NODE} each {@code buildx_buildkit_*} builder's down to
 *       {@code builderKeepStorageBytes}. Neither ever empties a cache.
 * </ul>
 *
 * <p><b>A missing value is never the destructive one.</b> A missing request or {@code dryRun} is a
 * dry run; a missing {@code minAge} is {@link #DEFAULT_IMAGE_MIN_AGE} or {@link
 * #DEFAULT_VOLUME_MIN_AGE} (an explicit {@code PT0S} protects nothing by age); a missing {@code
 * keepStorageBytes} is {@link #DEFAULT_KEEP_STORAGE_BYTES}, qits-orchestrator's figure, and a
 * missing {@code builderKeepStorageBytes} is the {@code keepStorageBytes} (qits-containers'
 * rule). A dry run decides, asks docker for nothing that removes, and reports what a real run
 * would remove.
 *
 * <p>Every listing and prune runs under {@value #GC_SECONDS}s: docker walks the whole store to
 * answer. A deadline kills the CLI, never the daemon's work. Nothing here throws on docker's
 * account: a listing docker did not answer whole is a {@link Report#failed}, one removal docker
 * refused is that item's {@code failed} row.
 */
final class HostCleanup {

  /** The target's host-cleanup setting, from the latest estate; anything unknown is OWN. */
  enum Scope {
    OWN,
    NODE;

    static Scope of(String value) {
      return value != null && value.strip().equalsIgnoreCase("NODE") ? NODE : OWN;
    }
  }

  /** A report, or why there is none: {@code detail} for docker, {@code refused} for the request. */
  record Report(JsonObject body, String failure, boolean refused) {

    static Report ok(JsonObject body) {
      return new Report(body, null, false);
    }

    static Report failed(String why) {
      return new Report(null, why, false);
    }

    static Report refused(String why) {
      return new Report(null, why, true);
    }

    boolean isOk() {
      return body != null;
    }
  }

  /** Every listing's and prune's deadline: each walks the node's whole store. */
  static final int GC_SECONDS = 600;

  /** An image younger than this is kept when the request names no {@code minAge}. */
  static final Duration DEFAULT_IMAGE_MIN_AGE = Duration.ofHours(6);

  /** An anonymous volume younger than this is kept when the request names no {@code minAge}. */
  static final Duration DEFAULT_VOLUME_MIN_AGE = Duration.ofHours(1);

  /** qits-orchestrator's build-cache keep-storage, 10 GiB, for a request that names none. */
  static final long DEFAULT_KEEP_STORAGE_BYTES = 10L * 1024 * 1024 * 1024;

  static final String IN_USE = "IN_USE";
  static final String PROTECTED = "PROTECTED";
  static final String PINNED = "PINNED";
  static final String TOO_YOUNG = "TOO_YOUNG";
  static final String OUT_OF_SCOPE = "OUT_OF_SCOPE";
  static final String DANGLING = "DANGLING";
  static final String UNPINNED = "UNPINNED";
  static final String NAMED = "NAMED";
  static final String ANONYMOUS_UNUSED = "ANONYMOUS_UNUSED";

  /** The label docker 23+ gives a volume it made for a container that named none. */
  static final String ANONYMOUS_LABEL = "com.docker.volume.anonymous";

  private static final Pattern ANONYMOUS_NAME = Pattern.compile("^[0-9a-f]{64}$");

  private static final Pattern SIZE = Pattern.compile("^\\s*([0-9]+(?:\\.[0-9]+)?)\\s*([a-zA-Z]*)");

  private static final Pattern IMAGE_CREATED =
      Pattern.compile("^(\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2} [+-]\\d{4})");

  private static final DateTimeFormatter IMAGE_CREATED_FORMAT =
      DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss Z", Locale.ROOT);

  private static final Set<String> SUMMARY_KEYS =
      Set.of("total reclaimed space", "total", "reclaimable", "shared", "private");

  private static final int ERROR_CHARS = 500;

  private final String targetId;
  private final DockerCommand docker;
  private final Supplier<Scope> scope;
  private final Supplier<Set<String>> protectedImages;
  private final Supplier<Optional<String>> ownBuilder;
  private final Clock clock;

  /**
   * @param scope the target's setting now — the latest estate's, {@link Scope#OWN} before one
   * @param protectedImages the image references the runner itself uses, kept {@code PROTECTED}
   * @param ownBuilder the runner's own buildkitd container's name while there is one
   */
  HostCleanup(
      String targetId,
      DockerCommand docker,
      Supplier<Scope> scope,
      Supplier<Set<String>> protectedImages,
      Supplier<Optional<String>> ownBuilder,
      Clock clock) {
    this.targetId = targetId;
    this.docker = docker;
    this.scope = scope;
    this.protectedImages = protectedImages;
    this.ownBuilder = ownBuilder;
    this.clock = clock;
  }

  /** A cleanup that protects nothing of its own, has no builder and is always OWN. */
  static HostCleanup ownOnly(String targetId, DockerCommand docker) {
    return new HostCleanup(
        targetId, docker, () -> Scope.OWN, Set::of, Optional::empty, Clock.systemUTC());
  }

  Scope scope() {
    Scope now = scope.get();
    return now == null ? Scope.OWN : now;
  }

  // --- the requests ------------------------------------------------------------------------------

  /** {@code GC_IMAGES} for a request body as the frame carries it. */
  Report images(String gc) {
    JsonObject body;
    Duration minAge;
    try {
      body = body(gc);
      minAge = minAge(body, DEFAULT_IMAGE_MIN_AGE);
    } catch (IllegalArgumentException malformed) {
      return Report.refused(malformed.getMessage());
    }
    return images(
        dryRun(body), minAge, strings(body.getValue("keep")), strings(body.getValue("keepPrefixes")));
  }

  /** {@code GC_VOLUMES} for a request body as the frame carries it. */
  Report volumes(String gc) {
    try {
      JsonObject body = body(gc);
      return volumes(dryRun(body), minAge(body, DEFAULT_VOLUME_MIN_AGE));
    } catch (IllegalArgumentException malformed) {
      return Report.refused(malformed.getMessage());
    }
  }

  /** {@code GC_BUILD_CACHE} for a request body as the frame carries it. */
  Report buildCache(String gc) {
    long keep;
    long builderKeep;
    boolean dryRun;
    try {
      JsonObject body = body(gc);
      dryRun = dryRun(body);
      keep = bytes(body, "keepStorageBytes", DEFAULT_KEEP_STORAGE_BYTES);
      builderKeep = bytes(body, "builderKeepStorageBytes", keep);
    } catch (IllegalArgumentException malformed) {
      return Report.refused(malformed.getMessage());
    }
    return buildCache(dryRun, keep, builderKeep);
  }

  // --- images ------------------------------------------------------------------------------------

  Report images(boolean dryRun, Duration minAge, List<String> keep, List<String> keepPrefixes) {
    Scope applied = scope();
    // The protecting listing first: without it whole there is no safe candidate set.
    RunnerDocker.Result users = docker.run(DockerArgv.psImageReferences(docker.binary()), gcDeadline());
    String unread = unread(users, "docker ps -a");
    if (unread != null) {
      return Report.failed(unread);
    }
    Set<String> inUse = new LinkedHashSet<>(lines(users.stdout()));
    RunnerDocker.Result listed = docker.run(DockerArgv.imageLs(docker.binary()), gcDeadline());
    unread = unread(listed, "docker image ls");
    if (unread != null) {
      return Report.failed(unread);
    }
    List<ImageSummary> images = readImages(listed.stdout());
    Instant youngest = youngest(minAge);
    ImageKeepRules.Inputs inputs =
        new ImageKeepRules.Inputs(
            inUse,
            Set.copyOf(protectedImages.get()),
            ImageKeepRules.clean(keep),
            ImageKeepRules.clean(keepPrefixes),
            youngest);
    JsonArray removed = new JsonArray();
    JsonArray kept = new JsonArray();
    JsonArray failed = new JsonArray();
    long bytes = 0;
    for (ImageSummary image : images) {
      String reason = ImageKeepRules.whyKeep(image, inputs).map(Enum::name).orElse(null);
      if (reason == null) {
        ImageKeepRules.Removal removal = ImageKeepRules.removal(image);
        if (removal == ImageKeepRules.Removal.UNPINNED && applied == Scope.OWN) {
          reason = OUT_OF_SCOPE;
        } else if (dryRun) {
          removed.add(imageOutcome(image, removal.name()));
          bytes += image.sizeBytes();
          continue;
        } else {
          String refused = removeImage(image);
          if (refused == null) {
            removed.add(imageOutcome(image, removal.name()));
            bytes += image.sizeBytes();
          } else {
            failed.add(
                new JsonObject()
                    .put("id", image.id())
                    .put("tags", new JsonArray(image.tags()))
                    .put("error", brief(refused)));
          }
          continue;
        }
      }
      kept.add(imageOutcome(image, reason));
    }
    JsonObject report =
        head(applied)
            .put("dryRun", dryRun)
            .put("examined", images.size())
            .put("bytesReclaimed", bytes)
            .put("removed", removed)
            .put("kept", kept)
            .put("failed", failed);
    return Report.ok(report);
  }

  /** Null when gone; docker's words when it refused. Dangling by id, tagged by every tag. */
  private String removeImage(ImageSummary image) {
    try {
      RunnerDocker.Result gone =
          docker.run(
              image.tags().isEmpty()
                  ? DockerArgv.imageRm(docker.binary(), image.id())
                  : DockerArgv.imageRmRefs(docker.binary(), image.tags()),
              gcDeadline());
      return gone.ok() ? null : gone.detail();
    } catch (IllegalArgumentException notAnImage) {
      return notAnImage.getMessage();
    }
  }

  private static JsonObject imageOutcome(ImageSummary image, String reason) {
    return new JsonObject()
        .put("id", image.id())
        .put("tags", new JsonArray(image.tags()))
        .put("sizeBytes", image.sizeBytes())
        .put("reason", reason);
  }

  /** {@link DockerArgv#IMAGE_FORMAT} lines, folded per id: an image no line tagged is dangling. */
  static List<ImageSummary> readImages(String output) {
    Map<String, List<String>> tags = new LinkedHashMap<>();
    Map<String, Long> sizes = new LinkedHashMap<>();
    Map<String, Instant> created = new LinkedHashMap<>();
    for (String line : lines(output)) {
      String[] fields = line.split("\\|", 5);
      if (fields.length < 5 || fields[0].isBlank()) {
        continue;
      }
      String id = fields[0].strip();
      if (!tags.containsKey(id)) {
        tags.put(id, new ArrayList<>());
        sizes.put(id, sizeBytes(fields[4]));
        created.put(id, imageCreatedAt(fields[3]));
      }
      String repository = fields[1].strip();
      String tag = fields[2].strip();
      if (!repository.isEmpty()
          && !repository.equals("<none>")
          && !tag.isEmpty()
          && !tag.equals("<none>")
          && !tags.get(id).contains(repository + ":" + tag)) {
        tags.get(id).add(repository + ":" + tag);
      }
    }
    List<ImageSummary> images = new ArrayList<>();
    tags.forEach(
        (id, t) -> images.add(new ImageSummary(id, List.copyOf(t), sizes.get(id), created.get(id))));
    return images;
  }

  // --- volumes -----------------------------------------------------------------------------------

  Report volumes(boolean dryRun, Duration minAge) {
    Scope applied = scope();
    RunnerDocker.Result all =
        docker.run(DockerArgv.volumeLs(docker.binary(), "{{.Name}}"), gcDeadline());
    String unread = unread(all, "docker volume ls");
    if (unread != null) {
      return Report.failed(unread);
    }
    List<String> names = lines(all.stdout());
    JsonArray removed = new JsonArray();
    JsonArray kept = new JsonArray();
    JsonArray failed = new JsonArray();
    if (applied == Scope.OWN) {
      names.forEach(name -> kept.add(volumeOutcome(name, OUT_OF_SCOPE)));
      return Report.ok(volumeReport(applied, dryRun, names.size(), removed, kept, failed));
    }
    RunnerDocker.Result dangling =
        docker.run(
            DockerArgv.volumeLs(
                docker.binary(), List.of("dangling=true"), "{{.Name}}|{{.Labels}}"),
            gcDeadline());
    unread = unread(dangling, "docker volume ls --filter dangling=true");
    if (unread != null) {
      return Report.failed(unread);
    }
    Map<String, Boolean> unmounted = new LinkedHashMap<>();
    for (String line : lines(dangling.stdout())) {
      int bar = line.indexOf('|');
      String name = bar < 0 ? line : line.substring(0, bar);
      String labels = bar < 0 ? "" : line.substring(bar + 1);
      unmounted.put(name.strip(), anonymous(name.strip(), labels));
    }
    Instant youngest = youngest(minAge);
    for (String name : names) {
      Boolean anonymous = unmounted.get(name);
      if (anonymous == null) {
        kept.add(volumeOutcome(name, IN_USE));
        continue;
      }
      if (!anonymous) {
        kept.add(volumeOutcome(name, NAMED));
        continue;
      }
      if (youngest != null) {
        RunnerDocker.Result detail;
        try {
          detail = docker.run(DockerArgv.volumeInspectDetail(docker.binary(), name), gcDeadline());
        } catch (IllegalArgumentException notAName) {
          failed.add(volumeFailure(name, notAName.getMessage()));
          continue;
        }
        if (!detail.ok()) {
          failed.add(volumeFailure(name, detail.detail()));
          continue;
        }
        Instant createdAt = volumeCreatedAt(lines(detail.stdout()));
        if (createdAt != null && createdAt.isAfter(youngest)) {
          kept.add(volumeOutcome(name, TOO_YOUNG));
          continue;
        }
      }
      if (dryRun) {
        removed.add(volumeOutcome(name, ANONYMOUS_UNUSED));
        continue;
      }
      RunnerDocker.Result gone = docker.run(DockerArgv.volumeRm(docker.binary(), name), gcDeadline());
      if (gone.ok()) {
        removed.add(volumeOutcome(name, ANONYMOUS_UNUSED));
      } else {
        failed.add(volumeFailure(name, gone.detail()));
      }
    }
    return Report.ok(volumeReport(applied, dryRun, names.size(), removed, kept, failed));
  }

  /** Docker's 64-hex name, or its anonymous label among {@code {{.Labels}}}' {@code k=v,…}. */
  static boolean anonymous(String name, String labels) {
    if (ANONYMOUS_NAME.matcher(name).matches()) {
      return true;
    }
    for (String label : labels.split(",")) {
      String key = label.contains("=") ? label.substring(0, label.indexOf('=')) : label;
      if (key.strip().equals(ANONYMOUS_LABEL)) {
        return true;
      }
    }
    return false;
  }

  private JsonObject volumeReport(
      Scope applied, boolean dryRun, int examined, JsonArray removed, JsonArray kept, JsonArray failed) {
    return head(applied)
        .put("dryRun", dryRun)
        .put("examined", examined)
        .put("removedByReason", byReason(removed))
        .put("keptByReason", byReason(kept))
        .put("removed", removed)
        .put("kept", kept)
        .put("failed", failed);
  }

  private static JsonObject byReason(JsonArray outcomes) {
    Map<String, Integer> counts = new TreeMap<>();
    for (int i = 0; i < outcomes.size(); i++) {
      counts.merge(outcomes.getJsonObject(i).getString("reason"), 1, Integer::sum);
    }
    return new JsonObject(new LinkedHashMap<>(counts));
  }

  private static JsonObject volumeOutcome(String name, String reason) {
    return new JsonObject().put("name", name).put("reason", reason);
  }

  private static JsonObject volumeFailure(String name, String error) {
    return new JsonObject().put("name", name).put("error", brief(error));
  }

  /** {@link DockerArgv#VOLUME_DETAIL_FORMAT}'s first line, RFC 3339; null when unreadable. */
  private static Instant volumeCreatedAt(List<String> lines) {
    if (lines.isEmpty()) {
      return null;
    }
    try {
      return OffsetDateTime.parse(lines.getFirst()).toInstant();
    } catch (DateTimeParseException unreadable) {
      return null;
    }
  }

  // --- build cache -------------------------------------------------------------------------------

  Report buildCache(boolean dryRun, long keepStorageBytes, long builderKeepStorageBytes) {
    Scope applied = scope();
    JsonObject host;
    try {
      host =
          cache(
              dryRun
                  ? DockerArgv.buildxDu(docker.binary())
                  : DockerArgv.builderPrune(docker.binary(), keepStorageBytes),
              dryRun);
    } catch (IllegalArgumentException refused) {
      return Report.refused(refused.getMessage());
    }
    JsonArray builders = new JsonArray();
    Optional<String> own = ownBuilder.get();
    if (own.isPresent()) {
      List<String> command =
          dryRun
              ? List.of("buildctl", "du")
              : List.of(
                  "buildctl",
                  "prune",
                  "--keep-storage",
                  String.valueOf(megabytes(keepStorageBytes)));
      builders.add(
          new JsonObject()
              .put("container", own.get())
              .mergeIn(cache(ExecArgv.exec(docker.binary(), own.get(), command), dryRun)));
    }
    if (applied == Scope.NODE) {
      RunnerDocker.Result listed =
          docker.run(DockerArgv.psBuildxBuilders(docker.binary()), gcDeadline());
      if (listed.ok()) {
        for (String container : lines(listed.stdout())) {
          JsonObject row;
          try {
            row =
                cache(
                    dryRun
                        ? DockerArgv.buildctlDu(docker.binary(), container)
                        : DockerArgv.buildctlPrune(
                            docker.binary(), container, builderKeepStorageBytes),
                    dryRun);
          } catch (IllegalArgumentException notABuilder) {
            continue;
          }
          builders.add(new JsonObject().put("container", container).mergeIn(row));
        }
      }
    }
    return Report.ok(head(applied).put("dryRun", dryRun).put("host", host).put("builders", builders));
  }

  /** One cache's row: {@code reclaimedBytes} (0 in a dry run), its summary, or its error. */
  private JsonObject cache(List<String> argv, boolean dryRun) {
    RunnerDocker.Result answered = docker.run(argv, gcDeadline());
    if (!answered.ok()) {
      return new JsonObject()
          .put("reclaimedBytes", 0L)
          .put("detail", null)
          .put("error", brief(answered.detail()));
    }
    String output = answered.stdout() + "\n" + (answered.stderr() == null ? "" : answered.stderr());
    String summary = cacheSummary(output);
    return new JsonObject()
        .put("reclaimedBytes", dryRun ? 0L : reclaimedBytes(output))
        .put("detail", summary.isEmpty() ? brief(answered.stdout()) : summary)
        .put("error", null);
  }

  /** What a prune reclaimed: docker ≤28's {@code Total reclaimed space:}, 29's {@code Total:}. */
  static long reclaimedBytes(String output) {
    String explicit = summaryValue(output, "total reclaimed space");
    return sizeBytes(explicit == null ? summaryValue(output, "total") : explicit);
  }

  /** The summary lines of a prune or a du, joined; the per-record lines dropped. */
  static String cacheSummary(String output) {
    List<String> summary = new ArrayList<>();
    for (String line : lines(output)) {
      int colon = line.indexOf(':');
      if (colon > 0
          && SUMMARY_KEYS.contains(line.substring(0, colon).strip().toLowerCase(Locale.ROOT))) {
        summary.add(line.substring(0, colon).strip() + ": " + line.substring(colon + 1).strip());
      }
    }
    return brief(String.join("; ", summary));
  }

  private static String summaryValue(String output, String key) {
    for (String line : lines(output)) {
      int colon = line.indexOf(':');
      if (colon > 0 && line.substring(0, colon).strip().equalsIgnoreCase(key)) {
        return line.substring(colon + 1).strip();
      }
    }
    return null;
  }

  /**
   * Bytes as buildctl's whole megabytes — decimal, as qits-containers-driver's {@code
   * DockerArgv.buildctlPrune} counts them — rounded up so a rounding error keeps cache.
   */
  static long megabytes(long bytes) {
    return (bytes + 1_000_000 - 1) / 1_000_000;
  }

  // --- the pieces --------------------------------------------------------------------------------

  private JsonObject head(Scope applied) {
    return new JsonObject().put("scope", applied.name()).put("targetId", targetId);
  }

  private Duration gcDeadline() {
    return Duration.ofSeconds(GC_SECONDS);
  }

  private Instant youngest(Duration minAge) {
    return minAge == null || minAge.isZero() || minAge.isNegative()
        ? null
        : clock.instant().minus(minAge);
  }

  /** Why a listing cannot be decided on — failed, timed out or cut by the cap — or null. */
  private static String unread(RunnerDocker.Result result, String what) {
    if (result.timedOut()) {
      return what + " did not answer within " + GC_SECONDS + "s";
    }
    if (!result.ok()) {
      return what + " failed: " + brief(result.detail());
    }
    if (result.stdoutTruncated()) {
      return what + " answered more than the runner reads: nothing is decided on a short list";
    }
    return null;
  }

  /** The request body; null or blank is an empty object, anything else must be one. */
  static JsonObject body(String gc) {
    if (gc == null || gc.isBlank()) {
      return new JsonObject();
    }
    try {
      return new JsonObject(gc);
    } catch (RuntimeException notAnObject) {
      throw new IllegalArgumentException("the cleanup request is not a JSON object");
    }
  }

  /** A missing or non-boolean {@code dryRun} is a dry run. */
  static boolean dryRun(JsonObject body) {
    return !(body.getValue("dryRun") instanceof Boolean b) || b;
  }

  static Duration minAge(JsonObject body, Duration fallback) {
    Object value = body.getValue("minAge");
    if (value == null || (value instanceof String s && s.isBlank())) {
      return fallback;
    }
    try {
      return Duration.parse(value.toString().strip());
    } catch (DateTimeParseException e) {
      throw new IllegalArgumentException(
          "Invalid minAge: expected an ISO 8601 duration such as PT6H, not " + value);
    }
  }

  private static long bytes(JsonObject body, String key, long fallback) {
    Object value = body.getValue(key);
    if (value == null) {
      return fallback;
    }
    if (!(value instanceof Number number) || number.longValue() < 0) {
      throw new IllegalArgumentException("Invalid " + key + ": " + value);
    }
    return number.longValue();
  }

  private static List<String> strings(Object value) {
    List<String> out = new ArrayList<>();
    if (value instanceof JsonArray array) {
      for (Object element : array) {
        if (element instanceof String s) {
          out.add(s);
        }
      }
    }
    return out;
  }

  private static List<String> lines(String output) {
    return (output == null ? "" : output)
        .lines()
        .map(String::strip)
        .filter(line -> !line.isEmpty())
        .toList();
  }

  /** A human size docker printed as bytes, decimal units; unreadable is 0, never a guess. */
  static long sizeBytes(String human) {
    if (human == null) {
      return 0;
    }
    Matcher matcher = SIZE.matcher(human.strip());
    if (!matcher.find()) {
      return 0;
    }
    double value = Double.parseDouble(matcher.group(1));
    double unit =
        switch (matcher.group(2).toLowerCase(Locale.ROOT)) {
          case "k", "kb" -> 1e3;
          case "m", "mb" -> 1e6;
          case "g", "gb" -> 1e9;
          case "t", "tb" -> 1e12;
          case "kib" -> 1024d;
          case "mib" -> 1024d * 1024;
          case "gib" -> 1024d * 1024 * 1024;
          case "tib" -> 1024d * 1024 * 1024 * 1024;
          default -> 1d;
        };
    return Math.round(value * unit);
  }

  /** {@code image ls}'s {@code 2026-08-18 04:46:43 +0200 CEST}; null when unreadable. */
  static Instant imageCreatedAt(String value) {
    Matcher matcher = IMAGE_CREATED.matcher(value == null ? "" : value.strip());
    if (!matcher.find()) {
      return null;
    }
    try {
      return OffsetDateTime.parse(matcher.group(1), IMAGE_CREATED_FORMAT).toInstant();
    } catch (DateTimeParseException unreadable) {
      return null;
    }
  }

  private static String brief(String text) {
    String value = text == null ? "" : text.strip();
    return value.length() <= ERROR_CHARS ? value : value.substring(0, ERROR_CHARS);
  }
}
