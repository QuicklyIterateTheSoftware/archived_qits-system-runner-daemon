package eu.wohlben.qits.systemrunner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.containers.driver.spec.VolumeView;
import eu.wohlben.qits.runner.toolkit.RunnerDocker;
import eu.wohlben.qits.runner.toolkit.RunnerIdentity;
import eu.wohlben.qits.runner.toolkit.testing.FakeDocker;
import eu.wohlben.qits.systemrunner.protocol.DesiredState;
import eu.wohlben.qits.systemrunner.protocol.LeaseEntry;
import eu.wohlben.qits.systemrunner.protocol.LeaseRepository;
import eu.wohlben.qits.systemrunner.protocol.LeaseSpec;
import eu.wohlben.qits.systemrunner.protocol.Limits;
import eu.wohlben.qits.systemrunner.protocol.NodeMirror;
import eu.wohlben.qits.systemrunner.protocol.SlotType;
import eu.wohlben.qits.systemrunner.protocol.SystemRunnerProtocol;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/**
 * qits-3545: what of the node git mirror a release container sees, against {@link FakeDocker}. A
 * request's lease gets its repository's object store alone, read-only, by a volume subpath, only
 * when git is on, docker is 26 or newer and the mirror holds the repository; the preparer gets the
 * whole state volume read-only while git is on and the volume exists. Nothing else ever does.
 */
@EnabledOnOs(OS.LINUX)
class NodeGitObjectsViewTest {

  private static final RunnerIdentity IDENTITY = SystemRunnerIdentity.IDENTITY;
  private static final String MIRROR = "qits-system-runner-mirror-r1";
  private static final String STATE = "qits-system-runner-mirror-state-r1";
  private static final String IMAGE = "registry.example:5000/qits/build-images/release-tools:1";
  private static final LeaseRepository REPO = new LeaseRepository("p-1", "qits-ci-service");
  private static final String HELD = "/var/lib/qits-mirror-node/p-1/qits-ci-service.git/objects";
  private static final String OBJECTS = "/qits-node-git/p-1/qits-ci-service.git/objects";

  private static final NodeMirror ON =
      NodeMirror.on(
          "registry.example:5000/qits/qits-mirror-node:1",
          "node-mirror-client",
          "s3cr3t",
          "https://idp.qits.example.eu/idp/token",
          "https://githost.qits.example.eu/git",
          "https://events.qits.example.eu",
          "https://projects.qits.example.eu");

  private static final String LEASE_NET = "qits-system-runner-leases-r1";
  private static final String GATEWAY = "172.30.0.1";

  @TempDir Path dir;
  private FakeDocker docker;
  private NodeMirror config = ON;
  private NodeMirrorPlane plane;
  private NodeGitObjectsView view;

  @BeforeEach
  void setUp() throws Exception {
    docker = new FakeDocker(dir);
    RunnerDocker runnerDocker = new RunnerDocker(IDENTITY, docker.binary(), Duration.ofSeconds(10));
    plane =
        new NodeMirrorPlane(
            IDENTITY,
            "r1",
            runnerDocker,
            new LeaseNetwork(IDENTITY, "r1", runnerDocker),
            () -> Optional.of("registry.example:5000/qits/qits-system-runner:1"),
            image -> Optional.empty(),
            dir.resolve("runner-state"),
            "qits-system-runner-build-r1");
    view = new NodeGitObjectsView(runnerDocker, plane, () -> config);
    docker.answer("version", 0, "26.1.5+dfsg1\n", "");
    docker.answerFor("exec", HELD, 0, "", "");
    docker.answerFor("volume-inspect", STATE, 0, STATE + "\n", "");
  }

  private static LeaseEntry request(LeaseRepository repository) {
    return new LeaseEntry(
        "l1",
        SlotType.RELEASE,
        DesiredState.RUNNING,
        new LeaseSpec(IMAGE, Map.of(), "1001", Limits.NONE),
        "h",
        "rel-r1",
        null,
        0,
        null,
        null,
        repository);
  }

  private static LeaseEntry preparer() {
    return new LeaseEntry(
        "l2",
        SlotType.RELEASE,
        DesiredState.RUNNING,
        new LeaseSpec(IMAGE, Map.of(), "1001", Limits.NONE),
        "h",
        null,
        null,
        0,
        null,
        SystemRunnerProtocol.ROLE_PREPARER,
        REPO);
  }

  @Test
  void aRequestsLeaseGetsItsRepositorysObjectsAloneReadOnlyWhereThePreparerSeesThemToo() {
    NodeGitObjectsView.Seen seen = view.of(SlotPolicy.RELEASE, request(REPO));

    assertEquals(
        List.of(VolumeView.readOnly(STATE, "p-1/qits-ci-service.git/objects", OBJECTS)), seen.views());
    assertEquals(
        "type=volume,source=" + STATE + ",target=" + OBJECTS
            + ",readonly,volume-subpath=p-1/qits-ci-service.git/objects",
        seen.views().getFirst().spelling());
    assertEquals(Map.of("QITS_NODE_GIT_OBJECTS", OBJECTS), seen.env());
    assertTrue(
        docker.calls("exec").contains(List.of("exec", MIRROR, "test", "-d", HELD)),
        docker.calls()::toString);
    assertTrue(
        OBJECTS.startsWith(SystemRunnerProtocol.NODE_GIT_DIR + "/"),
        "the same path below the preparer's whole mirror");
  }

  @Test
  void aRepositoryTheMirrorDoesNotHoldIsNotMounted() throws Exception {
    docker.answerFor("exec", HELD, 1, "", "");

    assertEquals(NodeGitObjectsView.Seen.NONE, view.of(SlotPolicy.RELEASE, request(REPO)));
  }

  @Test
  void aLeaseWithoutARepositoryOrWithGitOffGetsNothingAndAsksNothing() {
    assertEquals(NodeGitObjectsView.Seen.NONE, view.of(SlotPolicy.RELEASE, request(null)));
    config = NodeMirror.OFF;
    assertEquals(NodeGitObjectsView.Seen.NONE, view.of(SlotPolicy.RELEASE, request(REPO)));
    config = null;
    assertEquals(NodeGitObjectsView.Seen.NONE, view.of(SlotPolicy.RELEASE, request(REPO)));
    assertEquals(NodeGitObjectsView.Seen.NONE, view.of(SlotPolicy.PREPARER, preparer()));
    assertTrue(docker.calls("exec").isEmpty(), docker.calls()::toString);
  }

  @Test
  void aDockerOlderThan26CannotMountASubpathSoTheLeaseGetsNothing() throws Exception {
    docker.answer("version", 0, "25.0.3\n", "");

    assertEquals(NodeGitObjectsView.Seen.NONE, view.of(SlotPolicy.RELEASE, request(REPO)));
    assertTrue(docker.calls("exec").isEmpty(), "the mirror is not even asked");
    assertEquals(25, view.engine());
  }

  @Test
  void aDockerThatDoesNotSayItsVersionIsAskedAgainAtTheNextCreate() throws Exception {
    docker.answer("version", 1, "", "Cannot connect to the Docker daemon");
    assertEquals(NodeGitObjectsView.Seen.NONE, view.of(SlotPolicy.RELEASE, request(REPO)));

    docker.answer("version", 0, "29.7.2\n", "");
    assertEquals(1, view.of(SlotPolicy.RELEASE, request(REPO)).views().size());
    assertEquals(29, view.engine());
  }

  @Test
  void thePreparerGetsTheWholeMirrorReadOnlyWhileGitIsOnAndItsVolumeIsThere() throws Exception {
    NodeGitObjectsView.Seen seen = view.of(SlotPolicy.PREPARER, preparer());

    assertEquals(List.of(VolumeView.readOnly(STATE, "/qits-node-git")), seen.views());
    assertEquals(Map.of("QITS_NODE_GIT_MIRROR", "/qits-node-git"), seen.env());
    assertTrue(docker.calls("exec").isEmpty(), "the preparer's mount names no repository");

    docker.answerFor("volume-inspect", STATE, 1, "", "Error: No such volume: " + STATE);
    assertEquals(NodeGitObjectsView.Seen.NONE, view.of(SlotPolicy.PREPARER, preparer()));
  }

  @Test
  void aDockerThatCannotSayWhetherTheVolumeIsThereGivesThePreparerNothing() throws Exception {
    docker.answerFor("volume-inspect", STATE, 1, "", "Cannot connect to the Docker daemon");

    assertEquals(NodeGitObjectsView.Seen.NONE, view.of(SlotPolicy.PREPARER, preparer()));
  }

  @Test
  void noOtherTypeEverSeesTheMirror() {
    for (SlotPolicy policy : List.of(SlotPolicy.IMAGE_BUILD, SlotPolicy.WORKSPACE, SlotPolicy.DESK, SlotPolicy.AGENT)) {
      assertEquals(SlotPolicy.NodeGitObjects.NONE, policy.nodeGitObjects(), policy.name());
      assertEquals(NodeGitObjectsView.Seen.NONE, view.of(policy, request(REPO)), policy.name());
    }
    assertEquals(SlotPolicy.NodeGitObjects.REPOSITORY, SlotPolicy.RELEASE.nodeGitObjects());
    assertEquals(SlotPolicy.NodeGitObjects.WHOLE, SlotPolicy.PREPARER.nodeGitObjects());
    assertTrue(docker.calls().isEmpty(), docker.calls()::toString);
  }

  /** The mirror healthy and its git routed for the leases, as a look does. */
  private void routed() throws Exception {
    docker.answerFor("network-inspect", LEASE_NET, 0, GATEWAY + " \n", "");
    docker.answerFor(
        "inspect", MIRROR, 0, plane.desired(ON, GATEWAY).stamp() + "|running|healthy\n", "");
    plane.converge(ON);
  }

  /**
   * qits-4030: a release container that would see the mirror's objects waits while git is on and
   * not routed yet — the gap after a runner start — and is made once it is.
   */
  @Test
  void aContainerThatWouldSeeTheMirrorsObjectsWaitsWhileGitIsNotRouted() throws Exception {
    String waits = view.waits(SlotPolicy.RELEASE, request(REPO)).orElseThrow();
    assertTrue(waits.contains("node mirror does not serve its git yet"), waits);
    assertTrue(view.waits(SlotPolicy.PREPARER, preparer()).isPresent());

    routed();

    assertEquals(Optional.empty(), view.waits(SlotPolicy.RELEASE, request(REPO)));
    assertEquals(Optional.empty(), view.waits(SlotPolicy.PREPARER, preparer()));
  }

  @Test
  void nothingWaitsThatWouldNotSeeTheMirrorsObjectsAnyway() throws Exception {
    assertEquals(Optional.empty(), view.waits(SlotPolicy.RELEASE, request(null)), "no repository");
    for (SlotPolicy policy : List.of(SlotPolicy.IMAGE_BUILD, SlotPolicy.WORKSPACE, SlotPolicy.DESK, SlotPolicy.AGENT)) {
      assertEquals(Optional.empty(), view.waits(policy, request(REPO)), policy.name());
    }
    docker.answer("version", 0, "25.0.3\n", "");
    assertEquals(Optional.empty(), view.waits(SlotPolicy.RELEASE, request(REPO)), "docker 25");
    assertTrue(view.waits(SlotPolicy.PREPARER, preparer()).isPresent(), "the whole mirror needs no subpath");
    config = NodeMirror.OFF;
    assertEquals(Optional.empty(), view.waits(SlotPolicy.RELEASE, request(REPO)), "git off");
    assertEquals(Optional.empty(), view.waits(SlotPolicy.PREPARER, preparer()), "git off");
    config = null;
    assertEquals(Optional.empty(), view.waits(SlotPolicy.PREPARER, preparer()), "no Ack");
  }

  /** qits-4030: a lease that names a repository and gets no objects says why, every time. */
  @Test
  void aLeaseThatNamesARepositoryAndGetsNoObjectsSaysWhy() throws Exception {
    try (LogCapture log = LogCapture.start(NodeGitObjectsView.class)) {
      config = NodeMirror.OFF;
      view.of(SlotPolicy.RELEASE, request(REPO));
      config = ON;
      docker.answer("version", 0, "25.0.3\n", "");
      view.of(SlotPolicy.RELEASE, request(REPO));
      view.of(SlotPolicy.RELEASE, request(REPO));

      assertEquals(
          List.of(
              "INFO system-runner gives lease l1 no node git objects: the node mirror's git is off",
              "INFO system-runner gives lease l1 no node git objects: docker 25 cannot mount a"
                  + " volume subpath (26 or newer can)",
              "INFO system-runner gives lease l1 no node git objects: docker 25 cannot mount a"
                  + " volume subpath (26 or newer can)"),
          log.lines());
    }
  }

  @Test
  void theMajorVersionIsReadOffDockersOwnSpelling() {
    assertEquals(26, NodeGitObjectsView.major("26.1.5+dfsg1"));
    assertEquals(29, NodeGitObjectsView.major("29.7.2\n"));
    assertEquals(25, NodeGitObjectsView.major("25"));
    assertNull(NodeGitObjectsView.major(null));
    assertNull(NodeGitObjectsView.major(""));
    assertNull(NodeGitObjectsView.major("v26.1"));
    assertNull(NodeGitObjectsView.major("26a"));
    assertNull(NodeGitObjectsView.major("123456.1"));
  }
}
