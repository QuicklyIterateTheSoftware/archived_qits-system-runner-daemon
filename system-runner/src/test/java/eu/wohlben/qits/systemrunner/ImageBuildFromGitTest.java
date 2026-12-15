package eu.wohlben.qits.systemrunner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.containers.driver.spec.ContainerSpec;
import eu.wohlben.qits.systemrunner.protocol.DesiredState;
import eu.wohlben.qits.systemrunner.protocol.ImageBuild;
import eu.wohlben.qits.systemrunner.protocol.LeaseEntry;
import eu.wohlben.qits.systemrunner.protocol.LeaseRepository;
import eu.wohlben.qits.systemrunner.protocol.LeaseSpec;
import eu.wohlben.qits.systemrunner.protocol.Limits;
import eu.wohlben.qits.systemrunner.protocol.SlotImages;
import eu.wohlben.qits.systemrunner.protocol.SlotType;
import eu.wohlben.qits.systemrunner.protocol.SystemRunnerProtocol;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * qits-3952: an image build from the git host. An IMAGE_BUILD entry that names a repository runs
 * under {@link SlotPolicy#IMAGE_BUILD_GIT}: no work volume, and a wrapper that fetches the commit
 * and builds from it. An entry that names a worktree still builds from its work volume.
 */
class ImageBuildFromGitTest {

  private static final String REGISTRY = "registry.qits.example.eu/qits/";
  private static final SlotImages IMAGES =
      new SlotImages(
          REGISTRY + "ci-",
          REGISTRY + "workspace",
          REGISTRY + "project-agent",
          REGISTRY + "agent",
          REGISTRY + "build-images");
  private static final String IMAGE = REGISTRY + "build-images/ci-slot:2026.1215.1";
  private static final String SHA = "0123456789abcdef0123456789abcdef01234567";
  private static final String URL = "https://githost.qits.example.eu/git/qits/qits-x-service";
  private static final LeaseRepository REPO =
      new LeaseRepository("11111111-2222-3333-4444-555555555555", "qits-x-service");
  private static final SlotPolicy.Build BUILD =
      new SlotPolicy.Build("qits-system-runner-build-1a2b3c4d", "tcp://buildkitd:1234", 1);
  private static final String LEASES = "qits-system-runner-leases-1a2b3c4d";

  private static ImageBuild push(String worktree) {
    return new ImageBuild(
        worktree,
        ".",
        "docker",
        "Dockerfile",
        null,
        "registry.qits.example.eu/qits/x:2026.1215.1",
        true,
        null,
        Map.of("QITS_DOMAIN", "example.eu"),
        List.of(),
        "registry.qits.example.eu/qits/x:2026.1214.1",
        true);
  }

  private static Map<String, String> gitEnv() {
    Map<String, String> env = new HashMap<>();
    env.put(SystemRunnerProtocol.IMAGE_BUILD_REGISTRY_AUTH, "{}");
    env.put(SystemRunnerProtocol.IMAGE_BUILD_GIT_URL, URL);
    env.put(SystemRunnerProtocol.IMAGE_BUILD_GIT_SHA, SHA);
    env.put(SystemRunnerProtocol.IMAGE_BUILD_GIT_TOKEN, "tok");
    return env;
  }

  private static LeaseEntry entry(
      Map<String, String> env, String workKey, LeaseRepository repo, ImageBuild build) {
    return new LeaseEntry(
        "l1",
        SlotType.IMAGE_BUILD,
        DesiredState.RUNNING,
        new LeaseSpec(IMAGE, env, "1001", new Limits("6000m", null, null, null, null)),
        "h1",
        workKey,
        null,
        0,
        null,
        null,
        repo,
        build);
  }

  @Test
  void anImageBuildThatNamesARepositoryBuildsFromGitWithNoWorkVolume() {
    LeaseEntry git = entry(gitEnv(), null, REPO, push(null));
    SlotPolicy policy = SlotPolicy.of(git);
    assertSame(SlotPolicy.IMAGE_BUILD_GIT, policy);
    assertEquals(SlotType.IMAGE_BUILD, policy.type);
    assertFalse(policy.workVolume, "no work volume: any release target may run it");
    assertEquals(null, policy.workKeyPrefix);
    assertTrue(policy.buildNetwork);
    assertTrue(policy.injectsBuildkitHost);
    assertTrue(policy.capDropAll);
    assertTrue(policy.noNewPrivileges);
    assertFalse(policy.step);
    assertEquals(Optional.empty(), policy.refusal(git, IMAGES));

    ContainerSpec c =
        policy.containerSpec(
            "qits-system-runner-lease-l1-1a2b3c4d",
            git.spec(),
            new SlotPolicy.Mounts(null, null, null, null),
            BUILD,
            LEASES,
            Map.of(),
            Map.of(),
            git.imageBuild());
    assertEquals(List.of(), c.volumeMounts(), "nothing of the node: no volume");
    String script = c.args().get(1);
    assertTrue(script.contains("fetch --quiet --depth 1"));
    assertFalse(script.contains("cd '/workspace"));
    assertTrue(script.contains("--import-cache 'type=registry,ref=registry.qits.example.eu/qits/x:2026.1214.1'"));
  }

  @Test
  void anImageBuildThatNamesAWorktreeStillBuildsFromItsWorkVolume() {
    LeaseEntry old = entry(Map.of(), "rel-qrels-rr-1", null, push("rel/2026.1215.1"));
    SlotPolicy policy = SlotPolicy.of(old);
    assertSame(SlotPolicy.IMAGE_BUILD, policy);
    assertTrue(policy.workVolume);
    assertEquals(Optional.empty(), policy.refusal(old, IMAGES));
    ContainerSpec c =
        policy.containerSpec(
            "qits-system-runner-lease-l1-1a2b3c4d",
            old.spec(),
            new SlotPolicy.Mounts("qits-system-runner-work-rel-qrels-rr-1-1a2b3c4d", null, null, null)
                .withWorkKey("rel-qrels-rr-1"),
            BUILD,
            LEASES,
            Map.of(),
            Map.of(),
            old.imageBuild());
    assertTrue(
        c.volumeMounts()
            .contains(
                new ContainerSpec.VolumeMount(
                    "qits-system-runner-work-rel-qrels-rr-1-1a2b3c4d", "/workspace")));
    String script = c.args().get(1);
    assertTrue(script.contains("cd '/workspace/rel/2026.1215.1' || exit 1"));
    assertFalse(script.contains("git"));
  }

  @Test
  void aGitImageBuildWithoutItsAddressCommitOrTokenOrWithAVolumePathIsRefused() {
    Map<String, String> noSha = gitEnv();
    noSha.put(SystemRunnerProtocol.IMAGE_BUILD_GIT_SHA, "main");
    Map<String, String> badUrl = gitEnv();
    badUrl.put(SystemRunnerProtocol.IMAGE_BUILD_GIT_URL, "http://githost/git/a/b");
    Map<String, String> dotUrl = gitEnv();
    dotUrl.put(SystemRunnerProtocol.IMAGE_BUILD_GIT_URL, "https://githost/git/../b");
    Map<String, String> noToken = gitEnv();
    noToken.remove(SystemRunnerProtocol.IMAGE_BUILD_GIT_TOKEN);
    ImageBuild export =
        new ImageBuild(null, ".", "docker", "Dockerfile", "sbom", null, false, "out", Map.of());
    Map<String, LeaseEntry> refused =
        Map.of(
            "commit id", entry(noSha, null, REPO, push(null)),
            "https address", entry(badUrl, null, REPO, push(null)),
            "an https address", entry(dotUrl, null, REPO, push(null)),
            "token", entry(noToken, null, REPO, push(null)),
            "names no worktree", entry(gitEnv(), null, REPO, push("rel/1")),
            "exports nothing", entry(gitEnv(), null, REPO, export));
    refused.forEach(
        (why, e) ->
            assertTrue(
                SlotPolicy.of(e).refusal(e, IMAGES).orElse("").contains(why),
                why + ": " + SlotPolicy.of(e).refusal(e, IMAGES)));
  }

  /**
   * The wrapper for real: a repository with two commits, the build asked of the first. A fake
   * {@code buildctl} records where it ran and with what; git reaches the repository through an
   * {@code insteadOf} for the https address.
   */
  @Test
  void theWrapperBuildsTheCommitItIsGivenAndNotTheBranchTip(@TempDir Path tmp) throws Exception {
    Path origin = tmp.resolve("origin");
    Files.createDirectories(origin.resolve("docker"));
    run(tmp, "git", "init", "-q", "-b", "main", origin.toString());
    git(origin, "config", "uploadpack.allowAnySHA1InWant", "true");
    Files.writeString(origin.resolve("docker/Dockerfile"), "FROM scratch\nCOPY . .\n");
    Files.writeString(origin.resolve("app.txt"), "first\n");
    git(origin, "add", "-A");
    git(origin, "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-qm", "one");
    String first = git(origin, "rev-parse", "HEAD").strip();
    Files.writeString(origin.resolve("app.txt"), "second\n");
    git(origin, "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-qam", "two");

    Path bin = tmp.resolve("bin");
    Files.createDirectories(bin);
    Path seen = tmp.resolve("seen");
    Path buildctl = bin.resolve("buildctl");
    Files.writeString(
        buildctl,
        "#!/bin/sh\n"
            + "{ pwd; cat app.txt; ls -A; echo \"token=${"
            + SystemRunnerProtocol.IMAGE_BUILD_GIT_TOKEN
            + ":-unset}\"; for a in \"$@\"; do echo \"arg=$a\"; done; } > '"
            + seen
            + "'\n"
            + "while [ $# -gt 0 ]; do [ \"$1\" = --metadata-file ] && printf '{\"containerimage.digest\": \"sha256:feed\"}' > \"$2\"; shift; done\n");
    buildctl.toFile().setExecutable(true);

    String script = SlotPolicy.imageBuildWrapper(push(null), Map.of(), true);
    ProcessBuilder pb = new ProcessBuilder("/bin/sh", "-c", script);
    Map<String, String> env = pb.environment();
    env.put("PATH", bin + ":" + env.get("PATH"));
    env.putAll(gitEnv());
    env.put(SystemRunnerProtocol.IMAGE_BUILD_GIT_SHA, first);
    env.put("GIT_CONFIG_COUNT", "1");
    env.put("GIT_CONFIG_KEY_0", "url." + origin.toUri() + ".insteadOf");
    env.put("GIT_CONFIG_VALUE_0", URL);
    pb.redirectErrorStream(true);
    Process p = pb.start();
    String out = new String(p.getInputStream().readAllBytes());
    assertTrue(p.waitFor(60, TimeUnit.SECONDS));
    assertEquals(0, p.exitValue(), out);
    assertTrue(out.contains("QITS_IMAGE_DIGEST=sha256:feed"), out);

    List<String> lines = Files.readAllLines(seen);
    assertTrue(lines.get(0).startsWith("/tmp/qits-build-src."), "built in /tmp: " + lines.get(0));
    assertEquals("first", lines.get(1), "the commit asked for, not the branch tip");
    assertFalse(lines.contains(".git"), "no .git in the context: " + lines);
    assertTrue(lines.contains("token=unset"), "buildctl never sees the git token");
    assertTrue(lines.contains("arg=context=."));
    assertTrue(lines.contains("arg=dockerfile=docker"));
    assertTrue(lines.contains("arg=type=image,name=registry.qits.example.eu/qits/x:2026.1215.1,push=true"));
    assertTrue(lines.contains("arg=type=registry,ref=registry.qits.example.eu/qits/x:2026.1214.1"));
    assertFalse(Files.exists(Path.of(lines.get(0))), "the checkout is removed after the build");
  }

  @Test
  void theWrapperRefusesACommitThatIsNotAnId(@TempDir Path tmp) throws Exception {
    String script = SlotPolicy.imageBuildWrapper(push(null), Map.of(), true);
    ProcessBuilder pb = new ProcessBuilder("/bin/sh", "-c", script);
    pb.environment().putAll(gitEnv());
    pb.environment().put(SystemRunnerProtocol.IMAGE_BUILD_GIT_SHA, "main");
    pb.redirectErrorStream(true);
    Process p = pb.start();
    String out = new String(p.getInputStream().readAllBytes());
    assertEquals(2, p.waitFor(), out);
    assertTrue(out.contains("names no commit id"), out);
  }

  private static String git(Path dir, String... args) throws Exception {
    String[] all = new String[args.length + 3];
    all[0] = "git";
    all[1] = "-C";
    all[2] = dir.toString();
    System.arraycopy(args, 0, all, 3, args.length);
    return run(dir, all);
  }

  private static String run(Path dir, String... argv) throws Exception {
    ProcessBuilder pb = new ProcessBuilder(argv).redirectErrorStream(true);
    pb.environment().put("GIT_CONFIG_GLOBAL", "/dev/null");
    pb.environment().put("GIT_CONFIG_NOSYSTEM", "1");
    Process p = pb.start();
    String out = new String(p.getInputStream().readAllBytes());
    assertEquals(0, p.waitFor(), String.join(" ", argv) + ": " + out);
    return out;
  }
}
