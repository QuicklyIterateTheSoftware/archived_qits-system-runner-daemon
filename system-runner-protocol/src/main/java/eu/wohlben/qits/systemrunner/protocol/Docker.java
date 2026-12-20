package eu.wohlben.qits.systemrunner.protocol;

import java.util.List;
import java.util.UUID;

/**
 * qits-system → runner: run one docker operation on the target's own resources — or one of the
 * three host cleanups ({@link DockerOp#GC_IMAGES}, {@link DockerOp#GC_VOLUMES}, {@link
 * DockerOp#GC_BUILD_CACHE}; qits-4261) — and answer exactly one {@link DockerResult} with the same
 * {@code requestId}. The runner checks ownership first and applies its own limits and the target's
 * host-cleanup scope ({@link Estate#hostCleanup()}); the arguments here are requests, never trusted.
 *
 * @param requestId the asker's id, echoed in the answer
 * @param op what to do
 * @param name the container or volume, for every op {@link DockerOp#named()}; else null
 * @param tail {@link DockerOp#LOGS}: how many lines; null for the runner's default
 * @param since {@link DockerOp#LOGS}: docker's {@code --since}; null for all
 * @param argv {@link DockerOp#EXEC}: the command; else null
 * @param timeoutSeconds {@link DockerOp#EXEC}: how long it may run; null for the runner's default
 * @param gc the three cleanup ops' request, a JSON object as a string (qits-4261): {@code {"dryRun":
 *     bool, "minAge": "PT2H"|null, "keep": [...], "keepPrefixes": [...]}} for {@link
 *     DockerOp#GC_IMAGES}, {@code {"dryRun", "minAge"}} for {@link DockerOp#GC_VOLUMES}, {@code
 *     {"dryRun", "keepStorageBytes", "builderKeepStorageBytes"}} for {@link
 *     DockerOp#GC_BUILD_CACHE}. Null — and every other op's — reads as a dry run with the runner's
 *     defaults: the destructive reading is never the one a missing value gets. Left out of the
 *     frame while null
 */
public record Docker(
    UUID requestId,
    DockerOp op,
    String name,
    Integer tail,
    String since,
    List<String> argv,
    Integer timeoutSeconds,
    String gc)
    implements SystemRunnerMessage {

  public Docker {
    if (requestId == null) {
      throw new IllegalArgumentException("a docker request has no requestId");
    }
    if (op == null) {
      throw new IllegalArgumentException("a docker request has no op");
    }
    argv = argv == null ? null : List.copyOf(argv);
  }

  /** A request that carries no cleanup body: every op before qits-4261. */
  public Docker(
      UUID requestId,
      DockerOp op,
      String name,
      Integer tail,
      String since,
      List<String> argv,
      Integer timeoutSeconds) {
    this(requestId, op, name, tail, since, argv, timeoutSeconds, null);
  }
}
