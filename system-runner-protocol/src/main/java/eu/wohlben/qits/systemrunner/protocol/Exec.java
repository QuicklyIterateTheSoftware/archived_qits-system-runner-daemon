package eu.wohlben.qits.systemrunner.protocol;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * qits-system → runner: one operation on the commands of a running lease (qits-3601), answered by
 * exactly one {@link ExecResult} with the same {@code requestId}. Nothing of it is kept in the
 * estate: the environment travels once, in the {@link ExecOp#START} frame, and the runner holds
 * its values only in memory, to redact them from the command's log.
 *
 * @param requestId the asker's id, echoed in the answer
 * @param op what to do
 * @param leaseId the lease whose container runs the command
 * @param execId the command; null only for {@link ExecOp#STATES}
 * @param argv {@link ExecOp#START}: the command; else null
 * @param env {@link ExecOp#START}: environment for this command alone; else empty. Never printed
 *     by {@link #toString()}
 * @param workdir {@link ExecOp#START}: where it runs; null for {@code /workspace}
 * @param offset {@link ExecOp#LOG_PAGE}: the byte offset to read the log from; else null
 * @param workKey {@link ExecOp#START} in a preparer: the request the command works for, {@code
 *     rel-<request>}. It runs in {@code /work/<work key>} unless {@code workdir} says otherwise.
 *     Null: a command for no request, in {@code /tmp}. Ignored in any other lease
 * @param secretEnv {@link ExecOp#LOG_PAGE}: whether the command was started with a variable that
 *     {@link SecretKeys} names secret. A runner that no longer holds that command's values (it
 *     restarted) then withholds the log rather than serve it unredacted. Null counts as true
 * @param execIds {@link ExecOp#STATES}: the commands to report, as qits-system knows them; the
 *     runner never lists them itself. Empty
 *     reports none; else empty
 * @param secretFiles {@link ExecOp#START} (qits-3510): the variables {@link SecretKeys} names
 *     secret reach the command as files, never in its environment. Each is written to {@code
 *     /dev/shm/qits-exec.<execId>/<KEY>} (directory 0700, file 0400) and the command gets {@code
 *     <KEY>_FILE} naming it instead; the directory is removed when the command ends. False, and
 *     absent on the wire, is every variable in the environment as before
 */
public record Exec(
    UUID requestId,
    ExecOp op,
    String leaseId,
    String execId,
    List<String> argv,
    Map<String, String> env,
    String workdir,
    Long offset,
    String workKey,
    Boolean secretEnv,
    List<String> execIds,
    boolean secretFiles)
    implements SystemRunnerMessage {

  /** An exec frame whose secrets, if any, go into the command's environment. */
  public Exec(
      UUID requestId,
      ExecOp op,
      String leaseId,
      String execId,
      List<String> argv,
      Map<String, String> env,
      String workdir,
      Long offset,
      String workKey,
      Boolean secretEnv,
      List<String> execIds) {
    this(
        requestId, op, leaseId, execId, argv, env, workdir, offset, workKey, secretEnv, execIds,
        false);
  }

  /** An exec frame that names no commands to report. */
  public Exec(
      UUID requestId,
      ExecOp op,
      String leaseId,
      String execId,
      List<String> argv,
      Map<String, String> env,
      String workdir,
      Long offset,
      String workKey,
      Boolean secretEnv) {
    this(requestId, op, leaseId, execId, argv, env, workdir, offset, workKey, secretEnv, null);
  }

  /** An exec for no request, whose log is read as one that may hold a secret. */
  public Exec(
      UUID requestId,
      ExecOp op,
      String leaseId,
      String execId,
      List<String> argv,
      Map<String, String> env,
      String workdir,
      Long offset) {
    this(requestId, op, leaseId, execId, argv, env, workdir, offset, null, null, null);
  }

  public Exec {
    if (requestId == null) {
      throw new IllegalArgumentException("an exec request has no requestId");
    }
    if (op == null) {
      throw new IllegalArgumentException("an exec request has no op");
    }
    if (leaseId == null || leaseId.isBlank()) {
      throw new IllegalArgumentException("an exec request names no lease");
    }
    if (op != ExecOp.STATES && (execId == null || execId.isBlank())) {
      throw new IllegalArgumentException("an exec request names no exec");
    }
    if (op == ExecOp.START && (argv == null || argv.isEmpty())) {
      throw new IllegalArgumentException("an exec start has no command");
    }
    if (offset != null && offset < 0) {
      throw new IllegalArgumentException("an exec log offset is negative: " + offset);
    }
    if (workKey != null && workKey.isBlank()) {
      workKey = null;
    }
    argv = argv == null ? null : List.copyOf(argv);
    execIds = execIds == null ? List.of() : List.copyOf(execIds);
    env = env == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(env));
  }

  /** Every field but the environment's values: a frame in a log line never carries a secret. */
  @Override
  public String toString() {
    return "Exec[requestId="
        + requestId
        + ", op="
        + op
        + ", leaseId="
        + leaseId
        + ", execId="
        + execId
        + ", argv="
        + argv
        + ", env="
        + env.keySet()
        + ", workdir="
        + workdir
        + ", offset="
        + offset
        + ", workKey="
        + workKey
        + ", secretEnv="
        + secretEnv
        + ", execIds="
        + execIds
        + ", secretFiles="
        + secretFiles
        + "]";
  }
}
