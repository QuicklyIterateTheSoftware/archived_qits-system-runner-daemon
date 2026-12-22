package eu.wohlben.qits.systemrunner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.containers.driver.ContainersDriver;
import eu.wohlben.qits.runner.toolkit.RunnerDocker;
import eu.wohlben.qits.runner.toolkit.RunnerIdentity;
import eu.wohlben.qits.runner.toolkit.testing.FakeDocker;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/**
 * The release work (qits-3601): a request's work volume bound to its directory in the target's
 * release work volume, made by two root helpers from the runner's own image, and its directory
 * removed after a purge.
 */
@EnabledOnOs(OS.LINUX)
class ReleaseWorkTest {

  private static final RunnerIdentity IDENTITY = SystemRunnerIdentity.IDENTITY;
  private static final String TARGET = "r1";
  private static final String ROOT = "qits-system-runner-release-work-r1";
  private static final String KEY = "rel-qrels-rr-1";
  private static final String WORK = "qits-system-runner-work-rel-qrels-rr-1-r1";
  private static final String GIT = "qits-system-runner-work-rel-qrels-rr-1-git-r1";
  private static final String SELF_IMAGE = "registry.example/qits/qits-system-runner:2026.1209.1";
  private static final String MOUNTPOINT = "/var/lib/docker/volumes/" + ROOT + "/_data";
  private static final Duration DEADLINE = Duration.ofSeconds(10);

  @TempDir Path dir;

  private FakeDocker docker;
  private RunnerDocker runner;
  private ContainersDriver driver;
  private final AtomicReference<Optional<String>> image =
      new AtomicReference<>(Optional.of(SELF_IMAGE));
  private ReleaseWork work;

  @BeforeEach
  void setUp() throws Exception {
    docker = new FakeDocker(dir);
    runner = new RunnerDocker(IDENTITY, docker.binary(), DEADLINE);
    driver = runner.driver();
    work =
        new ReleaseWork(
            IDENTITY,
            TARGET,
            runner,
            new TargetVolumes(IDENTITY, TARGET, ExternalVolumes.NONE),
            image::get);
  }

  private void absent(String volume) throws Exception {
    docker.answerFor("volume-inspect", volume, 1, "", "Error: No such volume: " + volume);
  }

  @Test
  void aRequestVolumeIsBoundToItsDirectoryWhichAHelperMakesFirst() throws Exception {
    absent(WORK);
    docker.answerFor("volume-inspect", ROOT, 0, MOUNTPOINT + "\n", "");
    assertEquals(ROOT, work.volume());
    assertFalse(work.active());
    work.active(true);
    assertTrue(work.active());

    assertFalse(work.made(KEY));
    assertEquals(Optional.empty(), work.ensure(driver, KEY, DEADLINE));
    assertTrue(work.made(KEY), "its directory is there now");

    assertEquals(Map.of("qits.system.runner", TARGET), docker.volumes().get(ROOT), "labelled");
    List<List<String>> runs = docker.calls("run");
    assertEquals(2, runs.size(), runs::toString);
    List<String> made = work.mkdirArgv(SELF_IMAGE, KEY);
    assertEquals(made.subList(1, made.size()), runs.get(0));
    List<String> mkdir = runs.get(0);
    assertTrue(mkdir.contains("--rm"), mkdir::toString);
    assertTrue(mkdir.contains(ROOT + ":/work"), mkdir::toString);
    assertEquals(List.of(SELF_IMAGE, "-c", ReleaseWork.MKDIR, "sh", KEY),
        mkdir.subList(mkdir.size() - 5, mkdir.size()));
    List<String> bind = runs.get(1);
    String mount = bind.get(bind.indexOf("--mount") + 1);
    assertEquals(
        "type=volume,source="
            + WORK
            + ",target=/v,volume-driver=local,volume-opt=type=none,volume-opt=o=bind,"
            + "volume-opt=device="
            + MOUNTPOINT
            + "/"
            + KEY
            + ",volume-label=qits.system.runner=r1,volume-label=qits.system.runner.work-key="
            + KEY,
        mount);
    assertEquals("/bin/true", bind.get(bind.indexOf("--entrypoint") + 1));
  }

  /**
   * qits-3956: a node where a preparer ran binds request volumes while the preparer is replaced (no
   * preparer in the estate for a moment); only a node that never ran one makes them plain.
   */
  @Test
  void aNodeWhereAPreparerRanBindsWhileItIsReplaced() throws Exception {
    absent(ROOT);
    assertFalse(work.binds(), "no preparer, never one: plain, as before");
    work.active(true);
    assertTrue(work.binds(), "a preparer runs");
    work.active(false);
    docker.answerFor("volume-inspect", ROOT, 0, ROOT + "\n", "");
    assertTrue(work.binds(), "its release work volume is there: a preparer ran");
    absent(ROOT);
    assertTrue(work.binds(), "kept: one that ran is not forgotten in a gap");
  }

  /**
   * qits-4724: a request's volume held on a node whose first preparer is yet to come is bound, so
   * that preparer sees it; a runner that does not know its image yet makes none for now.
   */
  @Test
  void aHeldVolumeIsBoundBeforeTheFirstPreparerComes() throws Exception {
    absent(ROOT);
    assertTrue(work.bindsHeld());
    image.set(Optional.empty());
    assertFalse(work.bindsHeld());
    assertTrue(work.unsure().isPresent(), "its own image is not known yet: nor plain, for now");
    image.set(Optional.of(SELF_IMAGE));
    assertTrue(work.bindsHeld(), "asked again");
    assertEquals(Optional.empty(), work.unsure());
    docker.answerFor("volume-inspect", ROOT, 1, "", "Cannot connect to the Docker daemon");
    assertFalse(work.bindsHeld());
    assertTrue(work.unsure().isPresent(), "nor plain, for now");
  }

  @Test
  void aNodeWhoseDockerCannotSayIsAskedAgain() throws Exception {
    docker.answerFor("volume-inspect", ROOT, 1, "", "Cannot connect to the Docker daemon");
    assertFalse(work.binds());
    assertTrue(work.unsure().orElseThrow().contains("Cannot connect"), "nor plain, for now");
    docker.answerFor("volume-inspect", ROOT, 0, ROOT + "\n", "");
    assertTrue(work.binds(), "asked again, not kept");
    assertEquals(Optional.empty(), work.unsure());
  }

  @Test
  void aVolumeThatIsThereAlreadyIsKeptAsItIs() throws Exception {
    docker.answerFor("volume-inspect", WORK, 0, WORK + "|\n", "");
    assertEquals(Optional.empty(), work.ensure(driver, KEY, DEADLINE));
    assertTrue(docker.calls("run").isEmpty());
    assertFalse(work.made(KEY), "a plain volume has no directory in the release work volume");
    // a plain one is asked once: it never becomes bound
    int inspects = docker.calls("volume").size();
    assertEquals(Optional.empty(), work.ensure(driver, KEY, DEADLINE));
    assertEquals(inspects, docker.calls("volume").size());
  }

  @Test
  void aBoundVolumeThatIsThereAlreadyHasItsDirectory() throws Exception {
    // after a restart: the volume was bound by the runner before
    docker.answerFor("volume-inspect", WORK, 0, WORK + "|" + MOUNTPOINT + "/" + KEY + "\n", "");
    assertEquals(Optional.empty(), work.ensure(driver, KEY, DEADLINE));
    assertTrue(docker.calls("run").isEmpty());
    assertTrue(work.made(KEY));
    // known made: no docker call again
    int inspects = docker.calls("volume").size();
    assertEquals(Optional.empty(), work.ensure(driver, KEY, DEADLINE));
    assertEquals(inspects, docker.calls("volume").size());
    // a purge forgets it
    absent(ROOT);
    work.remove(KEY, DEADLINE);
    assertFalse(work.made(KEY));
  }

  @Test
  void eachStepThatFailsSaysWhy() throws Exception {
    assertTrue(work.ensure(driver, "Not_A_Key", DEADLINE).orElseThrow().contains("cannot be part"));

    docker.answerFor("volume-inspect", WORK, 1, "", "Cannot connect to the Docker daemon");
    assertTrue(
        work.ensure(driver, KEY, DEADLINE).orElseThrow().contains("could not say whether"));

    absent(WORK);
    image.set(Optional.empty());
    assertTrue(work.ensure(driver, KEY, DEADLINE).orElseThrow().contains("no image of its own"));
    image.set(Optional.of(SELF_IMAGE));

    docker.answerFor("volume-inspect", ROOT, 0, "not-a-path\n", "");
    assertTrue(work.ensure(driver, KEY, DEADLINE).orElseThrow().contains("did not say where"));

    docker.answerFor("volume-inspect", ROOT, 0, MOUNTPOINT + "\n", "");
    docker.answer("run-rm", 1, "", "/work/" + KEY + " is a symlink");
    assertTrue(
        work.ensure(driver, KEY, DEADLINE).orElseThrow().contains("is a symlink"),
        "the directory helper's own words");

    // the directory helper ends with the key, the bind helper with the image
    docker.answerFor("run-rm", KEY, 0, "", "");
    docker.answerFor("run-rm", SELF_IMAGE, 1, "", "invalid mount config");
    Optional<String> bound = work.ensure(driver, KEY, DEADLINE);
    assertTrue(bound.orElseThrow().contains("invalid mount config"), bound::toString);
  }

  @Test
  void aRootVolumeDockerCannotMakeFailsTheRequestVolume() throws Exception {
    absent(WORK);
    docker.answer("volume-create", 1, "", "no space left on device");
    assertTrue(work.ensure(driver, KEY, DEADLINE).orElseThrow().contains("could not create"));
  }

  @Test
  void aPurgedRequestsDirectoryIsRemovedByAHelperWhenTheReleaseWorkVolumeExists() throws Exception {
    absent(ROOT);
    work.remove(KEY, DEADLINE);
    assertTrue(docker.calls("run").isEmpty(), "no release work volume: nothing to remove");

    docker.answerFor("volume-inspect", ROOT, 0, ROOT + "\n", "");
    work.remove(KEY, DEADLINE);
    List<String> rm = docker.calls("run").getLast();
    assertEquals(List.of(SELF_IMAGE, "-c", ReleaseWork.REMOVE, "sh", KEY),
        rm.subList(rm.size() - 5, rm.size()));
    assertTrue(rm.contains(ROOT + ":/work"));
    List<String> removal = work.removeArgv(SELF_IMAGE, KEY);
    assertEquals(removal.subList(1, removal.size()), rm);

    int before = docker.calls("run").size();
    work.remove("Not_A_Key", DEADLINE);
    image.set(Optional.empty());
    work.remove(KEY, DEADLINE);
    assertEquals(before, docker.calls("run").size(), "no helper for a bad key or without an image");

    image.set(Optional.of(SELF_IMAGE));
    docker.answer("run-rm", 1, "", "busy");
    work.remove(KEY, DEADLINE); // logged, never thrown
    docker.answerFor("volume-inspect", ROOT, 1, "", "Cannot connect to the Docker daemon");
    work.remove(KEY, DEADLINE); // logged, never thrown
  }

  /** Only docker's "no such volume" means that no preparer ran here: a plain volume stays plain. */
  @Test
  void anyOtherAnswerThanNoSuchVolumeIsNoNodeWithoutAPreparer() throws Exception {
    docker.answerFor("volume-inspect", ROOT, 1, "", "Error response from daemon: database locked");
    assertFalse(work.binds());
    assertTrue(work.unsure().orElseThrow().contains("database locked"));
    absent(ROOT);
    assertFalse(work.binds());
    assertEquals(Optional.empty(), work.unsure());
  }

  private static final String LISTED =
      "{{.ID}}|{{.State}}|{{.Label \"qits.system.runner.lease\"}}";

  /** What docker lists of this runner's containers that mount the release work volume. */
  private void mounting(String... lines) throws Exception {
    docker.answerFor("ps", LISTED, 0, String.join("\n", lines) + "\n", "");
  }

  private void args(String id, String script, String key) throws Exception {
    docker.answerFor("inspect", id, 0,
        new io.vertx.core.json.JsonArray(List.of("-c", script, "sh", key)).encode() + "\n", "");
  }

  private void requestVolumeAbsent() throws Exception {
    docker.answerFor("volume-inspect", ROOT, 0, MOUNTPOINT + "\n", "");
    absent(WORK);
  }

  /** qits-4383: a purge that is still at work must not delete what a new hold of the key makes. */
  @Test
  void aDirectoryIsNotMadeAgainWhileItsPurgeRunsAndThenFromNothing() throws Exception {
    docker.answerFor("volume-inspect", ROOT, 0, ROOT + "\n", "");
    docker.answerFor("run-rm", KEY, 0, "", "");
    docker.hang("run-rm+" + KEY, 2);
    work.remove(KEY, Duration.ofSeconds(1));
    docker.hang("run-rm+" + KEY, 0);
    requestVolumeAbsent();
    int runs = docker.calls("run").size();

    // the helper, and one of a runner before this one, under any name
    mounting("p1|running|");
    args("p1", ReleaseWork.REMOVE, KEY);
    String why = work.ensure(driver, KEY, DEADLINE).orElseThrow();
    assertTrue(why.contains("still purges") && DockerSilence.unsettled(why), why);
    assertFalse(work.made(KEY));
    assertEquals(runs, docker.calls("run").size(), "nothing is made beside it");
    assertTrue(docker.calls("rm").isEmpty(), "and it is not cut off");

    mounting();
    assertEquals(Optional.empty(), work.ensure(driver, KEY, DEADLINE));
    List<List<String>> made = docker.calls("run").subList(runs, docker.calls("run").size());
    assertTrue(made.get(0).contains(ReleaseWork.REMOVE), "what is left goes first: " + made);
    assertTrue(made.get(1).contains(ReleaseWork.MKDIR), made::toString);
  }

  /** One that was cut off is removed, and the rest of its work done before the directory is made. */
  @Test
  void aPurgeThatWasCutOffIsFinishedFirst() throws Exception {
    requestVolumeAbsent();
    mounting("p1|exited|");
    args("p1", ReleaseWork.REMOVE, KEY);
    docker.answerFor("rm", "p1", 1, "", "removal of container p1 is already in progress");
    String why = work.ensure(driver, KEY, DEADLINE).orElseThrow();
    assertTrue(DockerSilence.unsettled(why), why);
    assertTrue(docker.calls("run").isEmpty());

    docker.answerFor("rm", "p1", 0, "", "");
    assertEquals(Optional.empty(), work.ensure(driver, KEY, DEADLINE));
    assertTrue(docker.calls("run").get(0).contains(ReleaseWork.REMOVE));
    assertTrue(docker.calls("run").get(1).contains(ReleaseWork.MKDIR));
  }

  /** The preparer mounts the same volume, and so do helpers of other requests. */
  @Test
  void aLeasesContainerOrAnotherRequestsHelperIsNeverTouched() throws Exception {
    requestVolumeAbsent();
    mounting("lease1|exited|8273c743", "p2|exited|", "m1|running|");
    args("lease1", ReleaseWork.REMOVE, KEY);
    args("p2", ReleaseWork.REMOVE, "rel-other-rr-2");
    args("m1", ReleaseWork.MKDIR, KEY);
    assertEquals(Optional.empty(), work.ensure(driver, KEY, DEADLINE));
    assertTrue(docker.calls("rm").isEmpty(), docker.calls()::toString);
    assertTrue(docker.calls("run").stream().noneMatch(c -> c.contains(ReleaseWork.REMOVE)));
    List<String> ps = docker.calls("ps").getLast();
    assertTrue(ps.contains("volume=" + ROOT) && ps.contains("label=qits.system.runner=r1"),
        ps::toString);
  }

  // --- the request's git store, read-only to its steps (qits-3510) -----------------------------

  /** A request's directory made, its volume bound: what a GIT_READ_ONLY lease's create finds. */
  private void made() throws Exception {
    absent(WORK);
    docker.answerFor("volume-inspect", ROOT, 0, MOUNTPOINT + "\n", "");
    work.active(true);
    assertEquals(Optional.empty(), work.ensure(driver, KEY, DEADLINE));
  }

  @Test
  void aRequestsGitVolumeIsBoundToItsGitDirectoryWhichTheHelperMakesFirstEveryTime()
      throws Exception {
    made();
    List<String> plainMkdir = docker.calls("run").get(0);
    assertEquals(
        List.of("sh", KEY), plainMkdir.subList(plainMkdir.size() - 2, plainMkdir.size()),
        "a request without the policy gets no git directory: an old checkout's lock stays free");
    int before = docker.calls("run").size();
    absent(GIT);

    assertEquals(Optional.empty(), work.ensureGit(driver, KEY, DEADLINE));

    List<List<String>> runs = docker.calls("run").subList(before, docker.calls("run").size());
    assertEquals(2, runs.size(), runs::toString);
    List<String> mkdir = runs.get(0);
    List<String> expected = work.mkdirArgv(SELF_IMAGE, KEY, true);
    assertEquals(expected.subList(1, expected.size()), mkdir);
    assertEquals(
        List.of(SELF_IMAGE, "-c", ReleaseWork.MKDIR, "sh", KEY, "git"),
        mkdir.subList(mkdir.size() - 6, mkdir.size()));
    List<String> bind = runs.get(1);
    assertEquals(
        "type=volume,source="
            + GIT
            + ",target=/v,volume-driver=local,volume-opt=type=none,volume-opt=o=bind,"
            + "volume-opt=device="
            + MOUNTPOINT
            + "/"
            + KEY
            + "/git"
            + ",volume-label=qits.system.runner=r1,volume-label=qits.system.runner.work-key="
            + KEY,
        bind.get(bind.indexOf("--mount") + 1));

    // bound already, to its own directory: the helper runs again (a symlink planted since is
    // refused), the volume is kept
    docker.answerFor(
        "volume-inspect", GIT, 0, GIT + "|" + MOUNTPOINT + "/" + KEY + "/git\n", "");
    int again = docker.calls("run").size();
    assertEquals(Optional.empty(), work.ensureGit(driver, KEY, DEADLINE));
    assertEquals(again + 1, docker.calls("run").size(), "the directory helper alone");
  }

  @Test
  void aGitVolumeIsRefusedUnboundElsewhereOrWithoutItsDirectory() throws Exception {
    assertTrue(
        work.ensureGit(driver, KEY, DEADLINE).orElseThrow().contains("not bound into"),
        "a request whose work volume is not bound has no git directory to mount");
    made();
    docker.answerFor("volume-inspect", GIT, 0, GIT + "|/somewhere/else\n", "");
    assertTrue(
        work.ensureGit(driver, KEY, DEADLINE).orElseThrow().contains("is not bound to"),
        "never mounted when it names another directory");
    docker.answerFor("run-rm", "git", 1, "", "/work/" + KEY + "/git is a symlink");
    assertTrue(
        work.ensureGit(driver, KEY, DEADLINE).orElseThrow().contains("git is a symlink"),
        "the directory helper's own words");
    docker.answerFor("run-rm", "git", 0, "", "");
    absent(GIT);
    docker.answerFor("run-rm", SELF_IMAGE, 1, "", "invalid mount config");
    assertTrue(
        work.ensureGit(driver, KEY, DEADLINE).orElseThrow().contains("invalid mount config"));
    image.set(Optional.empty());
    assertTrue(work.ensureGit(driver, KEY, DEADLINE).orElseThrow().contains("no image of its own"));
  }

  @Test
  void theDirectoryHelperMakesTheGitDirectoryOnlyWhenAskedAndNeverThroughASymlink()
      throws Exception {
    Path root = Files.createDirectories(dir.resolve("release-work"));
    // MKDIR as the helper runs it, with the release work volume here and no chown to root
    String script =
        ReleaseWork.MKDIR
            .replace("chown 0:0 " + ReleaseWork.ROOT + "\n", "")
            .replace(ReleaseWork.ROOT, root.toString());
    assertEquals(0, sh(script, KEY));
    assertTrue(Files.isDirectory(root.resolve(KEY)));
    assertFalse(Files.exists(root.resolve(KEY).resolve("git")), "not without git");
    assertEquals(0, sh(script, KEY, "git"));
    assertTrue(Files.isDirectory(root.resolve(KEY).resolve("git")));
    assertEquals(
        "rwxrwxrwx",
        PosixFilePermissions.toString(
            Files.getPosixFilePermissions(root.resolve(KEY).resolve("git"))),
        "the preparer's checkout writes it");
    assertEquals(0, sh(script, KEY, "git"), "again is nothing");

    String other = "rel-qrels-rr-2";
    Files.createDirectories(root.resolve(other));
    Files.createSymbolicLink(root.resolve(other).resolve("git"), Path.of("/"));
    assertEquals(1, sh(script, other, "git"), "a symlink is never made a bind source");
  }

  private static int sh(String script, String... args) throws Exception {
    List<String> argv = new java.util.ArrayList<>(List.of("sh", "-c", script, "sh"));
    argv.addAll(List.of(args));
    Process p = new ProcessBuilder(argv).redirectErrorStream(true).start();
    p.getInputStream().readAllBytes();
    return p.waitFor();
  }

  @Test
  void aPurgeRemovesTheGitVolumeBeforeTheDirectory() throws Exception {
    docker.volume(GIT, Map.of("qits.system.runner", TARGET));
    docker.answerFor("volume-inspect", ROOT, 0, ROOT + "\n", "");
    work.remove(driver, KEY, DEADLINE);
    assertFalse(docker.volumes().containsKey(GIT), "the git volume is gone");
    List<List<String>> calls = docker.calls();
    int rm = -1;
    int helper = -1;
    for (int i = 0; i < calls.size(); i++) {
      List<String> c = calls.get(i);
      if (c.size() > 2 && c.get(0).equals("volume") && c.get(1).equals("rm") && c.contains(GIT)) {
        rm = i;
      }
      if (c.get(0).equals("run") && c.contains(ReleaseWork.REMOVE)) {
        helper = i;
      }
    }
    assertTrue(rm >= 0 && helper > rm, calls::toString);

    // none there counts as gone, and the directory still goes
    int before = docker.calls("run").size();
    work.remove(driver, KEY, DEADLINE);
    assertEquals(before + 1, docker.calls("run").size());
  }
}
