package eu.wohlben.qits.systemrunner.protocol;

/**
 * Runner → qits-system: a started command inside a RELEASE lease reached a terminal state
 * ({@link ExecState#EXITED}, {@link ExecState#CANCELLED} or {@link ExecState#FAILED}).
 *
 * <p>Unsolicited push so qits-system settles the command and notifies its owner at once instead of
 * waiting for the owner's next poll. The poll ({@link ExecOp#STATES}) stays as the fallback across
 * runner restarts and socket drops.
 *
 * @param leaseId the lease whose container ran the command
 * @param report the command's terminal report
 */
public record ExecExited(String leaseId, ExecReport report) implements SystemRunnerMessage {

  public ExecExited {
    if (leaseId == null || leaseId.isBlank()) {
      throw new IllegalArgumentException("an exec-exited frame names no lease");
    }
    if (report == null) {
      throw new IllegalArgumentException("an exec-exited frame has no report");
    }
  }
}
