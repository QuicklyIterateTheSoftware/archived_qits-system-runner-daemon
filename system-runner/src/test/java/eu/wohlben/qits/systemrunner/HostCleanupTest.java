package eu.wohlben.qits.systemrunner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.runner.toolkit.DockerCommand;
import eu.wohlben.qits.runner.toolkit.HousekeepingContext;
import eu.wohlben.qits.runner.toolkit.RunnerDocker;
import eu.wohlben.qits.systemrunner.protocol.Docker;
import eu.wohlben.qits.systemrunner.protocol.DockerOp;
import eu.wohlben.qits.systemrunner.protocol.DockerResult;
import eu.wohlben.qits.systemrunner.protocol.DockerStatus;
import eu.wohlben.qits.systemrunner.protocol.DesiredState;
import eu.wohlben.qits.systemrunner.protocol.Estate;
import eu.wohlben.qits.systemrunner.protocol.Inventory;
import eu.wohlben.qits.systemrunner.protocol.LeaseEntry;
import eu.wohlben.qits.systemrunner.protocol.LeaseReport;
import eu.wohlben.qits.systemrunner.protocol.LeaseSpec;
import eu.wohlben.qits.systemrunner.protocol.LeaseState;
import eu.wohlben.qits.systemrunner.protocol.SlotType;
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

  /** qits-4367: whether an image build lease runs, and every pause the pass waited. */
  private boolean building;

  private final List<Duration> pauses = new ArrayList<>();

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
          Clock.fixed(NOW, ZoneOffset.UTC),
          () -> building,
          pauses::add);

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

  // --- pacing and the in-use ids (qits-4367) ---------------------------------------------------

  private static final String BIG = "sha256:" + "8".repeat(64);
  private static final String SMALL = "sha256:" + "9".repeat(64);
  private static final String MOVED = "sha256:" + "d".repeat(64);
  private static final String CONTAINER = "e".repeat(64);
  private static final String STOPPED = "f".repeat(64);

  private static final List<String> PINS = List.of("registry.qits.example/pinned:7");
  private static final List<String> PIN_PREFIXES = List.of("qits/build-images/");

  /** A 13.4 GB dangling image, a 5 MB one, and nothing in use. */
  private void bigAndSmall() {
    answer("docker image ls --all --no-trunc",
        String.join(
            "\n",
            BIG + "|<none>|<none>|" + OLD + "|13.4GB",
            SMALL + "|<none>|<none>|" + OLD + "|5MB"));
  }

  @Test
  void anImageOverTheSizeIsKeptBusyWhileAnImageBuildRunsAndASmallOneStillGoes() {
    bigAndSmall();
    building = true;
    JsonObject body = cleanup.images(false, Duration.ofHours(2), List.of(), List.of()).body();

    assertEquals(Map.of(BIG, "BUSY"), reasons(body.getJsonArray("kept"), "id"));
    assertEquals(Map.of(SMALL, "DANGLING"), reasons(body.getJsonArray("removed"), "id"));
    assertEquals(List.of("docker image rm " + SMALL), callsStarting("docker image rm"));
    assertEquals(new JsonArray(), body.getJsonArray("failed"));
    assertNull(body.getString("stopped"));

    // A dry run decides the same.
    JsonObject dry = cleanup.images(true, Duration.ofHours(2), List.of(), List.of()).body();
    assertEquals(Map.of(BIG, "BUSY"), reasons(dry.getJsonArray("kept"), "id"));
  }

  @Test
  void aBusyImageIsRemovedByTheNextPassOnceNoImageBuildRuns() {
    bigAndSmall();
    building = true;
    cleanup.images(false, Duration.ofHours(2), List.of(), List.of());
    building = false;
    JsonObject next = cleanup.images(false, Duration.ofHours(2), List.of(), List.of()).body();

    assertEquals("DANGLING", reasons(next.getJsonArray("removed"), "id").get(BIG));
    assertTrue(callsStarting("docker image rm").contains("docker image rm " + BIG));
    assertEquals(13_405_000_000L, next.getLong("bytesReclaimed"));
  }

  @Test
  void theSizeThresholdIsTheSettingsAndAnImageAtItGoesUnderABuild() {
    bigAndSmall();
    building = true;
    cleanup.settings(new HostCleanupSettings(13_400_000_000L, Duration.ZERO, Duration.ZERO));
    JsonObject body = cleanup.images(false, Duration.ofHours(2), List.of(), List.of()).body();
    assertEquals(
        Map.of(BIG, "DANGLING", SMALL, "DANGLING"), reasons(body.getJsonArray("removed"), "id"));
  }

  @Test
  void imagesAreRemovedOneAtATimeWithTheProbeBeforeEachAndThePauseBetween() {
    node();
    cleanup.settings(new HostCleanupSettings(1_000_000_000L, Duration.ofSeconds(7), Duration.ZERO));
    cleanup.images(false, Duration.ofHours(2), PINS, PIN_PREFIXES);

    List<String> paced =
        calls.stream()
            .filter(c -> c.startsWith("docker version") || c.startsWith("docker image rm"))
            .toList();
    assertEquals(
        List.of(
            "docker version --format {{.Server.Version}}",
            "docker image rm " + DANGLING,
            "docker version --format {{.Server.Version}}",
            "docker image rm old/thing:a old/thing:b"),
        paced);
    assertEquals(List.of(Duration.ofSeconds(7)), pauses, "a pause between two, none before one");
    assertEquals(
        Duration.ofSeconds(HostCleanup.LIVENESS_SECONDS),
        deadlines.get(calls.indexOf("docker version --format {{.Server.Version}}")));
  }

  @Test
  void theDefaultPauseIsTenSecondsAndADryRunNeitherPausesNorProbes() {
    assertEquals(Duration.ofSeconds(10), cleanup.settings().removalPause());
    assertEquals(1_000_000_000L, cleanup.settings().busyImageBytes());
    node();
    cleanup.images(true, Duration.ofHours(2), List.of(), List.of());
    assertEquals(List.of(), pauses);
    assertEquals(List.of(), callsStarting("docker version"));
  }

  @Test
  void aProbeDockerDoesNotAnswerStopsThePassAndTheRestAreNotAttemptedRatherThanFailed() {
    node();
    answers.put(
        "docker version", new RunnerDocker.Result(-1, "", "killed at its deadline", true, false));
    JsonObject body = cleanup.images(false, Duration.ofHours(2), List.of(), List.of()).body();

    assertEquals(List.of(), callsStarting("docker image rm"));
    assertEquals(1, callsStarting("docker version").size(), "one probe, then the pass stops");
    assertEquals(
        Map.of(DANGLING, "NOT_ATTEMPTED", UNPINNED, "NOT_ATTEMPTED"),
        Map.of(
            DANGLING, reasons(body.getJsonArray("kept"), "id").get(DANGLING),
            UNPINNED, reasons(body.getJsonArray("kept"), "id").get(UNPINNED)));
    assertEquals(0, body.getJsonArray("removed").size());
    assertEquals(new JsonArray(), body.getJsonArray("failed"));
    assertEquals(0L, body.getLong("bytesReclaimed"));
    assertTrue(body.getString("stopped").contains("did not answer within 10s"), body.encode());
  }

  @Test
  void aProbeThatFailsAfterTheFirstRemovalStopsTheRest() {
    node();
    List<RunnerDocker.Result> probes =
        new ArrayList<>(
            List.of(
                new RunnerDocker.Result(0, "29.1.0\n", "", false, false),
                new RunnerDocker.Result(1, "", "Cannot connect to the Docker daemon", false, false)));
    HostCleanup paced =
        new HostCleanup(
            TARGET,
            DockerCommand.of(
                "docker",
                Duration.ofSeconds(10),
                (argv, deadline) -> {
                  String line = String.join(" ", argv);
                  if (line.startsWith("docker version")) {
                    calls.add(line);
                    return probes.removeFirst();
                  }
                  return docker.run(argv, deadline);
                }),
            () -> scope,
            () -> Set.of("registry.qits.example/qits/workspace:1"),
            Optional::empty,
            Clock.fixed(NOW, ZoneOffset.UTC),
            () -> false,
            pauses::add);
    JsonObject body = paced.images(false, Duration.ofHours(2), PINS, PIN_PREFIXES).body();

    assertEquals(List.of("docker image rm " + DANGLING), callsStarting("docker image rm"));
    assertEquals("NOT_ATTEMPTED", reasons(body.getJsonArray("kept"), "id").get(UNPINNED));
    assertTrue(body.getString("stopped").contains("Cannot connect"), body.encode());
  }

  @Test
  void anImageAContainerRunsOnIsKeptInUseByItsIdEvenAfterItsTagHasMoved() {
    // The container was created from app:1, which now names another image: by reference, the one
    // it runs on looks unused (2026-12-22, 460e3dee7a04 and stopped container 212a7e61f458).
    answer("docker ps -a --no-trunc --format {{.Image}}", "registry.qits.example/app:1\n");
    answer("docker ps -a -q --no-trunc", CONTAINER + "\n" + STOPPED + "\n");
    answer(
        "docker inspect --type container --format {{.Image}}", MOVED + "\n" + SMALL + "\n");
    answer(
        "docker image ls --all --no-trunc",
        String.join(
            "\n",
            MOVED + "|<none>|<none>|" + OLD + "|900MB",
            SMALL + "|old/app|2|" + OLD + "|5MB",
            BIG + "|registry.qits.example/app|1|" + OLD + "|13.4GB"));
    JsonObject body = cleanup.images(false, Duration.ofHours(2), List.of(), List.of()).body();

    assertEquals(
        Map.of(MOVED, "IN_USE", SMALL, "IN_USE", BIG, "IN_USE"),
        reasons(body.getJsonArray("kept"), "id"));
    assertEquals(List.of(), callsStarting("docker image rm"));
    assertEquals(
        List.of("docker inspect --type container --format {{.Image}} " + CONTAINER + " " + STOPPED),
        callsStarting("docker inspect"));
  }

  @Test
  void theContainersAreInspectedInBatches() {
    StringBuilder ids = new StringBuilder();
    for (int i = 0; i < HostCleanup.INSPECT_BATCH + 1; i++) {
      ids.append(String.format("%064x", i + 1)).append('\n');
    }
    answer("docker ps -a -q --no-trunc", ids.toString());
    bigAndSmall();
    cleanup.images(true, null, List.of(), List.of());
    List<String> inspects = callsStarting("docker inspect");
    assertEquals(2, inspects.size());
    assertEquals(HostCleanup.INSPECT_BATCH + 6, inspects.get(0).split(" ").length);
    assertEquals(1 + 6, inspects.get(1).split(" ").length);
  }

  @Test
  void aContainerGoneBetweenTheListingAndTheInspectProtectsNothingButAnyOtherFailureFailsThePass() {
    bigAndSmall();
    answer("docker ps -a -q --no-trunc", CONTAINER + "\n" + STOPPED + "\n");
    answer(
        "docker inspect --type container",
        1,
        SMALL + "\n",
        "Error response from daemon: No such container: " + STOPPED);
    HostCleanup.Report gone = cleanup.images(false, Duration.ofHours(2), List.of(), List.of());
    assertTrue(gone.isOk());
    assertEquals("IN_USE", reasons(gone.body().getJsonArray("kept"), "id").get(SMALL));

    calls.clear();
    answer("docker inspect --type container", 1, "", "permission denied");
    HostCleanup.Report broken = cleanup.images(false, Duration.ofHours(2), List.of(), List.of());
    assertFalse(broken.isOk());
    assertTrue(broken.failure().contains("permission denied"), broken.failure());
    assertEquals(List.of(), callsStarting("docker image"));

    answers.put(
        "docker ps -a -q --no-trunc", new RunnerDocker.Result(-1, "", "", true, false));
    HostCleanup.Report late = cleanup.images(false, Duration.ofHours(2), List.of(), List.of());
    assertFalse(late.isOk());
    assertTrue(late.failure().contains("docker ps -a -q did not answer"), late.failure());
  }

  @Test
  void anImageBuildRunsWhileTheEstateWantsOneTheLastInventoryDoesNotReportEnded() {
    LeaseSpec spec = new LeaseSpec("registry.qits.example/qits/build-images/x:1", Map.of(), "1000", null);
    LeaseEntry build =
        new LeaseEntry("b1", SlotType.IMAGE_BUILD, DesiredState.RUNNING, spec, "h", null, null);
    LeaseEntry workspace =
        new LeaseEntry("w1", SlotType.WORKSPACE, DesiredState.RUNNING, spec, "h", null, null);
    Estate estate = new Estate(List.of(build, workspace), List.of());

    assertFalse(SystemRunnerDomain.imageBuildRunning(null, null));
    assertTrue(SystemRunnerDomain.imageBuildRunning(estate, null), "not reported yet: running");
    assertTrue(
        SystemRunnerDomain.imageBuildRunning(
            estate, inventory(new LeaseReport("b1", LeaseState.RUNNING, "h", null, null))));
    assertFalse(
        SystemRunnerDomain.imageBuildRunning(
            estate, inventory(new LeaseReport("b1", LeaseState.EXITED, "h", 0, null))));
    assertFalse(
        SystemRunnerDomain.imageBuildRunning(
            new Estate(List.of(workspace), List.of()), null),
        "a workspace is no image build");
    assertFalse(
        SystemRunnerDomain.imageBuildRunning(
            new Estate(
                List.of(
                    new LeaseEntry(
                        "b1", SlotType.IMAGE_BUILD, DesiredState.ENDED, null, "h", null, null)),
                List.of()),
            null),
        "an ended one is not wanted");
  }

  private static Inventory inventory(LeaseReport... leases) {
    return new Inventory(List.of(leases), List.of());
  }

  @Test
  void theSettingsAreReadFromTheEnvironmentAndAnUnreadableOneIsTheDefault() {
    Map<String, String> env =
        Map.of(
            "QITS_SYSTEM_RUNNER_GC_BUSY_IMAGE_SIZE", "512MiB",
            "QITS_SYSTEM_RUNNER_GC_REMOVAL_PAUSE", "3",
            "QITS_SYSTEM_RUNNER_DISK_USAGE_BACKOFF", "PT30M");
    HostCleanupSettings read = HostCleanupSettings.parse(SystemRunnerIdentity.IDENTITY, env::get);
    assertEquals(new HostCleanupSettings(512L * 1024 * 1024, Duration.ofSeconds(3), Duration.ofMinutes(30)), read);
    assertEquals(
        HostCleanupSettings.DEFAULTS,
        HostCleanupSettings.parse(SystemRunnerIdentity.IDENTITY, key -> null));
    HostCleanupSettings bad =
        HostCleanupSettings.parse(
            SystemRunnerIdentity.IDENTITY,
            Map.of(
                    "QITS_SYSTEM_RUNNER_GC_BUSY_IMAGE_SIZE", "huge",
                    "QITS_SYSTEM_RUNNER_GC_REMOVAL_PAUSE", "-PT1S",
                    "QITS_SYSTEM_RUNNER_DISK_USAGE_BACKOFF", "soon")
                ::get);
    assertEquals(HostCleanupSettings.DEFAULTS, bad);
    assertNotNull(HostCleanupSettings.size("2GB").orElse(null));
    assertEquals(2_000_000_000L, HostCleanupSettings.size("2GB").orElseThrow());
    assertEquals(Duration.ZERO, HostCleanupSettings.duration("PT0S").orElseThrow());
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
