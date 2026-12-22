package eu.wohlben.qits.systemrunner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.runner.toolkit.RunnerDocker;
import eu.wohlben.qits.runner.toolkit.RunnerIdentity;
import eu.wohlben.qits.runner.toolkit.testing.FakeDocker;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link LeaseContainers}' reading of one inspect line: the container's {@code --dns} servers from
 * {@code {{json .HostConfig.Dns}}} and its generation label (qits-2091), read by hand, the
 * networks it is on (qits-2269), and a line of the older, shorter format read with the defaults.
 */
class LeaseContainersTest {

  private static final RunnerIdentity IDENTITY = SystemRunnerIdentity.IDENTITY;
  private static final String HEAD = "c1|running|0|l1|WORKSPACE|h|m|false";

  @Test
  void theDnsIsReadFromDockersJsonNullEmptyOrAList() {
    assertEquals(List.of(), parse(HEAD + "|null|<no value>").dns());
    assertEquals(List.of(), parse(HEAD + "|[]|<no value>").dns());
    assertEquals(
        List.of("100.96.0.1", "192.168.188.1"),
        parse(HEAD + "|[\"100.96.0.1\",\"192.168.188.1\"]|<no value>").dns());
    assertEquals(List.of("10.231.0.2"), parse(HEAD + "| [ \"10.231.0.2\" ] |").dns());
  }

  @Test
  void anUnreadableDnsIsNoneNeverAGuess() {
    assertEquals(List.of(), parse(HEAD + "|<no value>|").dns());
    assertEquals(List.of(), parse(HEAD + "|[\"100.96.0.1\",]|").dns());
    assertEquals(List.of(), parse(HEAD + "|[100.96.0.1]|").dns());
    assertEquals(List.of(), parse(HEAD + "|\"100.96.0.1\"|").dns());
    assertEquals(List.of(), parse(HEAD + "|[\"a\\\"b\"]|").dns());
  }

  @Test
  void theGenerationLabelIsANonNegativeNumberElseZero() {
    assertEquals(3, parse(HEAD + "|null|3").generation());
    assertEquals(0, parse(HEAD + "|null|<no value>").generation());
    assertEquals(0, parse(HEAD + "|null|").generation());
    assertEquals(0, parse(HEAD + "|null|three").generation());
    assertEquals(0, parse(HEAD + "|null|-2").generation());
  }

  @Test
  void aLineOfTheOlderFormatReadsAsNoDnsAndGenerationZero() {
    LeaseContainers.Seen old = parse("c1|running|0|l1|WORKSPACE|h|m");
    assertEquals(List.of(), old.dns());
    assertEquals(0, old.generation());
    LeaseContainers.Seen before = parse(HEAD);
    assertEquals(List.of(), before.dns());
    assertEquals(0, before.generation());
    assertEquals(List.of(), before.networks());
    assertEquals(List.of(), parse(HEAD + "|null|3").networks(), "a line from before qits-2269");
  }

  @Test
  void theNetworksAreTheSpaceSeparatedNamesDockerPrinted() {
    assertEquals(List.of("bridge"), parse(HEAD + "|null|0|bridge ").networks());
    assertEquals(
        List.of("qits-private", "qits-system-runner-leases-r1"),
        parse(HEAD + "|null|0|qits-private qits-system-runner-leases-r1 ").networks());
    assertEquals(List.of(), parse(HEAD + "|null|0|").networks(), "none said");
    assertEquals(List.of(), parse(HEAD + "|null|0|<no value>").networks());
  }

  @Test
  void theMemoryLimitIsTheLastFieldAndNoneReadsAsNull() {
    assertEquals(1073741824L, parse(HEAD + "|null|0|bridge |1073741824").memoryBytes());
    assertNull(parse(HEAD + "|null|0|bridge |0").memoryBytes(), "0 is no limit");
    assertNull(parse(HEAD + "|null|0|bridge |x").memoryBytes());
    assertNull(parse(HEAD + "|null|0|bridge ").memoryBytes(), "a shorter line");
    assertNull(LeaseContainers.memoryBytes(null));
  }

  @Test
  void theInspectAsksForTheDnsAndTheGenerationLabelInTheSameFormat() {
    assertEquals("qits.system.runner.generation", LeaseContainers.generationLabel(IDENTITY));
    LeaseContainers containers = new LeaseContainers(IDENTITY, "r1", null);
    String format = containers.format();
    assertTrue(
        format.endsWith(
            "|{{.State.OOMKilled}}|{{json .HostConfig.Dns}}"
                + "|{{index .Config.Labels \"qits.system.runner.generation\"}}"
                + "|{{range $net, $endpoint := .NetworkSettings.Networks}}{{$net}} {{end}}"
                + "|{{.HostConfig.Memory}}"),
        format);
  }

  // ---- a docker that does not answer (qits-4383) ------------------------------------------------

  private static void container(FakeDocker docker, String id, String status) throws Exception {
    docker.container(id, Map.of("qits.system.runner", "r1", "qits.system.runner.lease", "l-" + id));
    docker.answerFor(
        "inspect", id, 0,
        id + "|" + status + "|0|l-" + id + "|WORKSPACE|h|m|false|null|0|bridge |1073741824\n", "");
  }

  private static LeaseContainers.Seen of(List<LeaseContainers.Seen> seen, String id) {
    return seen.stream().filter(s -> s.id().equals(id)).findFirst().orElseThrow();
  }

  @Test
  void containersThatDoNotAnswerAreRepeatedAndKeepNoOtherFromBeingRead(@TempDir Path dir)
      throws Exception {
    FakeDocker docker = new FakeDocker(dir);
    LeaseContainers containers =
        new LeaseContainers(
            IDENTITY, "r1", new RunnerDocker(IDENTITY, docker.binary(), Duration.ofSeconds(1)));
    for (String id : List.of("c1", "c2", "c3", "c4", "c5")) {
      container(docker, id, "running");
    }
    assertEquals(1073741824L, of(containers.list(), "c1").memoryBytes());

    for (String id : List.of("c1", "c2", "c3", "c4")) {
      docker.hang("inspect+" + id, 2);
    }
    container(docker, "c5", "exited");
    int before = docker.calls("inspect").size();
    List<LeaseContainers.Seen> first = containers.list();
    assertEquals(before + 3, docker.calls("inspect").size(), "the rest is not asked any more");
    assertEquals(5, first.size(), "none is left out");
    assertTrue(first.stream().allMatch(s -> s.running() && !s.answered()), first::toString);
    assertNull(of(first, "c1").memoryBytes(), "a limit that may have changed is not repeated");

    LeaseContainers.Seen c5 = of(containers.list(), "c5");
    assertEquals("exited", c5.status(), "asked before those that did not answer");
    assertTrue(c5.answered());
    assertTrue(containers.lastSeenRunning("l-c1"));
    assertFalse(containers.lastSeenRunning("l-c5"));

    docker.answerFor("inspect", "c5", 1, "", "Cannot connect to the Docker daemon");
    docker.answerFor("inspect", "c4", 1, "", "Cannot connect to the Docker daemon");
    docker.hang("inspect+c4", 0);
    assertThrows(IllegalStateException.class, containers::list, "no answer is no empty node");
    assertTrue(containers.lastSeenRunning("l-c4"), "and forgets nothing");
  }

  /** Docker's listing is newer than an earlier read. */
  @Test
  void aContainerListedAsRunningIsRunningThoughItWasLastReadAsCreated(@TempDir Path dir)
      throws Exception {
    FakeDocker docker = new FakeDocker(dir);
    LeaseContainers containers =
        new LeaseContainers(
            IDENTITY, "r1", new RunnerDocker(IDENTITY, docker.binary(), Duration.ofSeconds(1)));
    container(docker, "c1", "created");
    containers.list();
    assertFalse(containers.lastSeenRunning("l-c1"));
    docker.hang("inspect+c1", 2);
    docker.answer("ps", 0, "c1|running|l-c1\n", "");
    for (int i = 0; i < 2; i++) {
      LeaseContainers.Seen seen = containers.list().getFirst();
      assertTrue(seen.running() && !seen.answered(), seen::toString);
      assertEquals("h", seen.specHash(), "as read before");
      assertTrue(containers.lastSeenRunning("l-c1"));
    }
  }

  private static LeaseContainers.Seen parse(String line) {
    return LeaseContainers.parse(line).orElseThrow();
  }
}
