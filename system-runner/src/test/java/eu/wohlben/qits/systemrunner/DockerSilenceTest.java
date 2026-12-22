package eu.wohlben.qits.systemrunner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.containers.driver.ContainersDriver.OpResult;
import eu.wohlben.qits.runner.toolkit.RunnerDocker;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

/** What of docker's words is no answer (qits-4383). */
class DockerSilenceTest {

  @Test
  void noAnswerIsToldFromOne() {
    for (String silent :
        List.of(
            "docker run --rm did not answer within 120s",
            "could not run docker: interrupted",
            "docker: Cannot connect to the Docker daemon at unix:///var/run/docker.sock. Is the"
                + " docker daemon running?.\nSee 'docker run --help'.",
            "failed to connect to the docker API at unix:///var/run/docker.sock; check if the path"
                + " is correct and if the daemon is running",
            "error during connect: Post \"http://%2Fvar%2Frun%2Fdocker.sock/v1.47/x\": EOF")) {
      assertTrue(DockerSilence.in("the build plane is not up: " + silent), silent);
      assertTrue(DockerSilence.unsettled(silent), silent);
    }
    for (String busy :
        List.of(
            "Error response from daemon: removal of container c1 is already in progress",
            "Conflict. The container name \"/x\" is already in use by container \"c1\".",
            "Error response from daemon: failed to create task for container: failed to create shim"
                + " task: context deadline exceeded: unknown",
            "Error response from daemon: rpc error: code = DeadlineExceeded desc = context deadline"
                + " exceeded",
            "Error response from daemon: context deadline exceeded",
            "connection error: desc = \"transport: Error while dialing: dial unix"
                + " /run/containerd/containerd.sock: connect: connection refused\"",
            "Error response from daemon: container is marked for removal and cannot be started",
            "Error response from daemon: No such container: x",
            "cannot remove container \"x\": could not kill container: tried to kill container, but"
                + " did not receive an exit event")) {
      assertFalse(DockerSilence.in(busy), busy);
      assertTrue(DockerSilence.unsettled(busy), busy);
    }
    for (String answer :
        List.of(
            "",
            "Error response from daemon: manifest unknown",
            "Error response from daemon: all pools are in use",
            "Error response from daemon: Get \"https://r/v2/\": context deadline exceeded",
            "failed to create task for container: failed to create shim task: OCI runtime create"
                + " failed: exec: \"x\": executable file not found in $PATH: unknown",
            "Bind for 0.0.0.0:80 failed: port is already allocated",
            "docker could not run x: invalid mount config")) {
      assertFalse(DockerSilence.unsettled(answer), answer);
    }
  }

  @Test
  void aDockerThatDoesNotStartIsNoAnswer() {
    RunnerDocker docker =
        new RunnerDocker(
            SystemRunnerIdentity.IDENTITY, "/nowhere/docker", Duration.ofSeconds(5));
    assertTrue(DockerSilence.in(docker.run(List.of("/nowhere/docker", "ps")).detail()));
  }

  @Test
  void aDriversFailureWithoutWordsIsADeadline() {
    Duration deadline = Duration.ofSeconds(7);
    OpResult timedOut = DockerSilence.worded(new OpResult(false, ""), "rm", deadline);
    assertFalse(timedOut.ok());
    assertEquals("docker rm did not answer within 7s", timedOut.detail());
    assertTrue(DockerSilence.in(timedOut.detail()));
    OpResult refused = new OpResult(false, "No such container: x");
    assertEquals(refused, DockerSilence.worded(refused, "rm", deadline));
    OpResult ok = new OpResult(true, null);
    assertEquals(ok, DockerSilence.worded(ok, "rm", deadline));
  }
}
