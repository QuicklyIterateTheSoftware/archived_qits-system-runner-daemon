package eu.wohlben.qits.systemrunner;

import eu.wohlben.qits.runner.toolkit.HousekeepingContext;
import eu.wohlben.qits.runner.toolkit.HousekeepingPass;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

/**
 * The host cleanup's scheduled subset (qits-4261), after the toolkit's passes and {@link
 * LeaseImagesPass}, every housekeeping interval: the build-cache prune with the default
 * keep-storage ({@link HostCleanup#DEFAULT_KEEP_STORAGE_BYTES}), on every target, and on a {@code
 * NODE} target the anonymous unused volumes older than {@link HostCleanup#DEFAULT_VOLUME_MIN_AGE}.
 * Dangling images are the toolkit's {@code DanglingImagesPass}.
 *
 * <p><b>It never runs the image cleanup</b>: unused tagged images go only on demand, through the
 * {@code GC_IMAGES} op, whose caller sends the pins. A pass has none, and a pass that removed every
 * unpinned image would take the ones a release is about to run.
 *
 * <p>Each report is logged, one line with its counts; the full report is a DEBUG line. The pass is
 * a domain pass — the toolkit's {@code HousekeepingPass} — so the toolkit is unchanged.
 */
final class HostCleanupPass implements HousekeepingPass {

  private final HostCleanup cleanup;

  HostCleanupPass(HostCleanup cleanup) {
    this.cleanup = cleanup;
  }

  @Override
  public String name() {
    return "host-cleanup";
  }

  @Override
  public void run(HousekeepingContext context) {
    HostCleanup.Report cache =
        cleanup.buildCache(
            false,
            HostCleanup.DEFAULT_KEEP_STORAGE_BYTES,
            HostCleanup.DEFAULT_KEEP_STORAGE_BYTES);
    log(context, "build-cache prune", cache);
    if (cleanup.scope() == HostCleanup.Scope.NODE) {
      log(
          context,
          "anonymous volume prune",
          cleanup.volumes(false, HostCleanup.DEFAULT_VOLUME_MIN_AGE));
    }
  }

  private static void log(HousekeepingContext context, String what, HostCleanup.Report report) {
    if (!report.isOk()) {
      context.log().warnf("system-runner's scheduled %s failed: %s", what, report.failure());
      return;
    }
    context.log().infof("system-runner's scheduled %s: %s", what, summary(report.body()));
    context.log().debugf("system-runner's scheduled %s report: %s", what, report.body().encode());
  }

  /**
   * One line for a person: scope, then per report type what was removed and reclaimed, kept and
   * failed — without the lists, which run to hundreds of rows on a build host.
   */
  static String summary(JsonObject report) {
    StringBuilder line =
        new StringBuilder("scope=")
            .append(report.getString("scope"))
            .append(report.getBoolean("dryRun", true) ? " dryRun" : "");
    if (report.containsKey("host")) {
      long reclaimed = report.getJsonObject("host").getLong("reclaimedBytes", 0L);
      int errors = report.getJsonObject("host").getString("error") == null ? 0 : 1;
      JsonArray builders = report.getJsonArray("builders", new JsonArray());
      for (int i = 0; i < builders.size(); i++) {
        reclaimed += builders.getJsonObject(i).getLong("reclaimedBytes", 0L);
        errors += builders.getJsonObject(i).getString("error") == null ? 0 : 1;
      }
      return line.append(" builders=")
          .append(builders.size())
          .append(" reclaimedBytes=")
          .append(reclaimed)
          .append(" errors=")
          .append(errors)
          .toString();
    }
    line.append(" examined=").append(report.getInteger("examined", 0));
    line.append(" removed=").append(report.getJsonArray("removed", new JsonArray()).size());
    if (report.containsKey("bytesReclaimed")) {
      line.append(" bytesReclaimed=").append(report.getLong("bytesReclaimed", 0L));
    }
    if (report.containsKey("removedByReason")) {
      line.append(" removedByReason=").append(report.getJsonObject("removedByReason").encode());
      line.append(" keptByReason=").append(report.getJsonObject("keptByReason").encode());
    } else {
      line.append(" kept=").append(report.getJsonArray("kept", new JsonArray()).size());
    }
    return line.append(" failed=")
        .append(report.getJsonArray("failed", new JsonArray()).size())
        .toString();
  }
}
