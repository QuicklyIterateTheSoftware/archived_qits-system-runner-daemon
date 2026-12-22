package eu.wohlben.qits.systemrunner.protocol;

/**
 * What one {@link Docker} frame asks of the target's docker, spelled on the wire as the constant's
 * name. Every op but the three host cleanups is about the runner's own resources only — a container
 * or volume carrying {@code qits.system.runner=<targetId>}, a volume such a container mounts, or the
 * runner's node mirror (its container and volumes, under their derived names and the mirror's stamp
 * label {@code qits.system.runner.mirror}; qits-3677) — and one docker command each, except {@link
 * #DISK_USAGE}, which reads the node's totals, and {@link #VOLUME_SIZES}, which reads every volume's
 * size and answers only this target's.
 *
 * <p><b>The host cleanups are the exception, and the only node-wide docker actions</b> beside the
 * toolkit's dangling-image prune (qits-4261): {@link #GC_IMAGES}, {@link #GC_VOLUMES} and {@link
 * #GC_BUILD_CACHE} decide over everything on the node, bounded by the target's host-cleanup scope
 * ({@link Estate#hostCleanup()}): on {@code OWN} — the default — only dangling images and the build
 * cache; on {@code NODE} also unused unpinned tagged images and anonymous unused volumes. Each
 * takes its request as {@link Docker#gc()} and answers a JSON report.
 *
 * <p>An op this version does not know is a refused frame, never a guess.
 */
public enum DockerOp {
  /**
   * {@code docker ps -a}, filtered by the owner label, plus the node mirror's container; each row's
   * {@code ownedBy} says which ({@code label} or {@code mirror}). Rows carry no {@code Size}:
   * docker is not asked to measure each container's writable layer (qits-4366). Runs under its own
   * deadline of 12s for both calls together, below qits-system-goservice's 15s, so a listing its
   * caller gave up on is killed on the node.
   */
  LIST_CONTAINERS,
  /** {@code docker inspect} of one container. */
  INSPECT_CONTAINER,
  /** {@code docker logs --tail <n> [--since <s>]} of one container, its secrets redacted. */
  LOGS,
  /** {@code docker exec} in one container, no TTY and no stdin, its secrets redacted. */
  EXEC,
  /** {@code docker stop -t 10} of one container. */
  STOP,
  /** {@code docker rm -f} of one container. */
  REMOVE,
  /**
   * {@code docker volume ls}, filtered by the owner label, plus the node mirror's volumes and the
   * volumes a container carrying the owner label mounts; each row's {@code ownedBy} says which
   * ({@code label}, {@code mirror} or {@code mount}). No size: see {@link #VOLUME_SIZES}.
   */
  LIST_VOLUMES,
  /** {@code docker volume inspect} of one volume, labelled or mounted by an owned container. */
  INSPECT_VOLUME,
  /**
   * One page of a container's log, for reading it whole (qits-3372): {@code docker logs
   * --timestamps --since <since>} (since {@code 0} when none is given), its secrets redacted, its
   * head kept up to the runner's cap and cut back to whole lines. Each line starts with docker's
   * RFC 3339 timestamp with nanoseconds. {@code truncated} means more follows: ask again with the
   * last line's timestamp as {@code since} and drop the lines already read — docker's {@code
   * --since} includes that instant. Only the container's stdout: a RELEASE step's shell writes its
   * stderr there too. {@code tail} is ignored.
   */
  LOG_PAGE,
  /**
   * {@code docker system df} (qits-3677): what the node's images, containers, local volumes and
   * build cache hold, one row per type as docker's {@code {{json .}}} spells it ({@code Type},
   * {@code TotalCount}, {@code Active}, {@code Size}, {@code Reclaimable}), answered as {@code
   * {"types": [...]}}. The node's totals, never a name: docker walks every volume to say it, so it
   * runs under a deadline of its own, longer than the other ops'. After a timeout it answers {@code
   * FAILED} without asking docker for a backoff window (qits-4367). {@code name} is ignored.
   */
  DISK_USAGE,
  /**
   * {@code docker system df -v} (qits-3677): the size of each of this target's own volumes — the
   * same set {@link #LIST_VOLUMES} answers — as {@code {"volumes": [{name, ownedBy, sizeBytes,
   * links}…]}}, {@code sizeBytes} and {@code links} null where docker did not measure them (never
   * 0). Every other volume on the node is left out. A separate op so the plain listing stays fast:
   * docker walks every volume to say it, so it runs under the same deadline as {@link #DISK_USAGE},
   * and an answer docker did not give in full is {@code FAILED}, never a short list. {@code name} is
   * ignored.
   */
  VOLUME_SIZES,
  /**
   * The image cleanup (qits-4261): every image on the node ({@code docker image ls --all}) against
   * every image a container, running or stopped, names or runs on (by id, qits-4367), decided by
   * qits-containers-driver's {@code ImageKeepRules} — kept {@code IN_USE}, {@code PROTECTED} (what
   * the runner's own estate, mirror, builder and process use), {@code PINNED} (the request's {@code
   * keep} and {@code keepPrefixes}) or {@code TOO_YOUNG} ({@code minAge}); removed {@code DANGLING}
   * or {@code UNPINNED}, never forced. On an {@code OWN} target an {@code UNPINNED} image is kept
   * {@code OUT_OF_SCOPE}. qits-4367: a large image is kept {@code BUSY} while an image build runs,
   * and when docker stops answering between two removals the rest are kept {@code NOT_ATTEMPTED}
   * and {@code stopped} says why. Answered in qits-containers' {@code ImageGcResponse} shape plus
   * {@code scope}, {@code targetId} and {@code stopped}. {@code name} is ignored.
   */
  GC_IMAGES,
  /**
   * The volume cleanup (qits-4261): anonymous volumes — docker's 64-hex name or its {@code
   * com.docker.volume.anonymous} label — no container mounts, older than {@code minAge}, removed
   * {@code ANONYMOUS_UNUSED}; every other volume kept {@code IN_USE}, {@code NAMED} or {@code
   * TOO_YOUNG}. On an {@code OWN} target nothing is removed: every volume is kept {@code
   * OUT_OF_SCOPE}. Answered in qits-containers' {@code VolumeGcResponse} shape plus {@code scope}
   * and {@code targetId}. {@code name} is ignored.
   */
  GC_VOLUMES,
  /**
   * The build-cache prune (qits-4261), on every target: docker's builder cache ({@code docker
   * builder prune --all --force --keep-storage}) and the runner's own buildkitd's ({@code buildctl
   * prune --keep-storage} inside it); on a {@code NODE} target also each {@code buildx_buildkit_*}
   * builder's. Neither ever empties a cache. Answered in qits-containers' {@code
   * BuildCacheGcResponse} shape plus {@code scope} and {@code targetId}. {@code name} is ignored.
   */
  GC_BUILD_CACHE;

  /** Whether the op is one of the three host cleanups, which take {@link Docker#gc()}. */
  public boolean cleanup() {
    return this == GC_IMAGES || this == GC_VOLUMES || this == GC_BUILD_CACHE;
  }

  /** Whether the op names one container or volume, so {@link Docker#name()} is required. */
  public boolean named() {
    return this != LIST_CONTAINERS
        && this != LIST_VOLUMES
        && this != DISK_USAGE
        && this != VOLUME_SIZES
        && this != GC_IMAGES
        && this != GC_VOLUMES
        && this != GC_BUILD_CACHE;
  }
}
