package eu.wohlben.qits.systemrunner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.runner.toolkit.DockerCommand;
import eu.wohlben.qits.runner.toolkit.HousekeepingContext;
import eu.wohlben.qits.runner.toolkit.RunnerDocker;
import eu.wohlben.qits.systemrunner.protocol.Docker;
import eu.wohlben.qits.systemrunner.protocol.DockerOp;
import eu.wohlben.qits.systemrunner.protocol.DockerResult;
import eu.wohlben.qits.systemrunner.protocol.DockerStatus;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.jboss.logging.Logger;
import org.junit.jupiter.api.Test;

/**
 * {@link HostCleanup} and {@link HostCleanupPass} against a fake {@link DockerCommand}: each
 * cleanup's keep and remove decisions, the OWN vs NODE gate, the dry run, the report shapes, the
 * request's fail-safe readings, and the scheduled pass's subset.
 */
class HostCleanupTest {

  private static final String TARGET = "r1";
  private static final UUID ID = UUID.fromString("6f1e2d3c-4b5a-4968-8776-655443322110");
  private static final Instant NOW = Instant.parse("2026-12-20T12:00:00Z");
  private static final String BUILDER = "qits-system-runner-buildkitd-r1";

  private static final String IN_USE = "sha256:" + "1".repeat(64);
  private static final String PROTECTED = "sha256:" + "2".repeat(64);
  private static final String PINNED = "sha256:" + "3".repeat(64);
  private static final String PREFIXED = "sha256:" + "4".repeat(64);
  private static final String YOUNG = "sha256:" + "5".repeat(64);
  private static final String DANGLING = "sha256:" + "6".repeat(64);
  private static final String UNPINNED = "sha256:" + "7".repeat(64);
  private static final String OLD = "2026-08-18 04:46:43 +0200 CEST";

  private static final String ANON_OLD = "a".repeat(64);
  private static final String ANON_YOUNG = "b".repeat(64);
  private static final String ANON_LABELLED = "build-scratch";
  private static final String NAMED = "postgres-data";
  private static final String MOUNTED = "c".repeat(64);

  private final Map<String, RunnerDocker.Result> answers = new LinkedHashMap<>();
  private final List<String> calls = new ArrayList<>();
  private final List<Duration> deadlines = new ArrayList<>();
  private HostCleanup.Scope scope = HostCleanup.Scope.NODE;
  private Optional<String> builder = Optional.of(BUILDER);

  private final DockerCommand docker =
      DockerCommand.of(
          "docker",
          Duration.ofSeconds(10),
          (argv, deadline) -> {
            String line = String.join(" ", argv);
            calls.add(line);
            deadlines.add(deadline);
            String best = null;
            for (String key : answers.keySet()) {
              if (line.startsWith(key) && (best == null || key.length() > best.length())) {
                best = key;
              }
            }
            return best == null
                ? new RunnerDocker.Result(0, "", "", false, false)
                : answers.get(best);
          });

  private final HostCleanup cleanup =
      new HostCleanup(
          TARGET,
          docker,
          () -> scope,
          () -> Set.of("registry.qits.example/qits/workspace:1"),
          () -> builder,
          Clock.fixed(NOW, ZoneOffset.UTC));

  private void answer(String prefix, String stdout) {
    answer(prefix, 0, stdout, "");
  }

  private void answer(String prefix, int exit, String stdout, String stderr) {
    answers.put(prefix, new RunnerDocker.Result(exit, stdout, stderr, false, false));
  }

  private List<String> callsStarting(String prefix) {
    return calls.stream().filter(c -> c.startsWith(prefix)).toList();
  }

  /** One of each kind of image, and the containers that name the in-use one. */
  private void node() {
    answer("docker ps -a --no-trunc --format {{.Image}}", "registry.qits.example/app:in-use\n");
    answer(
        "docker image ls --all --no-trunc",
        String.join(
            "\n",
            IN_USE + "|registry.qits.example/app|in-use|" + OLD + "|100MB",
            PROTECTED + "|registry.qits.example/qits/workspace|1|" + OLD + "|1GB",
            PINNED + "|registry.qits.example/pinned|7|" + OLD + "|2MB",
            PREFIXED + "|registry.qits.example/qits/build-images/ci|9|" + OLD + "|3MB",
            YOUNG + "|fresh|1|2026-12-20 11:30:00 +0000 UTC|4MB",
            DANGLING + "|<none>|<none>|" + OLD + "|5MB",
            UNPINNED + "|old/thing|a|" + OLD + "|6MB",
            UNPINNED + "|old/thing|b|" + OLD + "|6MB"));
  }

  private static Map<String, String> reasons(JsonArray outcomes, String key) {
    Map<String, String> out = new LinkedHashMap<>();
    for (int i = 0; i < outcomes.size(); i++) {
      JsonObject o = outcomes.getJsonObject(i);
      out.put(o.getString(key), o.getString("reason"));
    }
    return out;
  }

  // --- images ------------------------------------------------------------------------------------

  @Test
  void onANodeTargetTheImageCleanupKeepsByTheDriversRulesAndRemovesDanglingAndUnpinned() {
    node();
    HostCleanup.Report report =
        cleanup.images(
            false, Duration.ofHours(2), List.of("registry.qits.example/pinned:7"), List.of("qits/build-images/"));

    JsonObject body = report.body();
    assertEquals("NODE", body.getString("scope"));
    assertEquals(TARGET, body.getString("targetId"));
    assertFalse(body.getBoolean("dryRun"));
    assertEquals(7, body.getInteger("examined"));
    assertEquals(
        Map.of(
            IN_USE, "IN_USE",
            PROTECTED, "PROTECTED",
            PINNED, "PINNED",
            PREFIXED, "PINNED",
            YOUNG, "TOO_YOUNG"),
        reasons(body.getJsonArray("kept"), "id"));
    assertEquals(
        Map.of(DANGLING, "DANGLING", UNPINNED, "UNPINNED"),
        reasons(body.getJsonArray("removed"), "id"));
    assertEquals(11_000_000L, body.getLong("bytesReclaimed"));
    assertEquals(
        List.of("docker image rm " + DANGLING, "docker image rm old/thing:a old/thing:b"),
        callsStarting("docker image rm"));
    assertTrue(calls.stream().noneMatch(c -> c.contains(" -f") || c.contains("--force")));
    assertEquals(new JsonArray(), body.getJsonArray("failed"));
    assertEquals(Duration.ofSeconds(HostCleanup.GC_SECONDS), deadlines.getFirst());
  }

  @Test
  void onAnOwnTargetOnlyDanglingImagesGoAndAnUnpinnedOneIsKeptOutOfScope() {
    scope = HostCleanup.Scope.OWN;
    node();
    JsonObject body = cleanup.images(false, Duration.ofHours(2), List.of(), List.of()).body();

    assertEquals("OWN", body.getString("scope"));
    assertEquals(Map.of(DANGLING, "DANGLING"), reasons(body.getJsonArray("removed"), "id"));
    assertEquals("OUT_OF_SCOPE", reasons(body.getJsonArray("kept"), "id").get(UNPINNED));
    assertEquals("OUT_OF_SCOPE", reasons(body.getJsonArray("kept"), "id").get(PINNED));
    assertEquals(List.of("docker image rm " + DANGLING), callsStarting("docker image rm"));
  }

  @Test
  void anImageDryRunDecidesAndReportsButRemovesNothing() {
    node();
    JsonObject body = cleanup.images(true, Duration.ofHours(2), List.of(), List.of()).body();

    assertTrue(body.getBoolean("dryRun"));
    assertEquals(4, body.getJsonArray("removed").size());
    assertEquals(List.of(), callsStarting("docker image rm"));
  }

  @Test
  void aContainerListingDockerDidNotAnswerFailsTheRunBeforeAnyImageIsLookedAt() {
    answer("docker ps -a --no-trunc --format {{.Image}}", 1, "", "Cannot connect");
    HostCleanup.Report report = cleanup.images(false, null, List.of(), List.of());

    assertFalse(report.isOk());
    assertFalse(report.refused());
    assertTrue(report.failure().contains("Cannot connect"));
    assertEquals(List.of(), callsStarting("docker image"));
  }

  @Test
  void anImageDockerRefusesIsAFailedRowAndTheRunCarriesOn() {
    node();
    answer("docker image rm " + DANGLING, 1, "", "image has dependent child images");
    JsonObject body = cleanup.images(false, Duration.ofHours(2), List.of(), List.of()).body();

    assertEquals("UNPINNED", reasons(body.getJsonArray("removed"), "id").get(UNPINNED));
    assertNull(reasons(body.getJsonArray("removed"), "id").get(DANGLING));
    JsonObject failed = body.getJsonArray("failed").getJsonObject(0);
    assertEquals(DANGLING, failed.getString("id"));
    assertEquals("image has dependent child images", failed.getString("error"));
  }

  @Test
  void aRequestWithoutAMinAgeKeepsImagesOfTheLastSixHoursAndOneOfZeroKeepsNone() {
    node();
    JsonObject defaults =
        cleanup.images("{\"dryRun\":true,\"keep\":[\"registry.qits.example/pinned:7\"]}").body();
    assertEquals("TOO_YOUNG", reasons(defaults.getJsonArray("kept"), "id").get(YOUNG));
    assertEquals("PINNED", reasons(defaults.getJsonArray("kept"), "id").get(PINNED));
    JsonObject none = cleanup.images("{\"dryRun\":true,\"minAge\":\"PT0S\"}").body();
    assertEquals("UNPINNED", reasons(none.getJsonArray("removed"), "id").get(YOUNG));
  }

  @Test
  void aMissingBodyOrDryRunIsADryRunAndAMalformedOneIsRefused() {
    node();
    assertTrue(cleanup.images((String) null).body().getBoolean("dryRun"));
    assertTrue(cleanup.images("{\"minAge\":\"PT1H\"}").body().getBoolean("dryRun"));
    assertEquals(List.of(), callsStarting("docker image rm"));
    assertTrue(cleanup.images("{\"minAge\":\"two hours\"}").refused());
    assertTrue(cleanup.images("not json").refused());
    assertTrue(cleanup.buildCache("{\"dryRun\":false,\"keepStorageBytes\":-1}").refused());
  }

  @Test
  void imageLinesFoldPerIdAndReadSizeAndCreation() {
    var images =
        HostCleanup.readImages(
            UNPINNED + "|a|1|" + OLD + "|1.5GB\n" + UNPINNED + "|a|2|" + OLD + "|1.5GB\n");
    assertEquals(1, images.size());
    assertEquals(List.of("a:1", "a:2"), images.getFirst().tags());
    assertEquals(1_500_000_000L, images.getFirst().sizeBytes());
    assertEquals(Instant.parse("2026-08-18T02:46:43Z"), images.getFirst().createdAt());
  }

  // --- volumes -----------------------------------------------------------------------------------

  private void volumes() {
    answer(
        "docker volume ls --format {{.Name}}",
        String.join("\n", ANON_OLD, ANON_YOUNG, ANON_LABELLED, NAMED, MOUNTED));
    answer(
        "docker volume ls --filter dangling=true",
        String.join(
            "\n",
            ANON_OLD + "|",
            ANON_YOUNG + "|com.docker.volume.anonymous=",
            ANON_LABELLED + "|com.docker.volume.anonymous=,x=y",
            NAMED + "|com.docker.compose.project=db"));
    answer("docker volume inspect --format", "2026-12-01T10:00:00+01:00\n");
    answer(
        "docker volume inspect --format " + "{{.CreatedAt}}{{\"\\n\"}}{{range $k, $v := .Labels}}{{$k}}={{$v}}{{\"\\n\"}}{{end}} " + ANON_YOUNG,
        "2026-12-20T11:30:00Z\ncom.docker.volume.anonymous=\n");
  }

  @Test
  void onANodeTargetOnlyOldAnonymousVolumesNoContainerMountsAreRemoved() {
    volumes();
    JsonObject body = cleanup.volumes(false, Duration.ofHours(1)).body();

    assertEquals("NODE", body.getString("scope"));
    assertEquals(5, body.getInteger("examined"));
    assertEquals(
        Map.of(ANON_OLD, "ANONYMOUS_UNUSED", ANON_LABELLED, "ANONYMOUS_UNUSED"),
        reasons(body.getJsonArray("removed"), "name"));
    assertEquals(
        Map.of(ANON_YOUNG, "TOO_YOUNG", NAMED, "NAMED", MOUNTED, "IN_USE"),
        reasons(body.getJsonArray("kept"), "name"));
    assertEquals(new JsonObject().put("ANONYMOUS_UNUSED", 2), body.getJsonObject("removedByReason"));
    assertEquals(
        new JsonObject().put("IN_USE", 1).put("NAMED", 1).put("TOO_YOUNG", 1),
        body.getJsonObject("keptByReason"));
    assertEquals(
        List.of("docker volume rm " + ANON_OLD, "docker volume rm " + ANON_LABELLED),
        callsStarting("docker volume rm"));
  }

  @Test
  void onAnOwnTargetTheVolumeCleanupRemovesNothingAndKeepsEveryVolumeOutOfScope() {
    scope = HostCleanup.Scope.OWN;
    volumes();
    JsonObject body = cleanup.volumes(false, Duration.ofHours(1)).body();

    assertEquals("OWN", body.getString("scope"));
    assertEquals(0, body.getJsonArray("removed").size());
    assertEquals(new JsonObject().put("OUT_OF_SCOPE", 5), body.getJsonObject("keptByReason"));
    assertEquals(List.of(), callsStarting("docker volume rm"));
    assertEquals(List.of(), callsStarting("docker volume ls --filter"));
  }

  @Test
  void aVolumeDryRunRemovesNothing() {
    volumes();
    JsonObject body = cleanup.volumes(true, Duration.ofHours(1)).body();
    assertEquals(2, body.getJsonArray("removed").size());
    assertEquals(List.of(), callsStarting("docker volume rm"));
  }

  @Test
  void anonymityIsTheHexNameOrDockersLabel() {
    assertTrue(HostCleanup.anonymous(ANON_OLD, ""));
    assertTrue(HostCleanup.anonymous("x", "a=b,com.docker.volume.anonymous="));
    assertFalse(HostCleanup.anonymous("x", "com.docker.volume.anonymous.not=1"));
    assertFalse(HostCleanup.anonymous("a".repeat(63), ""));
  }

  // --- build cache -------------------------------------------------------------------------------

  @Test
  void theBuildCachePruneBoundsDockersCacheAndTheRunnersBuilderByTheKeepStorage() {
    scope = HostCleanup.Scope.OWN;
    answer("docker builder prune", 0, "ID\tRECLAIMABLE\nTotal:\t1.2GB\n", "Flag --keep-storage has been deprecated");
    answer("docker exec " + BUILDER, "Total:\t300MB\n");
    JsonObject body = cleanup.buildCache("{\"dryRun\":false}").body();

    assertEquals(
        List.of(
            "docker builder prune --all --force --keep-storage 10737418240",
            "docker exec " + BUILDER + " buildctl prune --keep-storage 10738"),
        calls);
    assertEquals(1_200_000_000L, body.getJsonObject("host").getLong("reclaimedBytes"));
    assertNull(body.getJsonObject("host").getString("error"));
    JsonObject own = body.getJsonArray("builders").getJsonObject(0);
    assertEquals(BUILDER, own.getString("container"));
    assertEquals(300_000_000L, own.getLong("reclaimedBytes"));
    assertEquals("OWN", body.getString("scope"));
  }

  @Test
  void onANodeTargetEveryBuildxBuilderIsPrunedToTheBuilderKeepStorage() {
    answer("docker ps -a --filter name=buildx_buildkit_", "buildx_buildkit_boot0\n");
    builder = Optional.empty();
    JsonObject body =
        cleanup
            .buildCache("{\"dryRun\":false,\"keepStorageBytes\":2000000000,\"builderKeepStorageBytes\":1000000}")
            .body();

    assertEquals(
        List.of(
            "docker builder prune --all --force --keep-storage 2000000000",
            "docker ps -a --filter name=buildx_buildkit_ --format {{.Names}}",
            "docker exec buildx_buildkit_boot0 buildctl prune --keep-storage 1"),
        calls);
    assertEquals("buildx_buildkit_boot0", body.getJsonArray("builders").getJsonObject(0).getString("container"));
  }

  @Test
  void aBuildCacheDryRunReadsEachCacheAndReclaimsNothing() {
    scope = HostCleanup.Scope.OWN;
    answer("docker buildx du", "Reclaimable:\t290MB\nTotal:\t1GB\n");
    JsonObject body = cleanup.buildCache(null).body();

    assertEquals(List.of("docker buildx du", "docker exec " + BUILDER + " buildctl du"), calls);
    assertTrue(body.getBoolean("dryRun"));
    assertEquals(0L, body.getJsonObject("host").getLong("reclaimedBytes"));
    assertEquals("Reclaimable: 290MB; Total: 1GB", body.getJsonObject("host").getString("detail"));
  }

  @Test
  void aCacheDockerFailsIsItsOwnErrorAndTheOthersStillRun() {
    scope = HostCleanup.Scope.OWN;
    answer("docker builder prune", 1, "", "buildx: permission denied");
    JsonObject body = cleanup.buildCache("{\"dryRun\":false}").body();

    assertEquals("buildx: permission denied", body.getJsonObject("host").getString("error"));
    assertEquals(1, body.getJsonArray("builders").size());
  }

  // --- through the docker frame ------------------------------------------------------------------

  @Test
  void theDockerFrameAnswersTheReportAMalformedRequestRefusedAndADockerFailureFailed() {
    DockerOperations ops =
        new DockerOperations(SystemRunnerIdentity.IDENTITY, TARGET, docker, cleanup);
    volumes();
    DockerResult ok =
        ops.answer(new Docker(ID, DockerOp.GC_VOLUMES, null, null, null, null, null, null));
    assertEquals(DockerStatus.OK, ok.status());
    assertTrue(new JsonObject(ok.body()).getBoolean("dryRun"));
    assertEquals(TARGET, new JsonObject(ok.body()).getString("targetId"));

    DockerResult refused =
        ops.answer(
            new Docker(ID, DockerOp.GC_IMAGES, null, null, null, null, null, "{\"minAge\":\"x\"}"));
    assertEquals(DockerStatus.REFUSED, refused.status());

    answer("docker ps -a --no-trunc --format {{.Image}}", 1, "", "Cannot connect");
    DockerResult failed =
        ops.answer(new Docker(ID, DockerOp.GC_IMAGES, null, null, null, null, null, null));
    assertEquals(DockerStatus.FAILED, failed.status());
    assertTrue(failed.body().contains("Cannot connect"));
  }

  @Test
  void aDockerOperationsWithoutAScopeIsOwn() {
    DockerOperations ops = new DockerOperations(SystemRunnerIdentity.IDENTITY, TARGET, docker);
    volumes();
    DockerResult ok =
        ops.answer(
            new Docker(ID, DockerOp.GC_VOLUMES, null, null, null, null, null, "{\"dryRun\":false}"));
    assertEquals("OWN", new JsonObject(ok.body()).getString("scope"));
    assertEquals(List.of(), callsStarting("docker volume rm"));
  }

  @Test
  void theScopeIsNodeOnlyWhenTheEstateSaysSo() {
    assertEquals(HostCleanup.Scope.NODE, HostCleanup.Scope.of("NODE"));
    assertEquals(HostCleanup.Scope.OWN, HostCleanup.Scope.of("OWN"));
    assertEquals(HostCleanup.Scope.OWN, HostCleanup.Scope.of(null));
    assertEquals(HostCleanup.Scope.OWN, HostCleanup.Scope.of("EVERYTHING"));
  }

  // --- the scheduled pass ------------------------------------------------------------------------

  private HousekeepingContext context() {
    return new HousekeepingContext(
        SystemRunnerIdentity.IDENTITY,
        TARGET,
        null,
        null,
        Duration.ofSeconds(10),
        Path.of("/tmp"),
        Clock.fixed(NOW, ZoneOffset.UTC),
        Logger.getLogger(HostCleanupTest.class));
  }

  @Test
  void theScheduledPassOnAnOwnTargetPrunesTheBuildCacheAloneAndNeverTouchesAnImage() {
    scope = HostCleanup.Scope.OWN;
    volumes();
    new HostCleanupPass(cleanup).run(context());

    assertEquals(
        List.of(
            "docker builder prune --all --force --keep-storage 10737418240",
            "docker exec " + BUILDER + " buildctl prune --keep-storage 10738"),
        calls);
  }

  @Test
  void theScheduledPassOnANodeTargetAlsoRemovesOldAnonymousVolumesButNeverAnImage() {
    volumes();
    node();
    new HostCleanupPass(cleanup).run(context());

    assertTrue(calls.getFirst().startsWith("docker builder prune --all --force --keep-storage"));
    assertEquals(
        List.of("docker volume rm " + ANON_OLD, "docker volume rm " + ANON_LABELLED),
        callsStarting("docker volume rm"));
    assertEquals(List.of(), callsStarting("docker image"));
    assertEquals(List.of(), callsStarting("docker ps -a --no-trunc"));
  }
}
