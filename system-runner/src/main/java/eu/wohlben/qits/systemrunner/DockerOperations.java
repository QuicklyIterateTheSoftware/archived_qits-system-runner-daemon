package eu.wohlben.qits.systemrunner;

import eu.wohlben.qits.containers.driver.ContainersDriver.VolumeUsage;
import eu.wohlben.qits.containers.driver.ContainersTimeouts;
import eu.wohlben.qits.containers.driver.DockerContainersDriver;
import eu.wohlben.qits.containers.driver.docker.ContainerProcess;
import eu.wohlben.qits.containers.driver.docker.DockerArgv;
import eu.wohlben.qits.containers.driver.docker.ExecArgv;
import eu.wohlben.qits.containers.driver.docker.SwarmArgv;
import eu.wohlben.qits.containers.driver.spec.ContainersIdentifiers;
import eu.wohlben.qits.runner.toolkit.DockerCommand;
import eu.wohlben.qits.runner.toolkit.RunnerDocker;
import eu.wohlben.qits.runner.toolkit.RunnerIdentity;
import eu.wohlben.qits.systemrunner.protocol.Docker;
import eu.wohlben.qits.systemrunner.protocol.DockerOp;
import eu.wohlben.qits.systemrunner.protocol.DockerResult;
import eu.wohlben.qits.systemrunner.protocol.DockerStatus;
import eu.wohlben.qits.systemrunner.protocol.SecretKeys;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;
import org.jboss.logging.Logger;

/**
 * The {@code docker} frame: one docker command on one of this target's own containers or volumes,
 * answered as exactly one {@link DockerResult}. What lets a person read a lease's log, look into a
 * work volume or stop a stuck container without a shell on the node (qits-1642).
 *
 * <p><b>Ownership first.</b> A name that fails {@link RunnerIdentity#ownsName} is never handed to
 * docker. One that passes is inspected ({@code --type container}, or {@code docker volume
 * inspect}), and answers {@code NOT_FOUND} unless it carries the owner label {@code
 * qits.system.runner=<targetId>} — or, for a container, is this runner's own process container
 * ({@code qits.system.runner.process=<targetId>}), which may be inspected and read but never exec'd
 * into, stopped or removed ({@code REFUSED}). "Not there" and "not this target's" read the same, so
 * a frame cannot probe another runner's resources by name. The container listing selects by the
 * owner label, as every listing of the runner does — and adds the node mirror (below).
 *
 * <p><b>The node mirror is this target's too</b> (qits-3677). {@link NodeMirrorPlane}'s container
 * and its state, artifacts and image volumes deliberately never carry the owner label: the
 * toolkit's reconcile removes every owner-labelled container that is not a held lease. They carry
 * the mirror's stamp label {@code qits.system.runner.mirror} instead, and have since the first
 * mirror (qits-3003), so a mirror made before this change is seen as it is. One counts as this
 * target's when it carries that label <b>and</b> its name is exactly one this runner derives for
 * its mirror — the label alone is any runner's on the node, the name alone could be anybody's. The
 * listings add those rows with {@code ownedBy: mirror}; the inspects, {@code LOGS} and {@code
 * LOG_PAGE} admit them; {@code EXEC}, {@code STOP} and {@code REMOVE} of the mirror container are
 * {@code REFUSED}, as for the runner's own process container: the plane owns its lifecycle, and a
 * reset ({@code qits targets reset-mirror}) is the way to replace it. The cleanup is unchanged: it
 * selects by the owner label, which the mirror still does not carry.
 *
 * <p><b>The node's disk use</b> ({@code DISK_USAGE}, qits-3677) is {@code docker system df}: the
 * node's four totals, no name in them, under {@value #DISK_USAGE_SECONDS}s of its own — docker
 * walks every volume to say it (qits-1621). The deadline kills the CLI, never dockerd's walk, so
 * after a {@code system df} that timed out the op answers {@code FAILED} at once, without asking
 * docker, for {@link HostCleanupSettings#diskUsageBackoff} (qits-4367): on 2026-12-22 each gc run's
 * before and after sizes added a full walk of 122 GB of volumes to a node docker already could not
 * answer.
 *
 * <p><b>This target's volume sizes</b> ({@code VOLUME_SIZES}, qits-3677) are {@code docker system
 * df -v}, read with the containers driver's own reader, and answered only for the volumes {@code
 * LIST_VOLUMES} answers — each row {@code {name, ownedBy, sizeBytes, links}}, a size or a count
 * docker did not measure null, never 0. Docker's listing is node-wide; every other volume in it is
 * dropped here. Under {@value #VOLUME_SIZES_SECONDS}s of its own, and an answer cut short is
 * {@code FAILED}: a short list would read as volumes that hold nothing. A separate op, so the plain
 * listing stays as fast as it was.
 *
 * <p><b>The host cleanups</b> ({@code GC_IMAGES}, {@code GC_VOLUMES}, {@code GC_BUILD_CACHE},
 * qits-4261) are the one exception to "this target's own": node-wide, decided and bounded by
 * {@link HostCleanup} under the target's host-cleanup scope, each answered as its JSON report.
 *
 * <p><b>A volume is also owned by being mounted.</b> A lease adopted from the retired
 * qits-workspaces-runner mounts volumes under that runner's names ({@code
 * qits-workspaces-runner-ws-5053-8d45fd1d}) and without the owner label. Such a volume counts as
 * this target's when a container carrying the owner label mounts it ({@code Mounts[]} of type
 * {@code volume}, read from {@code docker inspect} of the owned containers): {@code LIST_VOLUMES}
 * answers the labelled volumes and these, each row saying why in {@code ownedBy} ({@code label}
 * or {@code mount}), and {@code INSPECT_VOLUME} admits either. Any other volume stays {@code
 * NOT_FOUND}, and one outside the runner's prefix is not handed to docker by name until an owned
 * container is seen mounting it. Nothing else widens; the one op that removes a volume is {@code
 * GC_VOLUMES}, and only an anonymous one no container mounts, on a {@code NODE} target.
 *
 * <p><b>Limits are the runner's.</b> {@code logs --tail} is {@value #DEFAULT_TAIL} lines unless
 * asked, never more than {@value #MAX_TAIL}; an exec runs {@value #DEFAULT_EXEC_SECONDS}s unless
 * asked, never more than {@value #MAX_EXEC_SECONDS}s, with no TTY and no stdin; every text answer
 * is capped at {@link #OUTPUT_CAP} bytes and says so ({@code truncated}). Stdout comes through
 * {@link RunnerDocker}'s head-kept {@link ContainerProcess#STDOUT_CAP}; stderr is the toolkit's
 * tail of {@link ContainerProcess#STDERR_TAIL_CHARS} characters, so a log's stderr half or an
 * exec's stderr is never longer than that and is marked truncated when it reaches it.
 *
 * <p><b>Secrets in output.</b> A log or an exec prints whatever the container's process prints, and
 * a lease's environment carries its token. Before either is answered, every value of the
 * container's own environment (as its inspect reads it) whose key {@link SecretKeys#isSecret} and
 * which is at least {@value #MIN_SECRET} characters long is replaced with {@code ***}. The inspect
 * itself is answered whole: qits-system-service redacts it before a person sees it.
 *
 * <p>Plain and synchronous: the domain runs {@link #answer} off the socket's thread. Nothing here
 * throws — an exception is a {@code FAILED} answer naming it.
 */
final class DockerOperations {

  private static final Logger LOG = Logger.getLogger(DockerOperations.class);

  /**
   * The {@code docker ps --format} of the container listing: every field docker's {@code {{json
   * .}}} prints except {@code Size} (qits-4366). {@code {{json .}}} touches every field, so the
   * docker CLI asks dockerd to measure each container's writable layer for {@code Size}, which is
   * slow on a busy node and nothing here reads.
   */
  static final String CONTAINER_FORMAT =
      "{\"Command\":{{json .Command}},\"CreatedAt\":{{json .CreatedAt}},\"ID\":{{json .ID}},"
          + "\"Image\":{{json .Image}},\"Labels\":{{json .Labels}},"
          + "\"LocalVolumes\":{{json .LocalVolumes}},\"Mounts\":{{json .Mounts}},"
          + "\"Names\":{{json .Names}},\"Networks\":{{json .Networks}},"
          + "\"Ports\":{{json .Ports}},\"RunningFor\":{{json .RunningFor}},"
          + "\"State\":{{json .State}},\"Status\":{{json .Status}}}";

  /**
   * {@code LIST_CONTAINERS}'s deadline for both of its {@code docker ps} calls together
   * (qits-4366): below qits-system-goservice's {@code QITS_SYSTEM_TARGETS_DOCKER_TIMEOUT} of 15s,
   * so a listing the caller has already given up on is killed — {@code ContainerProcess}
   * force-kills docker at its deadline — instead of running on in the node.
   */
  static final int LIST_CONTAINERS_SECONDS = 12;

  static final int DEFAULT_TAIL = 200;
  static final int MAX_TAIL = 5000;
  static final int DEFAULT_EXEC_SECONDS = 30;
  static final int MAX_EXEC_SECONDS = 120;
  static final int STOP_SECONDS = 10;

  /** {@code docker system df}'s deadline: it sizes every volume on the node (qits-1621). */
  static final int DISK_USAGE_SECONDS = 120;

  /** {@code docker system df -v}'s deadline: the driver's, it walks every volume's files. */
  static final int VOLUME_SIZES_SECONDS = (int) ContainersTimeouts.VOLUME_USAGE.toSeconds();

  /** Every text answer's cap, in UTF-8 bytes: the log, an exec's stdout and its stderr each. */
  static final int OUTPUT_CAP = 1024 * 1024;

  /** A secret shorter than this is not replaced: {@code true} or {@code 1} would blank the log. */
  static final int MIN_SECRET = 6;

  static final String REDACTED = "***";

  /** Docker's {@code --since}: a duration, a timestamp or a unix time — never an option. */
  private static final Pattern SINCE = Pattern.compile("[0-9A-Za-z][0-9A-Za-z:.+-]{0,63}");

  private final RunnerIdentity identity;
  private final String targetId;
  private final DockerCommand docker;

  /** Monotonic nanoseconds; replaced by tests to measure the listing's budget (qits-4366). */
  private final LongSupplier nanoTime;

  /** The three node-wide cleanups (qits-4261), under the target's host-cleanup scope. */
  private final HostCleanup cleanup;

  /** qits-4367: the clock the {@code DISK_USAGE} backoff is measured on; a suite's is fixed. */
  private final Clock clock;

  /** qits-4367: how long {@code DISK_USAGE} answers without docker after a timeout. */
  private volatile Duration diskUsageBackoff = HostCleanupSettings.DEFAULTS.diskUsageBackoff();

  /** qits-4367: when the last {@code docker system df} timed out; null once one answered. */
  private volatile Instant diskUsageTimedOutAt;

  /** {@code qits.system.runner.mirror}: the node mirror's stamp label, never the owner label. */
  private final String mirrorLabel;

  /** {@code qits-system-runner-mirror-<id8>}. */
  private final String mirrorContainer;

  /** The mirror's state, artifacts and image volumes, by their derived names. */
  private final Set<String> mirrorVolumes;

  DockerOperations(RunnerIdentity identity, String targetId, DockerCommand docker) {
    this(identity, targetId, docker, HostCleanup.ownOnly(targetId, docker));
  }

  DockerOperations(
      RunnerIdentity identity, String targetId, DockerCommand docker, HostCleanup cleanup) {
    this(identity, targetId, docker, cleanup, System::nanoTime);
  }

  DockerOperations(
      RunnerIdentity identity,
      String targetId,
      DockerCommand docker,
      HostCleanup cleanup,
      LongSupplier nanoTime) {
    this(identity, targetId, docker, cleanup, nanoTime, Clock.systemUTC());
  }

  DockerOperations(
      RunnerIdentity identity,
      String targetId,
      DockerCommand docker,
      HostCleanup cleanup,
      LongSupplier nanoTime,
      Clock clock) {
    this.clock = clock;
    this.nanoTime = nanoTime;
    this.cleanup = cleanup;
    this.identity = identity;
    this.targetId = targetId;
    this.docker = docker;
    this.mirrorLabel = identity.driverNamespace() + NodeMirrorPlane.STAMP_LABEL_SUFFIX;
    this.mirrorContainer = identity.nodeName(targetId, NodeMirrorPlane.MIRROR);
    this.mirrorVolumes =
        Set.of(
            identity.nodeVolume(targetId, NodeMirrorPlane.STATE),
            identity.nodeVolume(targetId, NodeMirrorPlane.ARTIFACTS),
            identity.nodeVolume(targetId, NodeMirrorPlane.IMAGES));
  }

  /** qits-4367: {@link Main}'s {@code …_DISK_USAGE_BACKOFF}; zero answers every request. */
  DockerOperations diskUsageBackoff(Duration backoff) {
    this.diskUsageBackoff = backoff;
    return this;
  }

  /** The one answer to {@code request}; never throws. */
  DockerResult answer(Docker request) {
    try {
      return switch (request.op()) {
        case LIST_CONTAINERS -> listContainers(request.requestId());
        case LIST_VOLUMES -> listVolumes(request.requestId());
        case INSPECT_CONTAINER -> inspectContainer(request);
        case LOGS -> logs(request);
        case EXEC -> exec(request);
        case STOP -> stop(request);
        case REMOVE -> remove(request);
        case INSPECT_VOLUME -> inspectVolume(request);
        case LOG_PAGE -> logPage(request);
        case DISK_USAGE -> diskUsage(request.requestId());
        case VOLUME_SIZES -> volumeSizes(request.requestId());
        case GC_IMAGES -> cleanup(request, cleanup.images(request.gc()));
        case GC_VOLUMES -> cleanup(request, cleanup.volumes(request.gc()));
        case GC_BUILD_CACHE -> cleanup(request, cleanup.buildCache(request.gc()));
      };
    } catch (RuntimeException e) {
      LOG.warnf("system-runner's docker %s of %s failed: %s", request.op(), request.name(), e);
      return failed(request.requestId(), "docker " + request.op() + " failed: " + e);
    }
  }

  // --- the listings ------------------------------------------------------------------------------

  /**
   * The owner-labelled containers, then the node mirror's, each row with {@code ownedBy} ({@code
   * label} or {@code mirror}). The mirror's row comes from a listing by the mirror's stamp label,
   * any other row of which — another runner's mirror on the same node — is left out. Rows carry
   * no {@code Size} ({@link #CONTAINER_FORMAT}), and both calls share one {@value
   * #LIST_CONTAINERS_SECONDS}s budget: the mirror's listing gets what the first left, and a budget
   * spent fails the request as a timeout.
   */
  private DockerResult listContainers(UUID requestId) {
    Duration budget = Duration.ofSeconds(LIST_CONTAINERS_SECONDS);
    long start = nanoTime.getAsLong();
    DockerResult labelled =
        listing(
            requestId,
            DockerArgv.ps(docker.binary(), true, List.of(ownerFilter()), CONTAINER_FORMAT),
            budget);
    if (labelled.status() != DockerStatus.OK) {
      return labelled;
    }
    Duration remaining = budget.minusNanos(nanoTime.getAsLong() - start);
    List<String> mirrorArgv =
        DockerArgv.ps(docker.binary(), true, List.of(mirrorFilter()), CONTAINER_FORMAT);
    if (remaining.isZero() || remaining.isNegative()) {
      return failed(
          requestId,
          "docker did not answer within " + budget.toSeconds() + "s: " + mirrorArgv.get(1));
    }
    DockerResult mirror = listing(requestId, mirrorArgv, remaining);
    if (mirror.status() != DockerStatus.OK) {
      return mirror;
    }
    JsonArray rows = new JsonArray(labelled.body());
    Set<String> listed = new LinkedHashSet<>();
    for (int i = 0; i < rows.size(); i++) {
      JsonObject row = rows.getJsonObject(i);
      row.put("ownedBy", "label");
      listed.add(row.getString("Names"));
    }
    JsonArray mirrors = new JsonArray(mirror.body());
    for (int i = 0; i < mirrors.size(); i++) {
      JsonObject row = mirrors.getJsonObject(i);
      String name = row.getString("Names");
      if (mirrorContainer.equals(name) && listed.add(name)) {
        rows.add(row.put("ownedBy", "mirror"));
      }
    }
    return new DockerResult(
        requestId,
        DockerStatus.OK,
        rows.encode(),
        labelled.truncated() || mirror.truncated(),
        null,
        null);
  }

  /**
   * The labelled volumes, then the node mirror's, then those an owned container mounts that carry
   * no label of this target, each row with {@code ownedBy} ({@code label}, {@code mirror} or {@code
   * mount}). The mirror's rows come from a listing by its stamp label, the mounted ones' from an
   * unfiltered {@code docker volume ls}, so every row has docker's own shape; any other volume in
   * either is left out.
   */
  private DockerResult listVolumes(UUID requestId) {
    DockerResult labelled =
        listing(
            requestId, DockerArgv.volumeLs(docker.binary(), List.of(ownerFilter()), "{{json .}}"));
    if (labelled.status() != DockerStatus.OK) {
      return labelled;
    }
    DockerResult mirror =
        listing(
            requestId,
            DockerArgv.volumeLs(docker.binary(), List.of(mirrorFilter()), "{{json .}}"));
    if (mirror.status() != DockerStatus.OK) {
      return mirror;
    }
    Mounted mounted = mountedVolumes();
    if (mounted.failure != null) {
      return failed(requestId, mounted.failure);
    }
    JsonArray rows = new JsonArray(labelled.body());
    Set<String> listed = new LinkedHashSet<>();
    for (int i = 0; i < rows.size(); i++) {
      JsonObject row = rows.getJsonObject(i);
      row.put("ownedBy", "label");
      listed.add(row.getString("Name"));
    }
    JsonArray mirrors = new JsonArray(mirror.body());
    for (int i = 0; i < mirrors.size(); i++) {
      JsonObject row = mirrors.getJsonObject(i);
      String name = row.getString("Name");
      if (mirrorVolumes.contains(name) && listed.add(name)) {
        rows.add(row.put("ownedBy", "mirror"));
      }
    }
    Set<String> unlisted = new LinkedHashSet<>(mounted.names);
    unlisted.removeAll(listed);
    boolean truncated = labelled.truncated() || mirror.truncated();
    if (!unlisted.isEmpty()) {
      DockerResult all =
          listing(requestId, DockerArgv.volumeLs(docker.binary(), "{{json .}}"));
      if (all.status() != DockerStatus.OK) {
        return all;
      }
      Map<String, JsonObject> byName = new LinkedHashMap<>();
      JsonArray every = new JsonArray(all.body());
      for (int i = 0; i < every.size(); i++) {
        JsonObject row = every.getJsonObject(i);
        byName.put(row.getString("Name"), row);
      }
      for (String name : unlisted) {
        JsonObject row = byName.get(name);
        if (row != null) {
          rows.add(row.put("ownedBy", "mount"));
        }
      }
      truncated = truncated || all.truncated();
    }
    return new DockerResult(requestId, DockerStatus.OK, rows.encode(), truncated, null, null);
  }

  private String ownerFilter() {
    return SwarmArgv.labelFilter(
        identity.ownerLabel(), ContainersIdentifiers.requireReference("runner", targetId));
  }

  /** {@code label=qits.system.runner.mirror}: any runner's mirror, its name decides whose. */
  private String mirrorFilter() {
    return SwarmArgv.labelFilter(mirrorLabel);
  }

  /** One JSON object per line, answered as one array; a line cut by the cap is left out. */
  private DockerResult listing(UUID requestId, List<String> argv) {
    return listing(requestId, argv, docker.deadline());
  }

  private DockerResult listing(UUID requestId, List<String> argv, Duration deadline) {
    return listing(requestId, argv, deadline, docker.run(argv, deadline));
  }

  /** What docker answered {@code argv} under {@code deadline}, one JSON row per line. */
  private DockerResult listing(
      UUID requestId, List<String> argv, Duration deadline, RunnerDocker.Result listed) {
    if (listed.timedOut()) {
      return failed(
          requestId, "docker did not answer within " + deadline.toSeconds() + "s: " + argv.get(1));
    }
    if (!listed.ok()) {
      return failed(requestId, listed.detail());
    }
    JsonArray rows = new JsonArray();
    for (String line : listed.stdout().split("\n")) {
      if (line.isBlank()) {
        continue;
      }
      try {
        rows.add(new JsonObject(line.strip()));
      } catch (RuntimeException unreadable) {
        if (!listed.stdoutTruncated()) {
          throw unreadable;
        }
      }
    }
    return new DockerResult(
        requestId, DockerStatus.OK, rows.encode(), listed.stdoutTruncated(), null, null);
  }

  /**
   * {@code docker system df} as {@code {"types": [...]}}, one docker row per type. An object, so
   * the per-volume sizes of this target's volumes can join it later without a new shape.
   */
  private DockerResult diskUsage(UUID requestId) {
    // qits-4367: within the backoff after a timeout, docker is not asked again.
    Instant timedOutAt = diskUsageTimedOutAt;
    Duration backoff = diskUsageBackoff;
    Instant now = clock.instant();
    if (timedOutAt != null && now.isBefore(timedOutAt.plus(backoff))) {
      return failed(
          requestId,
          "docker system df did not answer within "
              + DISK_USAGE_SECONDS
              + "s at "
              + timedOutAt
              + ": the runner is backing off since "
              + timedOutAt
              + " and asks docker again from "
              + timedOutAt.plus(backoff));
    }
    List<String> argv = DockerArgv.systemDf(docker.binary(), "{{json .}}");
    Duration deadline = Duration.ofSeconds(DISK_USAGE_SECONDS);
    RunnerDocker.Result listed = docker.run(argv, deadline);
    diskUsageTimedOutAt = listed.timedOut() ? clock.instant() : null;
    DockerResult types = listing(requestId, argv, deadline, listed);
    if (types.status() != DockerStatus.OK) {
      return types;
    }
    return new DockerResult(
        requestId,
        DockerStatus.OK,
        new JsonObject().put("types", new JsonArray(types.body())).encode(),
        types.truncated(),
        null,
        null);
  }

  /**
   * The sizes of the volumes {@link #listVolumes} answers, as {@code {"volumes": [...]}}: one row
   * per owned volume in that listing's order, {@code sizeBytes} and {@code links} null where docker
   * did not measure them — or where {@code df -v} did not name the volume at all (made between the
   * two reads). The owned set is read first, so a node whose docker cannot list is failed before the
   * slow walk; a {@code df -v} that timed out, failed or was cut by the stdout cap is failed.
   */
  private DockerResult volumeSizes(UUID requestId) {
    DockerResult owned = listVolumes(requestId);
    if (owned.status() != DockerStatus.OK) {
      return owned;
    }
    List<String> argv = DockerArgv.systemDfVolumes(docker.binary());
    Duration deadline = Duration.ofSeconds(VOLUME_SIZES_SECONDS);
    RunnerDocker.Result df = docker.run(argv, deadline);
    if (df.timedOut()) {
      return failed(
          requestId,
          "docker did not answer within " + deadline.toSeconds() + "s: docker system df -v");
    }
    if (!df.ok()) {
      return failed(requestId, "docker system df -v failed: " + df.detail());
    }
    if (df.stdoutTruncated()) {
      return failed(
          requestId,
          "docker system df -v answered more than the runner reads ("
              + ContainerProcess.STDOUT_CAP
              + " bytes): the sizes are not read short");
    }
    Map<String, VolumeUsage> usage = new LinkedHashMap<>();
    for (VolumeUsage volume : DockerContainersDriver.readVolumeUsage(df.stdout())) {
      usage.put(volume.name(), volume);
    }
    JsonArray rows = new JsonArray();
    JsonArray listed = new JsonArray(owned.body());
    for (int i = 0; i < listed.size(); i++) {
      JsonObject row = listed.getJsonObject(i);
      String name = row.getString("Name");
      VolumeUsage measured = usage.get(name);
      rows.add(
          new JsonObject()
              .put("name", name)
              .put("ownedBy", row.getString("ownedBy"))
              .put("sizeBytes", measured == null ? null : measuredOrNull(measured.sizeBytes()))
              .put("links", measured == null ? null : measuredOrNull(measured.links())));
    }
    return new DockerResult(
        requestId,
        DockerStatus.OK,
        new JsonObject().put("volumes", rows).encode(),
        owned.truncated(),
        null,
        null);
  }

  /** Docker's measure, or null for {@link VolumeUsage#UNKNOWN}: unmeasured is never 0. */
  private static Long measuredOrNull(long value) {
    return value == VolumeUsage.UNKNOWN ? null : value;
  }

  /**
   * A host cleanup's answer (qits-4261): its report as the body, a malformed request {@code
   * REFUSED}, a listing docker did not answer whole {@code FAILED}. Logged with its counts either
   * way: these are the runner's node-wide removals.
   */
  private DockerResult cleanup(Docker request, HostCleanup.Report report) {
    if (report.refused()) {
      return refused(request.requestId(), report.failure());
    }
    if (!report.isOk()) {
      LOG.warnf("system-runner's docker %s failed: %s", request.op(), report.failure());
      return failed(request.requestId(), "docker " + request.op() + " failed: " + report.failure());
    }
    LOG.infof(
        "system-runner's docker %s, asked by its host: %s",
        request.op(), HostCleanupPass.summary(report.body()));
    return ok(request.requestId(), report.body().encode());
  }

  // --- one container -----------------------------------------------------------------------------

  private DockerResult inspectContainer(Docker request) {
    Lookup found = container(request);
    if (found.answer != null) {
      return found.answer;
    }
    return ok(request.requestId(), found.inspected.encode());
  }

  private DockerResult logs(Docker request) {
    String since = request.since();
    if (since != null && !SINCE.matcher(since).matches()) {
      return refused(request.requestId(), "since is not a time docker reads: " + since);
    }
    Lookup found = container(request);
    if (found.answer != null) {
      return found.answer;
    }
    RunnerDocker.Result logs =
        docker.run(
            DockerArgv.logsTailSince(
                docker.binary(), request.name(), tail(request.tail()), since));
    if (!logs.ok()) {
      return missingOrFailed(request, logs);
    }
    // docker logs writes the container's stdout to its stdout and the container's stderr to its
    // stderr; both are the log.
    String stderr = logs.stderr() == null ? "" : logs.stderr();
    Capped body = cap(redact(logs.stdout() + stderr, found.secrets));
    boolean truncated =
        body.truncated
            || logs.stdoutTruncated()
            || stderr.length() >= ContainerProcess.STDERR_TAIL_CHARS;
    return new DockerResult(request.requestId(), DockerStatus.OK, body.text, truncated, null, null);
  }

  /**
   * One page of a container's log (qits-3372): {@code docker logs --timestamps --since <since>},
   * from {@code 0} when no since is given, so a reader gets a step's log whole, page by page. Its
   * secrets redacted, its head kept up to {@link #OUTPUT_CAP} and, when cut, cut back to whole
   * lines; {@code truncated} then says more follows. A single line longer than the cap comes cut,
   * as the only line of its page. Only stdout: docker writes the container's stderr to its own
   * stderr, which the runner keeps the tail of only, so a page of both would lose order. A RELEASE
   * step joins its stderr to its stdout ({@link SlotPolicy#STEP_WRAPPER}).
   */
  private DockerResult logPage(Docker request) {
    String since =
        request.since() == null || request.since().isBlank() ? "0" : request.since();
    if (!SINCE.matcher(since).matches()) {
      return refused(request.requestId(), "since is not a time docker reads: " + since);
    }
    Lookup found = container(request);
    if (found.answer != null) {
      return found.answer;
    }
    RunnerDocker.Result logs =
        docker.run(DockerArgv.logsSince(docker.binary(), request.name(), since));
    if (!logs.ok()) {
      return missingOrFailed(request, logs);
    }
    Capped body = cap(redact(logs.stdout(), found.secrets));
    boolean more = body.truncated || logs.stdoutTruncated();
    String page = more ? wholeLines(body.text) : body.text;
    return new DockerResult(request.requestId(), DockerStatus.OK, page, more, null, null);
  }

  /** {@code text} up to and with its last newline; all of it when it has none. */
  static String wholeLines(String text) {
    int last = text.lastIndexOf('\n');
    return last < 0 ? text : text.substring(0, last + 1);
  }

  /**
   * {@code docker exec <name> <argv…>}: no {@code -i}, no {@code -t}. At the deadline the docker
   * CLI is killed and the answer is {@code FAILED}; the process inside the container may outlive
   * it, as with any {@code docker exec} whose client went away.
   */
  private DockerResult exec(Docker request) {
    List<String> command = request.argv();
    if (command == null || command.isEmpty() || command.stream().anyMatch(a -> a == null)) {
      return refused(request.requestId(), "an exec needs a command");
    }
    Lookup found = container(request);
    if (found.answer != null) {
      return found.answer;
    }
    if (found.readOnly) {
      return readOnly(request);
    }
    int seconds = execSeconds(request.timeoutSeconds());
    List<String> argv;
    try {
      argv = ExecArgv.exec(docker.binary(), request.name(), command);
    } catch (IllegalArgumentException refused) {
      // A program docker would read as an exec option, or an argument no argv can carry.
      return refused(request.requestId(), "an exec needs a command: " + refused.getMessage());
    }
    RunnerDocker.Result ran = docker.run(argv, Duration.ofSeconds(seconds));
    if (ran.timedOut()) {
      return failed(request.requestId(), "the exec did not finish within " + seconds + "s");
    }
    if (ran.exitCode() == -1) {
      return failed(request.requestId(), ran.detail());
    }
    String rawErr = ran.stderr() == null ? "" : ran.stderr();
    Capped out = cap(redact(ran.stdout(), found.secrets));
    Capped err = cap(redact(rawErr, found.secrets));
    boolean truncated =
        out.truncated
            || err.truncated
            || ran.stdoutTruncated()
            || rawErr.length() >= ContainerProcess.STDERR_TAIL_CHARS;
    return new DockerResult(
        request.requestId(), DockerStatus.OK, out.text, truncated, ran.exitCode(), err.text);
  }

  private DockerResult stop(Docker request) {
    return lifecycle(
        request,
        name -> DockerArgv.stopByReference(docker.binary(), name, STOP_SECONDS),
        docker.deadline().plusSeconds(STOP_SECONDS));
  }

  private DockerResult remove(Docker request) {
    return lifecycle(
        request, name -> DockerArgv.rm(docker.binary(), List.of(name)), docker.deadline());
  }

  /**
   * {@code argv} of the name, once the name is this target's and not the runner's own — so the
   * builder's belt only ever sees a name {@link #container} already found.
   */
  private DockerResult lifecycle(
      Docker request, Function<String, List<String>> argv, Duration deadline) {
    Lookup found = container(request);
    if (found.answer != null) {
      return found.answer;
    }
    if (found.readOnly) {
      return readOnly(request);
    }
    RunnerDocker.Result done = docker.run(argv.apply(request.name()), deadline);
    if (!done.ok()) {
      return missingOrFailed(request, done);
    }
    LOG.infof("system-runner's docker %s of %s, asked by its host", request.op(), request.name());
    return ok(request.requestId(), done.stdout().strip());
  }

  /**
   * What a request about one container found: the answer already, or the container — {@code
   * readOnly} for the runner's own process container and its node mirror, which may be inspected
   * and read but never exec'd into, stopped or removed.
   */
  private record Lookup(
      DockerResult answer, JsonObject inspected, boolean readOnly, List<String> secrets) {

    static Lookup answered(DockerResult answer) {
      return new Lookup(answer, null, false, List.of());
    }
  }

  /**
   * The named container, when it is this target's: owned by name, then inspected, then owned by
   * the owner label, the process label, or — under the mirror's derived name — the mirror's stamp
   * label. Anything else is the answer.
   */
  private Lookup container(Docker request) {
    UUID id = request.requestId();
    String name = request.name();
    if (!ownedName(name)) {
      return Lookup.answered(notFound(id, "container", name));
    }
    RunnerDocker.Result inspected =
        docker.run(DockerArgv.inspectTypeContainer(docker.binary(), List.of(name)));
    if (!inspected.ok()) {
      return Lookup.answered(missingOrFailed(request, inspected));
    }
    JsonArray all = new JsonArray(inspected.stdout().strip());
    if (all.isEmpty()) {
      return Lookup.answered(notFound(id, "container", name));
    }
    JsonObject container = all.getJsonObject(0);
    JsonObject config = object(container, "Config");
    JsonObject labels = object(config, "Labels");
    boolean owned = targetId.equals(labels.getString(identity.ownerLabel()));
    boolean process = targetId.equals(labels.getString(identity.processLabel()));
    boolean mirror = mirrorContainer.equals(name) && labels.containsKey(mirrorLabel);
    if (!owned && !process && !mirror) {
      return Lookup.answered(notFound(id, "container", name));
    }
    return new Lookup(
        null, container, (process || mirror) && !owned, secrets(config.getJsonArray("Env")));
  }

  private DockerResult readOnly(Docker request) {
    String what =
        mirrorContainer.equals(request.name())
            ? " is this runner's node mirror (qits targets reset-mirror replaces it)"
            : " is this runner's own container";
    return refused(
        request.requestId(), request.name() + what + ": no " + request.op() + " through it");
  }

  // --- one volume --------------------------------------------------------------------------------

  /**
   * {@code docker volume inspect} alone, answered as docker says it: owned by the runner's name and
   * the owner label, one of the node mirror's volumes by its derived name and the mirror's stamp
   * label, or mounted by a container that carries the owner label. A name outside the runner's
   * prefix is inspected only once an owned container is found mounting it. No size: {@code docker
   * system df -v} walks every volume on the node and outlasted the service's wait on a node with
   * large caches (qits-1621); {@code DISK_USAGE} asks it under a deadline of its own.
   */
  private DockerResult inspectVolume(Docker request) {
    UUID id = request.requestId();
    String name = request.name();
    if (!safeName(name)) {
      return notFound(id, "volume", name);
    }
    Mounted mounted = null;
    if (!identity.ownsName(name)) {
      mounted = mountedVolumes();
      if (mounted.failure != null) {
        return failed(id, mounted.failure);
      }
      if (!mounted.names.contains(name)) {
        return notFound(id, "volume", name);
      }
    }
    RunnerDocker.Result inspected = docker.run(DockerArgv.volumeInspect(docker.binary(), name));
    if (!inspected.ok()) {
      return missingOrFailed(request, inspected);
    }
    JsonArray all = new JsonArray(inspected.stdout().strip());
    if (all.isEmpty()) {
      return notFound(id, "volume", name);
    }
    JsonObject volume = all.getJsonObject(0);
    JsonObject labels = object(volume, "Labels");
    if (targetId.equals(labels.getString(identity.ownerLabel()))
        || (mirrorVolumes.contains(name) && labels.containsKey(mirrorLabel))) {
      return ok(id, volume.encode());
    }
    if (mounted == null) {
      mounted = mountedVolumes();
      if (mounted.failure != null) {
        return failed(id, mounted.failure);
      }
    }
    return mounted.names.contains(name) ? ok(id, volume.encode()) : notFound(id, "volume", name);
  }

  /** The volume names the owned containers mount, or why docker could not say. */
  private record Mounted(Set<String> names, String failure) {}

  /**
   * Every named volume a container carrying the owner label mounts, from {@code docker inspect} of
   * those containers — the runner's own process container is not among them. A name docker could
   * read as an option is left out.
   */
  private Mounted mountedVolumes() {
    RunnerDocker.Result ids =
        docker.run(DockerArgv.psAllQuietSeparate(docker.binary(), true, List.of(ownerFilter())));
    if (!ids.ok()) {
      return new Mounted(Set.of(), ids.detail());
    }
    List<String> containerIds = new ArrayList<>();
    for (String line : ids.stdout().split("\n")) {
      String containerId = line.strip();
      if (!containerId.isEmpty() && safeName(containerId)) {
        containerIds.add(containerId);
      }
    }
    Set<String> names = new LinkedHashSet<>();
    if (containerIds.isEmpty()) {
      return new Mounted(names, null);
    }
    RunnerDocker.Result inspected =
        docker.run(DockerArgv.inspectTypeContainer(docker.binary(), containerIds));
    if (!inspected.ok() && inspected.stdout().isBlank()) {
      // A container removed between the two calls fails the inspect but docker still prints the
      // others; only when nothing is printed is it every one of them, or docker not answering.
      return TargetVolumes.absent(inspected.detail()) && !inspected.timedOut()
          ? new Mounted(names, null)
          : new Mounted(Set.of(), inspected.detail());
    }
    JsonArray containers = new JsonArray(inspected.stdout().strip());
    for (int i = 0; i < containers.size(); i++) {
      JsonObject container = containers.getJsonObject(i);
      JsonObject labels = object(object(container, "Config"), "Labels");
      if (!targetId.equals(labels.getString(identity.ownerLabel()))) {
        continue;
      }
      JsonArray mounts = container.getJsonArray("Mounts");
      if (mounts == null) {
        continue;
      }
      for (int m = 0; m < mounts.size(); m++) {
        JsonObject mount = mounts.getJsonObject(m);
        String volume = mount == null ? null : mount.getString("Name");
        if (mount != null && "volume".equals(mount.getString("Type")) && safeName(volume)) {
          names.add(volume);
        }
      }
    }
    return new Mounted(names, null);
  }

  // --- the pieces --------------------------------------------------------------------------------

  /** A name this runner may name: its own prefix, and nothing docker could read as an option. */
  private boolean ownedName(String name) {
    return name != null && identity.ownsName(name) && safeName(name);
  }

  /** A docker name, and nothing docker could read as an option. */
  private static boolean safeName(String name) {
    try {
      ContainersIdentifiers.requireReference(name);
      return true;
    } catch (IllegalArgumentException notAName) {
      return false;
    }
  }

  /** A nested object; absent or JSON null reads as empty. */
  private static JsonObject object(JsonObject parent, String key) {
    JsonObject value = parent == null ? null : parent.getJsonObject(key);
    return value == null ? new JsonObject() : value;
  }

  static int tail(Integer asked) {
    if (asked == null || asked < 1) {
      return DEFAULT_TAIL;
    }
    return Math.min(asked, MAX_TAIL);
  }

  static int execSeconds(Integer asked) {
    if (asked == null || asked < 1) {
      return DEFAULT_EXEC_SECONDS;
    }
    return Math.min(asked, MAX_EXEC_SECONDS);
  }

  /**
   * The values to redact from a container's {@code Config.Env}: each {@code KEY=VALUE} whose key
   * {@link SecretKeys#isSecret} and whose value is at least {@link #MIN_SECRET} long, longest
   * first, so a secret containing another is replaced whole.
   */
  static List<String> secrets(JsonArray env) {
    Set<String> values = new LinkedHashSet<>();
    if (env != null) {
      for (Object entry : env) {
        if (!(entry instanceof String variable)) {
          continue;
        }
        int eq = variable.indexOf('=');
        if (eq <= 0) {
          continue;
        }
        String value = variable.substring(eq + 1);
        if (SecretKeys.isSecret(variable.substring(0, eq)) && value.length() >= MIN_SECRET) {
          values.add(value);
        }
      }
    }
    List<String> sorted = new ArrayList<>(values);
    sorted.sort(Comparator.comparingInt(String::length).reversed());
    return sorted;
  }

  static String redact(String text, List<String> secrets) {
    String out = text == null ? "" : text;
    for (String secret : secrets) {
      out = out.replace(secret, REDACTED);
    }
    return out;
  }

  /** {@code text} cut to at most {@link #OUTPUT_CAP} UTF-8 bytes, never inside a character. */
  record Capped(String text, boolean truncated) {}

  static Capped cap(String text) {
    return cap(text, OUTPUT_CAP);
  }

  static Capped cap(String text, int maxBytes) {
    if (text.length() * 3L <= maxBytes) {
      return new Capped(text, false);
    }
    long bytes = 0;
    int i = 0;
    while (i < text.length()) {
      int cp = text.codePointAt(i);
      int width = cp < 0x80 ? 1 : cp < 0x800 ? 2 : cp < 0x10000 ? 3 : 4;
      if (bytes + width > maxBytes) {
        return new Capped(text.substring(0, i), true);
      }
      bytes += width;
      i += Character.charCount(cp);
    }
    return new Capped(text, false);
  }

  /** A command that failed: the thing went away meanwhile, or docker could not say. */
  private DockerResult missingOrFailed(Docker request, RunnerDocker.Result result) {
    if (!result.timedOut() && TargetVolumes.absent(result.detail())) {
      String what = request.op() == DockerOp.INSPECT_VOLUME ? "volume" : "container";
      return notFound(request.requestId(), what, request.name());
    }
    return failed(request.requestId(), result.detail());
  }

  private static DockerResult ok(UUID id, String body) {
    return new DockerResult(id, DockerStatus.OK, body, false, null, null);
  }

  private DockerResult notFound(UUID id, String what, String name) {
    return DockerResult.of(
        id, DockerStatus.NOT_FOUND, "no " + what + " " + name + " of this target");
  }

  private static DockerResult refused(UUID id, String why) {
    return DockerResult.of(id, DockerStatus.REFUSED, why);
  }

  private static DockerResult failed(UUID id, String why) {
    return DockerResult.of(id, DockerStatus.FAILED, why);
  }
}
