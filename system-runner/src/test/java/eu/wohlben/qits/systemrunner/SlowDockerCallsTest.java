package eu.wohlben.qits.systemrunner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.runner.toolkit.RunnerDocker;
import eu.wohlben.qits.runner.toolkit.testing.FakeDocker;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/** The log of slow docker calls (qits-4386). */
@EnabledOnOs(OS.LINUX)
class SlowDockerCallsTest {

  @TempDir Path dir;

  @Test
  void aSlowCallIsLoggedOnceWithItsVerbAndTimeAndNoArgument() throws Exception {
    FakeDocker docker = new FakeDocker(dir);
    docker.hang("run-rm", 2);
    RunnerDocker runner =
        new RunnerDocker(SystemRunnerIdentity.IDENTITY, docker.binary(), Duration.ofSeconds(10));
    try (LogCapture log = LogCapture.start(SlowDockerCalls.class);
        SlowDockerCalls slow =
            new SlowDockerCalls(
                docker.binary(), pid -> false, Duration.ofSeconds(1), Duration.ofMillis(100))) {
      CompletableFuture<?> call =
          CompletableFuture.runAsync(
              () -> runner.run(List.of(docker.binary(), "run", "--rm", "-e", "TOKEN=s3cr3t", "i")));
      runner.run(List.of(docker.binary(), "ps"));
      call.get();
      Thread.sleep(500);
      List<String> lines = log.lines();
      assertEquals(1, lines.size(), lines::toString);
      assertTrue(
          lines.getFirst().matches("INFO system-runner's docker run took [12] s"),
          lines::toString);
    }
  }

  @Test
  void theVerbIsOneWordOrTwoAndNeverAnArgument() {
    assertEquals("run", SlowDockerCalls.verb("docker", "/usr/bin/docker\0run\0-e\0T=x\0".split("\0")));
    assertEquals(
        "volume create",
        SlowDockerCalls.verb("docker", "docker\0volume\0create\0--label\0a=b".split("\0")));
    assertEquals(
        "pull",
        SlowDockerCalls.verb("docker", "docker\0--config\0/tmp/x\0pull\0img".split("\0")));
    assertEquals(
        "exec", SlowDockerCalls.verb("docker", "docker\0exec\0-i\0c\0sh".split("\0")));
    assertEquals(null, SlowDockerCalls.verb("docker", "docker\0events\0--filter".split("\0")));
    assertEquals(null, SlowDockerCalls.verb("docker", "sleep\0run".split("\0")));
    assertEquals(
        null,
        SlowDockerCalls.verb("docker", "docker\0run\0--rm\0--name\0s\0-i\0img".split("\0")),
        "a sign-in waits for a person");
  }

  /** A watcher is registered a moment after its process was started. */
  @Test
  void aWatcherSeenBeforeItIsRegisteredIsNotLogged() throws Exception {
    FakeDocker docker = new FakeDocker(dir);
    docker.hang("exec", 2);
    RunnerDocker runner =
        new RunnerDocker(SystemRunnerIdentity.IDENTITY, docker.binary(), Duration.ofSeconds(10));
    java.util.Set<Long> asked = java.util.concurrent.ConcurrentHashMap.newKeySet();
    try (LogCapture log = LogCapture.start(SlowDockerCalls.class);
        SlowDockerCalls slow =
            new SlowDockerCalls(
                docker.binary(),
                pid -> !asked.add(pid),
                Duration.ofSeconds(1),
                Duration.ofMillis(100))) {
      runner.run(List.of(docker.binary(), "exec", "c", "sh"));
      Thread.sleep(500);
      assertEquals(List.of(), log.lines());
    }
  }
}
