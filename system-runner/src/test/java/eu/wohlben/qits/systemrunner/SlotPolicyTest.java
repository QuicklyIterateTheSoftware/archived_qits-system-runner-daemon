package eu.wohlben.qits.systemrunner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.containers.driver.spec.ContainerSpec;
import eu.wohlben.qits.containers.driver.spec.VolumeView;
import eu.wohlben.qits.systemrunner.SlotPolicy.Cache;
import eu.wohlben.qits.systemrunner.protocol.DesiredState;
import eu.wohlben.qits.systemrunner.protocol.ImageBuild;
import eu.wohlben.qits.systemrunner.protocol.LeaseEntry;
import eu.wohlben.qits.systemrunner.protocol.LeaseSpec;
import eu.wohlben.qits.systemrunner.protocol.Limits;
import eu.wohlben.qits.systemrunner.protocol.MountPolicy;
import eu.wohlben.qits.systemrunner.protocol.SlotImages;
import eu.wohlben.qits.systemrunner.protocol.SlotType;
import eu.wohlben.qits.systemrunner.protocol.SystemRunnerProtocol;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Every cell of the dossier's slot policy table, as {@link SlotPolicy} holds it and as the container
 * spec it builds carries it — and the refusals: an image outside its type's prefix, no user or root, a policy-owned environment key (named in the detail), and a
 * missing or misshapen work key.
 */
class SlotPolicyTest {

  private static final String REGISTRY = "registry.qits.example.eu/qits/";
  private static final SlotImages IMAGES =
      new SlotImages(
          REGISTRY + "ci-",
          REGISTRY + "workspace",
          REGISTRY + "project-agent",
          REGISTRY + "agent",
          REGISTRY + "build-images");
  private static final String WS_IMAGE = REGISTRY + "workspace:2026.1023.1";
  private static final String DESK_IMAGE = REGISTRY + "project-agent:2026.1023.1";
  private static final String AGENT_IMAGE = REGISTRY + "agent:2026.1123.1";
  private static final String CI_IMAGE = REGISTRY + "ci-slot@sha256:abc";
  private static final String RELEASE_IMAGE = REGISTRY + "build-images/ci-slot:2026.1207.1";
  private static final String RELEASE_KEY = "rel-qrels-rr-1";
  private static final String STEP = "./mvnw -B verify";
  private static final String NAME = "qits-system-runner-lease-l1-1a2b3c4d";
  private static final SlotPolicy.Mounts MOUNTS =
      new SlotPolicy.Mounts(
          "qits-system-runner-work-ws-42-1a2b3c4d",
          "qits_shared_dot_claude",
          "qits_shared_m2",
          "qits_shared_pnpm");
  private static final SlotPolicy.Mounts ALL_MOUNTS =
      new SlotPolicy.Mounts(
          "qits-system-runner-work-ws-42-1a2b3c4d",
          "qits_shared_dot_claude",
          "qits_shared_m2",
          "qits_shared_pnpm",
          "qits-system-runner-ci-git-1a2b3c4d",
          "qits-system-runner-ci-daemon-1a2b3c4d",
          null);
  private static final SlotPolicy.Build BUILD =
      new SlotPolicy.Build(
          "qits-system-runner-build-1a2b3c4d",
          "tcp://qits-system-runner-buildkitd-1a2b3c4d:1234",
          1);
  private static final String LEASES = "qits-system-runner-leases-1a2b3c4d";

  // --- the table ---------------------------------------------------------------------------------

  @Test
  void ciIsTheDossiersColumn() {
    SlotPolicy ci = SlotPolicy.of(SlotType.CI);
    assertTrue(ci.enabled);
    assertFalse(ci.credentialHome, "/claude-home: never");
    assertFalse(ci.workVolume, "/workspace: the container filesystem");
    assertEquals(List.of(Cache.CI_GIT, Cache.CI_DAEMON), ci.caches, "no dependency cache (qits-3463)");
    assertEquals("/cache/git", Cache.CI_GIT.target);
    assertEquals("/caches/ci-daemon", Cache.CI_DAEMON.target);
    assertTrue(ci.buildNetwork, "bridge + the build network");
    assertTrue(ci.injectsBuildkitHost);
    assertTrue(ci.capDropAll);
    assertTrue(ci.noNewPrivileges);
    assertTrue(ci.init);
    assertFalse(ci.restartUnlessStopped);
    assertFalse(ci.lifecycle().restartsUnlessStopped(), "restart: no");
    assertFalse(ci.agentVolumes(), "no external node volume is ever asked after for CI");
    assertNull(ci.workKeyPrefix);
    assertEquals(SlotPolicy.RunNetwork.BRIDGE, ci.runNetwork, "CI stays on bridge (qits-2270)");
    assertFalse(ci.onLeaseNetwork());
    assertEquals("bridge", ci.runNetwork(LEASES));
    assertEquals(List.of("bridge", BUILD.network()), ci.networks(BUILD, LEASES));
    assertEquals(List.of("bridge", BUILD.network()), ci.networks(BUILD, null));

    ContainerSpec c =
        ci.containerSpec(NAME, spec(CI_IMAGE, env(), "1001"), ALL_MOUNTS, BUILD, LEASES);
    assertEquals(CI_IMAGE, c.image());
    assertEquals(NAME, c.explicitName());
    assertEquals("1001", c.user());
    assertTrue(c.init(), "--init");
    assertEquals("bridge", c.network(), "the run's network; the build network is joined after");
    assertTrue(c.aliases().isEmpty());
    assertTrue(c.addHosts().isEmpty());
    assertFalse(c.hostDockerSocket(), "never the docker socket");
    assertTrue(c.entrypoint().isEmpty() && c.args().isEmpty(), "the image's own command");
    assertTrue(c.volumeMounts().isEmpty(), "/workspace is the container filesystem");
    assertEquals(
        List.of(
            new ContainerSpec.SharedMount("qits-system-runner-ci-git-1a2b3c4d", "/cache/git"),
            new ContainerSpec.SharedMount(
                "qits-system-runner-ci-daemon-1a2b3c4d", "/caches/ci-daemon")),
        c.sharedMounts());
    Map<String, String> expected = new LinkedHashMap<>(env());
    expected.put("BUILDKIT_HOST", "tcp://qits-system-runner-buildkitd-1a2b3c4d:1234");
    expected.put("QITS_CI_BUILDER_SLOTS", "1");
    assertEquals(expected, c.env());
    assertFalse(c.env().containsKey("CLAUDE_CONFIG_DIR"), "no /claude-home, no config dir");
    assertFalse(c.env().containsKey("HOME"), "the image's own");
    assertEquals(
        new ContainerSpec.SecurityPosture(true, true, "4g", "8g", 512L, "2", 800), c.security(),
        "cap-drop ALL and no-new-privileges, with the spec's limits");
    assertEquals(ContainerSpec.PullPolicy.MISSING, c.pullPolicy());
  }

  /**
   * qits-3004: the node mirror's artifacts values replace a CI spec's own artifacts variables —
   * only those the spec sets — and no other type's environment, which reads {@code
   * /run/qits-node/artifacts.env} itself.
   */
  @Test
  void theNodesArtifactsValuesReplaceACiSpecsOwnAndNoOtherTypes() {
    Map<String, String> platform = new LinkedHashMap<>(env());
    platform.put("QITS_MAVEN_REPOSITORY_URL", "https://registry.qits.example.eu/artifacts/maven/maven");
    platform.put("QITS_MAVEN_CENTRAL_URL", "https://mirror.qits.example.eu/mirror/maven/central");
    String platformGoproxy =
        "https://registry.qits.example.eu/artifacts/go/go,"
            + "https://mirror.qits.example.eu/mirror/go/golang,off";
    platform.put("GOPROXY", platformGoproxy);
    Map<String, String> node = NodeMirrorPlane.nodeArtifacts("172.30.0.1");
    assertEquals(NodeMirrorPlane.ARTIFACTS_VARIABLES, List.copyOf(node.keySet()));
    String nodeGoproxy =
        "http://172.30.0.1:47380/artifacts/registry/artifacts/go/go,"
            + "http://172.30.0.1:47380/artifacts/mirror/mirror/go/golang,off";

    ContainerSpec ci =
        SlotPolicy.CI.containerSpec(
            NAME, spec(CI_IMAGE, platform, "1001"), ALL_MOUNTS, BUILD, LEASES, node);
    assertEquals(
        "http://172.30.0.1:47380/artifacts/registry/artifacts/maven/maven",
        ci.env().get("QITS_MAVEN_REPOSITORY_URL"));
    assertEquals(
        "http://172.30.0.1:47380/artifacts/mirror/mirror/maven/central",
        ci.env().get("QITS_MAVEN_CENTRAL_URL"));
    assertEquals(nodeGoproxy, ci.env().get("GOPROXY"), "qits-3308: Go reads through the node");
    assertEquals(
        nodeGoproxy,
        ci.env().get("QITS_NODE_GOPROXY"),
        "the one plain-http value qits-ci's Go origin check accepts, set beside GOPROXY");
    assertFalse(ci.env().containsKey("QITS_NPM_REGISTRY_URL"), "a key the spec lacks stays out");
    assertFalse(ci.env().containsKey("QITS_NPM_PROXY_URL"));
    assertEquals("qits_tok_X", ci.env().get("QITS_TOKEN"), "the rest is the spec's");

    assertEquals(
        SlotPolicy.CI
            .containerSpec(NAME, spec(CI_IMAGE, platform, "1001"), ALL_MOUNTS, BUILD, LEASES)
            .env(),
        SlotPolicy.CI
            .containerSpec(
                NAME, spec(CI_IMAGE, platform, "1001"), ALL_MOUNTS, BUILD, LEASES, Map.of())
            .env(),
        "not routed: the spec passes through unchanged");
    assertEquals(
        "https://registry.qits.example.eu/artifacts/maven/maven",
        SlotPolicy.CI
            .containerSpec(NAME, spec(CI_IMAGE, platform, "1001"), ALL_MOUNTS, BUILD, LEASES)
            .env()
            .get("QITS_MAVEN_REPOSITORY_URL"));
    ContainerSpec unrouted =
        SlotPolicy.CI.containerSpec(
            NAME, spec(CI_IMAGE, platform, "1001"), ALL_MOUNTS, BUILD, LEASES, Map.of());
    assertEquals(platformGoproxy, unrouted.env().get("GOPROXY"), "off: GOPROXY is the spec's");
    assertFalse(unrouted.env().containsKey("QITS_NODE_GOPROXY"), "off: no node GOPROXY");

    for (SlotType type : List.of(SlotType.WORKSPACE, SlotType.DESK, SlotType.AGENT)) {
      ContainerSpec other =
          SlotPolicy.of(type)
              .containerSpec(
                  NAME, spec(imageOf(type), platform, "1000"), ALL_MOUNTS, BUILD, LEASES, node);
      assertEquals(
          platform.get("QITS_MAVEN_REPOSITORY_URL"),
          other.env().get("QITS_MAVEN_REPOSITORY_URL"),
          type + " reads artifacts.env itself");
      assertEquals(platformGoproxy, other.env().get("GOPROXY"), type + " keeps the spec's");
      assertFalse(other.env().containsKey("QITS_NODE_GOPROXY"), type.toString());
    }
  }

  /**
   * qits-3308: only the runner names the node's GOPROXY. A CI spec that carries its own {@code
   * QITS_NODE_GOPROXY} loses it, routed or not, so a spec can never widen what qits-ci's Go origin
   * check accepts; and a spec with no {@code GOPROXY} gets none of the two.
   */
  @Test
  void aCiSpecsOwnNodeGoproxyIsDroppedAndASpecWithoutGoproxyGetsNone() {
    Map<String, String> node = NodeMirrorPlane.nodeArtifacts("172.30.0.1");
    Map<String, String> forged = new LinkedHashMap<>(env());
    forged.put("GOPROXY", "https://registry.qits.example.eu/artifacts/go/go,off");
    forged.put("QITS_NODE_GOPROXY", "http://10.0.0.9:47380/artifacts/registry/evil,off");
    ContainerSpec unrouted =
        SlotPolicy.CI.containerSpec(
            NAME, spec(CI_IMAGE, forged, "1001"), ALL_MOUNTS, BUILD, LEASES, Map.of());
    assertFalse(unrouted.env().containsKey("QITS_NODE_GOPROXY"), "not routed: dropped");
    ContainerSpec routed =
        SlotPolicy.CI.containerSpec(
            NAME, spec(CI_IMAGE, forged, "1001"), ALL_MOUNTS, BUILD, LEASES, node);
    assertEquals(node.get("GOPROXY"), routed.env().get("QITS_NODE_GOPROXY"), "routed: the node's");

    ContainerSpec noGo =
        SlotPolicy.CI.containerSpec(
            NAME, spec(CI_IMAGE, env(), "1001"), ALL_MOUNTS, BUILD, LEASES, node);
    assertFalse(noGo.env().containsKey("GOPROXY"), "a key the spec lacks stays out");
    assertFalse(noGo.env().containsKey("QITS_NODE_GOPROXY"));
  }

  @Test
  void aCiLeaseNeverMountsTheCredentialVolumeTheAgentCachesOrAWorkVolume() {
    for (SlotPolicy.Mounts mounts :
        List.of(
            ALL_MOUNTS,
            new SlotPolicy.Mounts(
                "qits-system-runner-work-ws-42-1a2b3c4d",
                "qits-system-runner-dot-claude-1a2b3c4d",
                "qits-system-runner-m2-1a2b3c4d",
                "qits-system-runner-pnpm-1a2b3c4d",
                "qits-system-runner-ci-git-1a2b3c4d",
                "qits-system-runner-ci-daemon-1a2b3c4d",
                null))) {
      ContainerSpec c =
          SlotPolicy.CI.containerSpec(
              NAME, spec(CI_IMAGE, Map.of(), "1001"), mounts, BUILD, LEASES);
      List<String> mounted = new java.util.ArrayList<>();
      c.volumeMounts().forEach(m -> mounted.add(m.volumeName()));
      c.sharedMounts().forEach(m -> mounted.add(m.sharedName()));
      for (String never :
          List.of(mounts.workVolume(), mounts.credential(), mounts.m2(), mounts.pnpm())) {
        assertFalse(mounted.contains(never), never + " in " + mounted);
      }
      assertEquals(List.of(mounts.ciGit(), mounts.ciDaemon()), mounted);
      List<String> targets = new java.util.ArrayList<>();
      c.volumeMounts().forEach(m -> targets.add(m.containerPath()));
      c.sharedMounts().forEach(m -> targets.add(m.containerPath()));
      assertFalse(targets.contains("/claude-home"));
      assertFalse(targets.contains("/workspace"));
    }
  }

  /**
   * qits-3003: the node's git routing volume at /run/qits-node in every agent type, after the
   * other mounts — never in CI, and nothing there when the runner names none.
   */
  @Test
  void workspaceDeskAndAgentMountTheGitRoutingVolumeAtRunQitsNodeAndCiNever() {
    String nodeGit = "qits-system-runner-node-git-1a2b3c4d";
    SlotPolicy.Mounts withRouting =
        new SlotPolicy.Mounts(
            ALL_MOUNTS.workVolume(),
            ALL_MOUNTS.credential(),
            ALL_MOUNTS.m2(),
            ALL_MOUNTS.pnpm(),
            ALL_MOUNTS.ciGit(),
            ALL_MOUNTS.ciDaemon(),
            nodeGit);
    ContainerSpec.SharedMount routing = new ContainerSpec.SharedMount(nodeGit, "/run/qits-node");
    for (SlotType type : List.of(SlotType.WORKSPACE, SlotType.DESK, SlotType.AGENT)) {
      SlotPolicy policy = SlotPolicy.of(type);
      assertTrue(policy.nodeGit, type.name());
      ContainerSpec c =
          policy.containerSpec(NAME, spec(imageOf(type), env(), "1000"), withRouting, BUILD, LEASES);
      assertEquals(routing, c.sharedMounts().getLast(), type + " " + c.sharedMounts());
      assertEquals(
          1, c.sharedMounts().stream().filter(m -> m.sharedName().equals(nodeGit)).count());

      ContainerSpec without =
          policy.containerSpec(NAME, spec(imageOf(type), env(), "1000"), ALL_MOUNTS, BUILD, LEASES);
      assertTrue(
          without.sharedMounts().stream()
              .noneMatch(m -> m.containerPath().equals("/run/qits-node")),
          "no routing volume named, nothing at /run/qits-node");
    }
    assertFalse(SlotPolicy.CI.nodeGit);
    ContainerSpec ci =
        SlotPolicy.CI.containerSpec(
            NAME, spec(CI_IMAGE, Map.of(), "1001"), withRouting, BUILD, LEASES);
    assertTrue(
        ci.sharedMounts().stream()
            .noneMatch(m -> m.sharedName().equals(nodeGit) || m.containerPath().startsWith("/run")),
        ci.sharedMounts()::toString);
  }

  /**
   * qits-3419, qits-3463: a CI lease mounts no shared dependency cache — no maven repository,
   * npm/pnpm store or Go module cache another lease can write — on any target, so nothing at
   * /caches/m2, /caches/pnpm or /caches/go; only the git and daemon caches. No agent type mounts
   * anything under /caches/go either.
   */
  @Test
  void aCiLeaseMountsNoSharedDependencyCacheOnlyTheGitAndDaemonCaches() {
    ContainerSpec ci =
        SlotPolicy.CI.containerSpec(
            NAME, spec(CI_IMAGE, Map.of(), "1001"), ALL_MOUNTS, BUILD, LEASES);
    assertEquals(
        List.of(
            new ContainerSpec.SharedMount("qits-system-runner-ci-git-1a2b3c4d", "/cache/git"),
            new ContainerSpec.SharedMount(
                "qits-system-runner-ci-daemon-1a2b3c4d", "/caches/ci-daemon")),
        ci.sharedMounts());
    assertTrue(ci.volumeMounts().isEmpty(), ci.volumeMounts()::toString);
    for (SlotType type : List.of(SlotType.CI, SlotType.WORKSPACE, SlotType.DESK, SlotType.AGENT)) {
      ContainerSpec c =
          SlotPolicy.of(type)
              .containerSpec(NAME, spec(imageOf(type), env(), "1000"), ALL_MOUNTS, BUILD, LEASES);
      for (ContainerSpec.SharedMount m : c.sharedMounts()) {
        assertFalse(m.containerPath().startsWith("/caches/go"), type + " " + m);
        assertFalse(
            m.sharedName().matches(".*-ci-(m2|pnpm|gomod)-.*"), type + " " + c.sharedMounts());
      }
    }
  }

  @Test
  void aWorkspaceOrDeskLeaseNeverMountsACiCacheOrGetsBuildkitHost() {
    for (SlotType type : List.of(SlotType.WORKSPACE, SlotType.DESK, SlotType.AGENT)) {
      ContainerSpec c =
          SlotPolicy.of(type)
              .containerSpec(NAME, spec(imageOf(type), env(), "1000"), ALL_MOUNTS, BUILD, LEASES);
      for (ContainerSpec.SharedMount m : c.sharedMounts()) {
        assertFalse(m.sharedName().contains("-ci-"), type + " " + m);
      }
      assertFalse(c.env().containsKey("BUILDKIT_HOST"), type.name());
      assertFalse(c.env().containsKey("QITS_CI_BUILDER_SLOTS"), type.name());
      assertEquals(List.of(LEASES), SlotPolicy.of(type).networks(BUILD, LEASES), type.name());
      assertEquals(List.of(LEASES), SlotPolicy.of(type).networks(null, LEASES), type.name());
      assertEquals(LEASES, c.network(), type.name());
    }
  }

  @Test
  void aWorkspaceOrDeskLeaseWithoutItsLeaseNetworkIsNeverSpecified() {
    for (SlotType type : List.of(SlotType.WORKSPACE, SlotType.DESK, SlotType.AGENT)) {
      SlotPolicy policy = SlotPolicy.of(type);
      for (String none : java.util.Arrays.asList(null, "", " ")) {
        assertThrows(
            IllegalStateException.class,
            () -> policy.containerSpec(NAME, spec(imageOf(type), env(), "1000"), MOUNTS, none),
            type + " " + none);
        assertThrows(IllegalStateException.class, () -> policy.networks(null, none), type.name());
      }
    }
  }

  @Test
  void aCiLeasesEnvCarriesTheBuildGatesWidthAsQitsCiBuilderSlots() {
    SlotPolicy.Build wideGate =
        new SlotPolicy.Build(
            "qits-system-runner-build-1a2b3c4d",
            "tcp://qits-system-runner-buildkitd-1a2b3c4d:1234",
            4);
    ContainerSpec c =
        SlotPolicy.CI.containerSpec(
            NAME, spec(CI_IMAGE, env(), "1001"), ALL_MOUNTS, wideGate, LEASES);
    assertEquals("4", c.env().get("QITS_CI_BUILDER_SLOTS"));
  }

  @Test
  void aCiLeaseWithoutItsBuildPlaneIsNeverSpecified() {
    assertThrows(
        IllegalStateException.class,
        () ->
            SlotPolicy.CI.containerSpec(NAME, spec(CI_IMAGE, Map.of(), "1001"), ALL_MOUNTS, LEASES));
    assertThrows(IllegalStateException.class, () -> SlotPolicy.CI.networks(null, LEASES));
  }

  @Test
  void workspaceIsTheDossiersColumn() {
    SlotPolicy ws = SlotPolicy.of(SlotType.WORKSPACE);
    assertTrue(ws.enabled);
    assertTrue(ws.credentialHome);
    assertTrue(ws.workVolume);
    assertEquals(List.of(Cache.M2, Cache.PNPM), ws.caches);
    assertFalse(ws.buildNetwork);
    assertFalse(ws.injectsBuildkitHost);
    assertFalse(ws.capDropAll);
    assertFalse(ws.noNewPrivileges);
    assertTrue(ws.init, "--init: the daemon must not be PID 1 (qits-1598)");
    assertFalse(ws.restartUnlessStopped);
    assertFalse(ws.lifecycle().restartsUnlessStopped(), "restart: no");
    assertEquals("ws-", ws.workKeyPrefix);
    assertEquals(SlotPolicy.RunNetwork.LEASE, ws.runNetwork, "the lease network (qits-2269)");
    assertTrue(ws.onLeaseNetwork());
    assertEquals(LEASES, ws.runNetwork(LEASES));
    assertEquals(List.of(LEASES), ws.networks(null, LEASES));

    ContainerSpec c = ws.containerSpec(NAME, spec(WS_IMAGE, env(), "1000"), MOUNTS, LEASES);
    assertContainer(c, WS_IMAGE, "1000", true);
  }

  @Test
  void deskIsTheDossiersColumn() {
    SlotPolicy desk = SlotPolicy.of(SlotType.DESK);
    assertTrue(desk.enabled);
    assertTrue(desk.credentialHome);
    assertTrue(desk.workVolume);
    assertEquals(List.of(Cache.M2, Cache.PNPM), desk.caches);
    assertFalse(desk.buildNetwork);
    assertFalse(desk.injectsBuildkitHost);
    assertFalse(desk.capDropAll);
    assertFalse(desk.noNewPrivileges);
    assertTrue(desk.init, "--init, as the desk has always run");
    assertTrue(desk.restartUnlessStopped);
    assertTrue(desk.lifecycle().restartsUnlessStopped(), "restart: unless-stopped");
    assertEquals("desk-", desk.workKeyPrefix);
    assertEquals(SlotPolicy.RunNetwork.LEASE, desk.runNetwork, "the lease network (qits-2269)");
    assertTrue(desk.onLeaseNetwork());
    assertEquals(LEASES, desk.runNetwork(LEASES));
    assertEquals(List.of(LEASES), desk.networks(null, LEASES));

    ContainerSpec c = desk.containerSpec(NAME, spec(DESK_IMAGE, env(), "1234"), MOUNTS, LEASES);
    assertContainer(c, DESK_IMAGE, "1234", true);
  }

  @Test
  void agentIsTheDesksColumnButItsWorkKey() {
    SlotPolicy agent = SlotPolicy.of(SlotType.AGENT);
    assertEquals(SlotType.AGENT, agent.type);
    assertTrue(agent.enabled);
    assertTrue(agent.credentialHome);
    assertTrue(agent.workVolume);
    assertEquals(List.of(Cache.M2, Cache.PNPM), agent.caches);
    assertFalse(agent.buildNetwork);
    assertFalse(agent.injectsBuildkitHost);
    assertFalse(agent.capDropAll);
    assertFalse(agent.noNewPrivileges);
    assertTrue(agent.init, "--init, as the desk");
    assertTrue(agent.restartUnlessStopped);
    assertTrue(agent.lifecycle().restartsUnlessStopped(), "restart: unless-stopped");
    assertEquals("agent-", agent.workKeyPrefix);
    assertEquals(SlotPolicy.RunNetwork.LEASE, agent.runNetwork, "the lease network (qits-2269)");
    assertTrue(agent.onLeaseNetwork());
    assertTrue(agent.agentVolumes());
    assertEquals(LEASES, agent.runNetwork(LEASES));
    assertEquals(List.of(LEASES), agent.networks(null, LEASES));

    ContainerSpec c = agent.containerSpec(NAME, spec(AGENT_IMAGE, env(), "1234"), MOUNTS, LEASES);
    assertContainer(c, AGENT_IMAGE, "1234", true);

    SlotPolicy desk = SlotPolicy.DESK;
    assertEquals(desk.enabled, agent.enabled);
    assertEquals(desk.credentialHome, agent.credentialHome);
    assertEquals(desk.workVolume, agent.workVolume);
    assertEquals(desk.caches, agent.caches);
    assertEquals(desk.buildNetwork, agent.buildNetwork);
    assertEquals(desk.injectsBuildkitHost, agent.injectsBuildkitHost);
    assertEquals(desk.capDropAll, agent.capDropAll);
    assertEquals(desk.noNewPrivileges, agent.noNewPrivileges);
    assertEquals(desk.init, agent.init);
    assertEquals(desk.restartUnlessStopped, agent.restartUnlessStopped);
    assertEquals(desk.runNetwork, agent.runNetwork);
    assertEquals(
        desk.containerSpec(NAME, spec(AGENT_IMAGE, env(), "1234"), MOUNTS, LEASES), c,
        "the same container spec as a desk's, cell for cell");
  }

  /**
   * What WORKSPACE and DESK share: the spec's image, user, env and limits; the credential volume
   * at {@code /claude-home} and {@code CLAUDE_CONFIG_DIR} beside it; the work volume at {@code
   * /workspace}; the agent caches; the lease network alone at the run (qits-2269); no docker
   * socket, no extra host, no alias, and no sandbox flags.
   */
  private static void assertContainer(ContainerSpec c, String image, String user, boolean init) {
    assertEquals(image, c.image());
    assertEquals(NAME, c.explicitName());
    assertEquals(user, c.user());
    assertEquals(init, c.init());
    assertEquals(LEASES, c.network(), "the lease network, never bridge (qits-2269)");
    assertTrue(c.extraNetworks().isEmpty(), "qits-private is PlatformDns's");
    assertTrue(c.dns().isEmpty(), "the resolvers are PlatformDns's and NodeTunnel's");
    assertTrue(c.aliases().isEmpty());
    assertTrue(c.addHosts().isEmpty());
    assertFalse(c.hostDockerSocket(), "never the docker socket");
    assertTrue(c.entrypoint().isEmpty() && c.args().isEmpty(), "the image's own command");
    assertEquals(
        List.of(new ContainerSpec.VolumeMount(MOUNTS.workVolume(), "/workspace")), c.volumeMounts());
    assertEquals(
        List.of(
            new ContainerSpec.SharedMount("qits_shared_dot_claude", "/claude-home"),
            new ContainerSpec.SharedMount("qits_shared_m2", "/caches/m2"),
            new ContainerSpec.SharedMount("qits_shared_pnpm", "/caches/pnpm")),
        c.sharedMounts());
    Map<String, String> expected = new LinkedHashMap<>(env());
    expected.put("CLAUDE_CONFIG_DIR", "/claude-home/.claude");
    assertEquals(expected, c.env());
    assertFalse(c.env().containsKey("BUILDKIT_HOST"), "never");
    assertFalse(c.env().containsKey("HOME"), "the image's own");
    assertEquals(
        new ContainerSpec.SecurityPosture(false, false, "4g", "8g", 512L, "2", 800), c.security());
    assertEquals(ContainerSpec.PullPolicy.MISSING, c.pullPolicy());
  }

  @Test
  void aWorkspaceOrDeskLeaseAlwaysMountsTheCredentialVolumeAtClaudeHome() {
    for (SlotType type : List.of(SlotType.WORKSPACE, SlotType.DESK, SlotType.AGENT)) {
      for (String credential : List.of("qits-system-runner-dot-claude-1a2b3c4d", "qits_shared_dot_claude")) {
        ContainerSpec c =
            SlotPolicy.of(type)
                .containerSpec(
                    NAME,
                    spec(imageOf(type), Map.of(), "1000"),
                    new SlotPolicy.Mounts("w", credential, "m", "p"),
                    LEASES);
        assertTrue(
            c.sharedMounts().contains(new ContainerSpec.SharedMount(credential, "/claude-home")),
            type + " " + credential);
        assertEquals("/claude-home/.claude", c.env().get("CLAUDE_CONFIG_DIR"));
      }
    }
  }

  // --- the refusals ------------------------------------------------------------------------------

  @Test
  void aCiLeaseOfTheCiImageAndANonRootUserPasses() {
    assertEquals(
        Optional.empty(),
        SlotPolicy.CI.refusal(entry(SlotType.CI, spec(CI_IMAGE, env(), "1001"), null), IMAGES),
        "no work key: CI has no work volume");
    assertTrue(
        SlotPolicy.CI
            .refusal(entry(SlotType.CI, spec(WS_IMAGE, env(), "1001"), null), IMAGES)
            .orElseThrow()
            .contains("is not a CI image"));
    assertTrue(
        SlotPolicy.CI
            .refusal(entry(SlotType.CI, spec(CI_IMAGE, env(), "0"), null), IMAGES)
            .orElseThrow()
            .contains("may not run as user 0"));
  }

  @Test
  void aSpecEnvKeyThePolicyOwnsIsRefusedNamingIt() {
    for (SlotType type : SlotType.values()) {
      for (String key : Set.of("BUILDKIT_HOST", "QITS_CI_BUILDER_SLOTS", "HOME", "CLAUDE_CONFIG_DIR")) {
        Map<String, String> env = new LinkedHashMap<>(envOf(type));
        env.put(key, "/somewhere");
        Optional<String> refused =
            SlotPolicy.of(type).refusal(entry(type, spec(imageOf(type), env, "1000"), key(type)), IMAGES);
        assertTrue(refused.isPresent(), type + " " + key);
        assertTrue(refused.get().contains(key), refused.get());
      }
      assertEquals(
          Optional.empty(),
          SlotPolicy.of(type)
              .refusal(entry(type, spec(imageOf(type), envOf(type), "1000"), key(type)), IMAGES));
    }
  }

  @Test
  void theImageMustStartWithItsTypesPinnedPrefix() {
    assertTrue(
        SlotPolicy.WORKSPACE
            .refusal(entry(SlotType.WORKSPACE, spec(DESK_IMAGE, Map.of(), "1000"), "ws-1"), IMAGES)
            .orElseThrow()
            .contains("is not a WORKSPACE image"));
    assertTrue(
        SlotPolicy.DESK
            .refusal(entry(SlotType.DESK, spec("docker.io/library/alpine:3", Map.of(), "1000"), "desk-1"), IMAGES)
            .orElseThrow()
            .contains("is not a DESK image"));
    assertTrue(
        SlotPolicy.AGENT
            .refusal(entry(SlotType.AGENT, spec(DESK_IMAGE, Map.of(), "1000"), "agent-1"), IMAGES)
            .orElseThrow()
            .contains("is not a AGENT image"));
    assertTrue(
        SlotPolicy.AGENT
            .refusal(
                entry(SlotType.AGENT, spec(AGENT_IMAGE, Map.of(), "1000"), "agent-1"),
                new SlotImages(
                    REGISTRY + "ci-", REGISTRY + "workspace", REGISTRY + "project-agent"))
            .orElseThrow()
            .contains("no AGENT image is pinned"),
        "a host from before qits-2519 names no agent prefix");
    assertTrue(
        SlotPolicy.WORKSPACE
            .refusal(entry(SlotType.WORKSPACE, spec(WS_IMAGE, Map.of(), "1000"), "ws-1"), SlotImages.NONE)
            .orElseThrow()
            .contains("no WORKSPACE image is pinned"));
  }

  @Test
  void theUserComesFromTheSpecAndIsNeverRoot() {
    for (String root : List.of("0", "00", "root", "0:0", "root:1000", "ROOT")) {
      assertTrue(
          SlotPolicy.WORKSPACE
              .refusal(entry(SlotType.WORKSPACE, spec(WS_IMAGE, Map.of(), root), "ws-1"), IMAGES)
              .isPresent(),
          root);
    }
    for (String none : new String[] {null, "", "  "}) {
      assertTrue(
          SlotPolicy.DESK
              .refusal(entry(SlotType.DESK, spec(DESK_IMAGE, Map.of(), none), "desk-1"), IMAGES)
              .orElseThrow()
              .contains("must name its user"));
    }
    for (String user : List.of("1000", "1001", "1000:1000", "10")) {
      assertEquals(
          Optional.empty(),
          SlotPolicy.DESK.refusal(entry(SlotType.DESK, spec(DESK_IMAGE, Map.of(), user), "desk-1"), IMAGES),
          user);
      assertEquals(
          Optional.empty(),
          SlotPolicy.AGENT.refusal(
              entry(SlotType.AGENT, spec(AGENT_IMAGE, Map.of(), user), "agent-1"), IMAGES),
          user);
    }
    for (String root : List.of("0", "root", "0:0")) {
      assertTrue(
          SlotPolicy.AGENT
              .refusal(entry(SlotType.AGENT, spec(AGENT_IMAGE, Map.of(), root), "agent-1"), IMAGES)
              .isPresent(),
          root);
    }
  }

  @Test
  void aWorkspaceOrDeskLeaseNeedsAWorkKeyOfItsOwnKind() {
    assertTrue(
        SlotPolicy.WORKSPACE
            .refusal(entry(SlotType.WORKSPACE, spec(WS_IMAGE, Map.of(), "1000"), null), IMAGES)
            .isPresent());
    assertTrue(
        SlotPolicy.WORKSPACE
            .refusal(entry(SlotType.WORKSPACE, spec(WS_IMAGE, Map.of(), "1000"), "desk-1"), IMAGES)
            .isPresent());
    assertTrue(
        SlotPolicy.DESK
            .refusal(entry(SlotType.DESK, spec(DESK_IMAGE, Map.of(), "1000"), "desk-../x"), IMAGES)
            .isPresent());
    assertEquals(
        Optional.empty(),
        SlotPolicy.DESK.refusal(
            entry(
                SlotType.DESK,
                spec(DESK_IMAGE, Map.of(), "1000"),
                "desk-5ca0e7e9-7dd8-4128-bbdd-58aa40d9b397"),
            IMAGES));
    for (String wrong : java.util.Arrays.asList(null, "desk-1", "ws-1", "agent-../x")) {
      assertTrue(
          SlotPolicy.AGENT
              .refusal(entry(SlotType.AGENT, spec(AGENT_IMAGE, Map.of(), "1000"), wrong), IMAGES)
              .isPresent(),
          String.valueOf(wrong));
    }
    assertTrue(
        SlotPolicy.DESK
            .refusal(entry(SlotType.DESK, spec(DESK_IMAGE, Map.of(), "1000"), "agent-1"), IMAGES)
            .isPresent(),
        "an agent's work key is never a desk's");
    assertEquals(
        Optional.empty(),
        SlotPolicy.AGENT.refusal(
            entry(
                SlotType.AGENT,
                spec(AGENT_IMAGE, Map.of(), "1000"),
                "agent-5ca0e7e9-7dd8-4128-bbdd-58aa40d9b397"),
            IMAGES));
  }

  // --- RELEASE (qits-3372) -----------------------------------------------------------------------

  @Test
  void releaseIsTheDossiersColumn() {
    SlotPolicy release = SlotPolicy.of(SlotType.RELEASE);
    assertTrue(release.enabled);
    assertFalse(release.credentialHome, "/claude-home: never");
    assertTrue(release.workVolume, "/workspace: the request's work volume");
    assertEquals(List.of(), release.caches, "no cache: the volume holds the dependencies");
    assertFalse(release.buildNetwork, "no build plane");
    assertFalse(release.injectsBuildkitHost);
    assertTrue(release.capDropAll);
    assertTrue(release.noNewPrivileges);
    assertTrue(release.init);
    assertFalse(release.restartUnlessStopped);
    assertFalse(release.lifecycle().restartsUnlessStopped(), "restart: no, it runs once");
    assertFalse(release.nodeGit, "/run/qits-node: never");
    assertFalse(release.agentVolumes(), "no external node volume is ever asked after");
    assertEquals("rel-", release.workKeyPrefix);
    assertTrue(release.step);
    assertTrue(release.onLeaseNetwork(), "the lease network, as the agent types (qits-2269)");
    assertEquals(List.of(LEASES), release.networks(null, LEASES));

    SlotPolicy.Mounts mounts =
        new SlotPolicy.Mounts(
            "qits-system-runner-work-rel-qrels-rr-1-1a2b3c4d",
            "qits_shared_dot_claude",
            "qits_shared_m2",
            "qits_shared_pnpm",
            "qits-system-runner-ci-git-1a2b3c4d",
            "qits-system-runner-ci-daemon-1a2b3c4d",
            "qits-system-runner-node-git-1a2b3c4d");
    LeaseSpec spec =
        new LeaseSpec(RELEASE_IMAGE, stepEnv(), "1001", new Limits("4000m", null, null, null, null));
    ContainerSpec c = release.containerSpec(NAME, spec, mounts, null, LEASES);
    assertEquals(RELEASE_IMAGE, c.image());
    assertEquals(NAME, c.explicitName());
    assertEquals("1001", c.user());
    assertTrue(c.init(), "--init: tini reaps the step's children and passes on a stop");
    assertEquals(LEASES, c.network());
    assertFalse(c.hostDockerSocket());
    assertEquals(
        List.of(
            new ContainerSpec.VolumeMount(
                "qits-system-runner-work-rel-qrels-rr-1-1a2b3c4d", "/workspace")),
        c.volumeMounts(),
        "the work volume, whatever else the node has");
    assertEquals(List.of(), c.sharedMounts(), "no credential volume, cache or routing volume");
    assertEquals(stepEnv(), c.env(), "the spec's environment as it is: no CLAUDE_CONFIG_DIR");
    assertEquals(List.of("/bin/sh"), c.entrypoint());
    assertEquals(List.of("-c", SlotPolicy.STEP_WRAPPER), c.args());
    assertEquals(
        new ContainerSpec.SecurityPosture(true, true, "4000m", null, null, null, null),
        c.security(),
        "CI's hardening, and the memory limit exactly as qits-system wrote it");
  }

  /**
   * qits-3601: a RELEASE lease sees its work volume at /work/<key> too, the path the preparer made
   * the request's worktrees at; git finds them there by their absolute links. Never for a key that
   * is not rel-<word>, and the preparer keeps its own one mount.
   */
  @Test
  void aReleaseLeaseSeesItsWorkVolumeAtWorkKeyTooWhereThePreparerSeesIt() {
    String volume = "qits-system-runner-work-rel-qrels-rr-1-1a2b3c4d";
    LeaseSpec spec =
        new LeaseSpec(RELEASE_IMAGE, stepEnv(), "1001", new Limits("4000m", null, null, null, null));
    SlotPolicy.Mounts mounts = releaseMounts().withWorkKey(RELEASE_KEY);
    assertEquals(RELEASE_KEY, mounts.workKey());
    assertEquals(
        List.of(
            new ContainerSpec.VolumeMount(volume, "/workspace"),
            new ContainerSpec.VolumeMount(volume, "/work/" + RELEASE_KEY)),
        SlotPolicy.RELEASE.containerSpec(NAME, spec, mounts, null, LEASES).volumeMounts());
    assertEquals(
        List.of(new ContainerSpec.VolumeMount(volume, "/workspace")),
        SlotPolicy.RELEASE
            .containerSpec(NAME, spec, releaseMounts().withWorkKey("rel-../x"), null, LEASES)
            .volumeMounts(),
        "a key that could climb out is never a path");
    assertEquals(
        List.of(new ContainerSpec.VolumeMount(volume, "/work")),
        SlotPolicy.PREPARER
            .containerSpec(NAME, new LeaseSpec(RELEASE_IMAGE, Map.of(), "1001",
                new Limits("1g", null, null, null, null)), mounts, null, LEASES)
            .volumeMounts(),
        "the preparer mounts the whole release work volume once");
    assertEquals(Optional.of("/work/rel-a_b-1"), SlotPolicy.workAlias("rel-a_b-1"));
    assertEquals(Optional.empty(), SlotPolicy.workAlias(null));
    assertEquals(Optional.empty(), SlotPolicy.workAlias("ws-x"));
  }

  /**
   * qits-3377: CI and RELEASE differ in one place. Both put the node mirror's artifacts values in
   * the lease's environment, each with the values reached from its own networks; the agent types
   * read the routing file instead.
   */
  @Test
  void ciAndReleaseGetTheNodesArtifactsInTheEnvironmentTheAgentTypesReadTheFile() {
    assertEquals(SlotPolicy.NodeArtifacts.CI_NETWORKS, SlotPolicy.CI.nodeArtifacts);
    assertEquals(SlotPolicy.NodeArtifacts.LEASE_NETWORK, SlotPolicy.RELEASE.nodeArtifacts);
    for (SlotPolicy agent : List.of(SlotPolicy.WORKSPACE, SlotPolicy.DESK, SlotPolicy.AGENT)) {
      assertEquals(SlotPolicy.NodeArtifacts.SPEC, agent.nodeArtifacts, agent.toString());
      assertTrue(agent.nodeGit, agent + " mounts the file instead");
    }
    assertTrue(SlotPolicy.NodeArtifacts.CI_NETWORKS.inEnvironment());
    assertTrue(SlotPolicy.NodeArtifacts.LEASE_NETWORK.inEnvironment());
    assertFalse(SlotPolicy.NodeArtifacts.SPEC.inEnvironment());

    // and everything else between the two stays as it was: RELEASE has no build plane and no
    // shared cache, CI no work volume
    assertTrue(SlotPolicy.CI.buildNetwork && SlotPolicy.CI.injectsBuildkitHost);
    assertFalse(SlotPolicy.RELEASE.buildNetwork || SlotPolicy.RELEASE.injectsBuildkitHost);
    assertEquals(List.of(Cache.CI_GIT, Cache.CI_DAEMON), SlotPolicy.CI.caches);
    assertEquals(List.of(), SlotPolicy.RELEASE.caches);
    assertFalse(SlotPolicy.CI.workVolume);
    assertTrue(SlotPolicy.RELEASE.workVolume);
  }

  /**
   * qits-3377: with the node mirror's artifacts routed, a RELEASE lease's spec values are replaced
   * by the node's — only those the spec sets — and it gets {@code QITS_NODE_GOPROXY} beside {@code
   * GOPROXY}, as a CI lease does. Nothing else is added: no build plane, no token, no mount but
   * its work volume.
   */
  @Test
  void aReleaseLeaseReadsArtifactsThroughTheNodeWhileTheMirrorRoutesThem() {
    Map<String, String> node = NodeMirrorPlane.nodeArtifacts("172.30.0.1");
    Map<String, String> platform = releasePlatformEnv();
    platform.put("QITS_NODE_GOPROXY", "http://10.0.0.9:47380/artifacts/registry/evil,off");

    ContainerSpec c =
        SlotPolicy.RELEASE.containerSpec(
            NAME, spec(RELEASE_IMAGE, platform, "1001"), releaseMounts(), BUILD, LEASES, node);

    Map<String, String> expected = new LinkedHashMap<>(stepEnv());
    expected.putAll(node);
    expected.put("GONOSUMDB", "qits.example.eu");
    expected.put("QITS_NODE_GOPROXY", node.get("GOPROXY"));
    assertEquals(expected, c.env(), "the node's five values, the node's GOPROXY, the rest the spec's");
    assertEquals(
        "http://172.30.0.1:47380/artifacts/registry/artifacts/maven/maven",
        c.env().get("QITS_MAVEN_REPOSITORY_URL"));
    assertEquals(
        "http://172.30.0.1:47380/artifacts/mirror/npm/npmjs/", c.env().get("QITS_NPM_PROXY_URL"));
    assertEquals("qits_tok_X", c.env().get("QITS_TOKEN"), "only the token the requester passed");
    assertReleaseHasNoBuildPlaneNoTokenAndNoSharedMount(c);

    ContainerSpec partial =
        SlotPolicy.RELEASE.containerSpec(
            NAME, spec(RELEASE_IMAGE, stepEnv(), "1001"), releaseMounts(), BUILD, LEASES, node);
    assertEquals(stepEnv(), partial.env(), "a key the spec lacks stays out, GOPROXY with it");
  }

  /**
   * qits-3377: while the node mirror does not route artifacts — off, not ready, or not reached
   * from the lease network — a RELEASE lease keeps its spec's addresses, as a CI lease does there,
   * and a spec's own {@code QITS_NODE_GOPROXY} is still dropped.
   */
  @Test
  void aReleaseLeaseKeepsItsSpecsAddressesWhileTheMirrorRoutesNone() {
    Map<String, String> platform = releasePlatformEnv();
    Map<String, String> forged = new LinkedHashMap<>(platform);
    forged.put("QITS_NODE_GOPROXY", "http://10.0.0.9:47380/artifacts/registry/evil,off");

    ContainerSpec c =
        SlotPolicy.RELEASE.containerSpec(
            NAME, spec(RELEASE_IMAGE, forged, "1001"), releaseMounts(), null, LEASES, Map.of());

    assertEquals(platform, c.env(), "the spec's own URLs; its QITS_NODE_GOPROXY dropped");
    assertReleaseHasNoBuildPlaneNoTokenAndNoSharedMount(c);
    assertEquals(
        SlotPolicy.RELEASE
            .containerSpec(NAME, spec(RELEASE_IMAGE, platform, "1001"), releaseMounts(), null, LEASES)
            .env(),
        c.env(),
        "the same as the call without node values");
  }

  /**
   * qits-3377: while the node mirror's git routing is written, a RELEASE lease gets {@code
   * QITS_NODE_GIT_URL} — added, though the spec names none — and with it no credential, no mount
   * and no other variable. Off or unhealthy the values carry no git base, and the lease has none.
   * A spec's own is dropped either way: only the runner names the node's mirror.
   */
  @Test
  void aReleaseLeaseGetsTheNodesGitBaseOnlyWhileTheGitRoutingIsWritten() {
    String git = "http://172.30.0.1:47380/git/";
    Map<String, String> forged = stepEnv();
    forged.put("QITS_NODE_GIT_URL", "http://10.0.0.9:47380/git/");

    ContainerSpec on =
        SlotPolicy.RELEASE.containerSpec(
            NAME,
            spec(RELEASE_IMAGE, forged, "1001"),
            releaseMounts(),
            null,
            LEASES,
            Map.of("QITS_NODE_GIT_URL", git));
    Map<String, String> expected = new LinkedHashMap<>(stepEnv());
    expected.put("QITS_NODE_GIT_URL", git);
    assertEquals(expected, on.env(), "the spec's environment and the node's git base, nothing else");
    assertReleaseHasNoBuildPlaneNoTokenAndNoSharedMount(on);

    Map<String, String> withArtifacts = new LinkedHashMap<>(NodeMirrorPlane.nodeArtifacts("172.30.0.1"));
    withArtifacts.put("QITS_NODE_GIT_URL", git);
    ContainerSpec both =
        SlotPolicy.RELEASE.containerSpec(
            NAME, spec(RELEASE_IMAGE, releasePlatformEnv(), "1001"), releaseMounts(), null, LEASES, withArtifacts);
    assertEquals(git, both.env().get("QITS_NODE_GIT_URL"));
    assertEquals(
        withArtifacts.get("QITS_MAVEN_REPOSITORY_URL"), both.env().get("QITS_MAVEN_REPOSITORY_URL"));

    for (Map<String, String> offOrUnhealthy :
        List.of(Map.<String, String>of(), NodeMirrorPlane.nodeArtifacts("172.30.0.1"))) {
      ContainerSpec off =
          SlotPolicy.RELEASE.containerSpec(
              NAME, spec(RELEASE_IMAGE, forged, "1001"), releaseMounts(), null, LEASES, offOrUnhealthy);
      assertFalse(off.env().containsKey("QITS_NODE_GIT_URL"), "no git base: " + off.env());
      assertEquals(stepEnv(), off.env(), "the spec's environment, its forged git base dropped");
    }
  }

  /**
   * qits-3377: the agent types read the node's git routing from their mounted file, so a value
   * map that carries the git base changes nothing of theirs; their argvs are held byte for byte by
   * {@code SlotPolicyGoldenTest}.
   */
  @Test
  void theAgentTypesNeverGetTheGitBaseInTheirEnvironment() {
    for (SlotPolicy agent : List.of(SlotPolicy.WORKSPACE, SlotPolicy.DESK, SlotPolicy.AGENT)) {
      ContainerSpec c =
          agent.containerSpec(
              NAME,
              spec(REGISTRY + agent.type.name().toLowerCase() + ":1", stepEnv(), "1001"),
              releaseMounts(),
              null,
              LEASES,
              Map.of("QITS_NODE_GIT_URL", "http://172.30.0.1:47380/git/"));
      assertFalse(c.env().containsKey("QITS_NODE_GIT_URL"), agent.toString());
    }
  }

  @Test
  void aReleaseSpecMayNotAskForTheBuildPlane() {
    for (String key : List.of("BUILDKIT_HOST", "QITS_CI_BUILDER_SLOTS")) {
      Map<String, String> env = stepEnv();
      env.put(key, "tcp://somewhere:1234");
      assertTrue(
          SlotPolicy.RELEASE
              .refusal(entry(SlotType.RELEASE, spec(RELEASE_IMAGE, env, "1001"), RELEASE_KEY), IMAGES)
              .orElseThrow()
              .contains("spec env " + key + " is set by the RELEASE slot policy"),
          key);
    }
  }

  private static void assertReleaseHasNoBuildPlaneNoTokenAndNoSharedMount(ContainerSpec c) {
    assertFalse(c.env().containsKey("BUILDKIT_HOST"), "no builder access");
    assertFalse(c.env().containsKey("QITS_CI_BUILDER_SLOTS"));
    assertFalse(c.env().containsKey("CLAUDE_CONFIG_DIR"));
    assertTrue(
        c.env().keySet().stream()
            .filter(k -> k.contains("SECRET") || k.contains("CLIENT"))
            .findAny()
            .isEmpty(),
        "no client secret from the runner: " + c.env().keySet());
    assertEquals(LEASES, c.network(), "the lease network, never the build network");
    assertTrue(c.extraNetworks().isEmpty());
    assertFalse(c.hostDockerSocket(), "no docker socket");
    assertEquals(List.of(), c.sharedMounts(), "no shared cache, credential or routing volume");
    assertEquals(
        List.of(
            new ContainerSpec.VolumeMount(
                "qits-system-runner-work-rel-qrels-rr-1-1a2b3c4d", "/workspace")),
        c.volumeMounts(),
        "the work volume at /workspace, as since qits-3372");
  }

  /** The step environment with the platform's addresses, as qits-release writes it. */
  private static Map<String, String> releasePlatformEnv() {
    Map<String, String> env = stepEnv();
    env.put("QITS_MAVEN_REPOSITORY_URL", "https://registry.qits.example.eu/artifacts/maven/maven");
    env.put("QITS_MAVEN_CENTRAL_URL", "https://mirror.qits.example.eu/mirror/maven/central");
    env.put("QITS_NPM_REGISTRY_URL", "https://registry.qits.example.eu/artifacts/npm/npm/");
    env.put("QITS_NPM_PROXY_URL", "https://mirror.qits.example.eu/npm/npmjs/");
    env.put(
        "GOPROXY",
        "https://registry.qits.example.eu/artifacts/go/go,"
            + "https://mirror.qits.example.eu/mirror/go/golang,off");
    env.put("GONOSUMDB", "qits.example.eu");
    return env;
  }

  /** Every volume the node has, so a RELEASE lease that mounted more than its own would show. */
  private static SlotPolicy.Mounts releaseMounts() {
    return new SlotPolicy.Mounts(
        "qits-system-runner-work-rel-qrels-rr-1-1a2b3c4d",
        "qits_shared_dot_claude",
        "qits_shared_m2",
        "qits_shared_pnpm",
        "qits-system-runner-ci-git-1a2b3c4d",
        "qits-system-runner-ci-daemon-1a2b3c4d",
        "qits-system-runner-node-git-1a2b3c4d");
  }

  @Test
  void theStepWrapperRunsTheScriptOnceInTheWorkspaceWithStderrJoinedAndItsExitCode(
      @org.junit.jupiter.api.io.TempDir java.nio.file.Path workspace) throws Exception {
    assertTrue(
        SlotPolicy.STEP_WRAPPER.startsWith("cd /workspace || exit\n"),
        "the step starts in /workspace");
    String wrapper = SlotPolicy.STEP_WRAPPER.replace("/workspace", workspace.toString());
    ProcessBuilder pb = new ProcessBuilder("/bin/sh", "-c", wrapper);
    pb.environment()
        .put(
            SystemRunnerProtocol.RELEASE_STEP,
            "pwd; echo out; echo err >&2; touch made-here; exit 7");
    Process p = pb.start();
    String out = new String(p.getInputStream().readAllBytes());
    String err = new String(p.getErrorStream().readAllBytes());
    assertEquals(7, p.waitFor(), "the step's own exit code");
    assertEquals(workspace + "\nout\nerr\n", out, "stderr joined to stdout, in order");
    assertEquals("", err);
    assertTrue(java.nio.file.Files.exists(workspace.resolve("made-here")));
  }

  @Test
  void aReleaseLeaseWithoutAStepScriptIsHeldOpenForTheOwnersCommands() {
    for (String none : new String[] {null, "", "  "}) {
      Map<String, String> env = env();
      if (none != null) {
        env.put(SystemRunnerProtocol.RELEASE_STEP, none);
      }
      LeaseSpec spec = spec(RELEASE_IMAGE, env, "1001");
      assertEquals(
          Optional.empty(),
          SlotPolicy.RELEASE.refusal(entry(SlotType.RELEASE, spec, RELEASE_KEY), IMAGES),
          "qits-3601: no step script is a lease the owner runs commands in");
      ContainerSpec c = SlotPolicy.RELEASE.containerSpec(NAME, spec, releaseMounts(), LEASES);
      assertEquals(List.of("/bin/sh"), c.entrypoint(), String.valueOf(none));
      assertEquals(List.of("-c", SlotPolicy.HOLD_WRAPPER), c.args(), String.valueOf(none));
    }
    assertEquals("cd /workspace || exit\nexec tail -f /dev/null\n", SlotPolicy.HOLD_WRAPPER);
    assertEquals(
        Optional.empty(),
        SlotPolicy.WORKSPACE.refusal(
            entry(SlotType.WORKSPACE, spec(WS_IMAGE, env(), "1000"), "ws-1"), IMAGES),
        "no other type runs a step");
    assertTrue(
        SlotPolicy.WORKSPACE
            .containerSpec(NAME, spec(WS_IMAGE, stepEnv(), "1000"), MOUNTS, LEASES)
            .entrypoint()
            .isEmpty(),
        "and none gets the wrapper, whatever its environment says");
  }

  // --- the preparer (qits-3601) ------------------------------------------------------------------

  private static LeaseEntry preparerEntry(LeaseSpec spec) {
    return new LeaseEntry(
        "p1",
        SlotType.RELEASE,
        DesiredState.RUNNING,
        spec,
        "h1",
        null,
        null,
        0,
        null,
        SystemRunnerProtocol.ROLE_PREPARER);
  }

  @Test
  void aPreparerIsReleaseWithTheWholeReleaseWorkVolumeAndARestart() {
    LeaseSpec spec =
        new LeaseSpec(RELEASE_IMAGE, env(), "1001", new Limits("1024m", null, null, null, null));
    assertEquals(SlotPolicy.PREPARER, SlotPolicy.of(preparerEntry(spec)));
    assertEquals(SlotPolicy.RELEASE, SlotPolicy.of(entry(SlotType.RELEASE, spec, RELEASE_KEY)));
    assertEquals(
        SlotPolicy.WORKSPACE,
        SlotPolicy.of(
            new LeaseEntry(
                "w1", SlotType.WORKSPACE, DesiredState.RUNNING, spec, "h", "ws-1", null, 0, null,
                SystemRunnerProtocol.ROLE_PREPARER)),
        "the role means something on a RELEASE lease alone");
    SlotPolicy p = SlotPolicy.PREPARER;
    assertTrue(p.preparer());
    assertFalse(SlotPolicy.RELEASE.preparer());
    assertEquals(SlotType.RELEASE, p.type);
    assertFalse(p.workVolume, "no request's work key");
    assertFalse(p.step);
    assertTrue(p.restartUnlessStopped, "it serves every request: it comes back when it dies");
    assertTrue(p.lifecycle().restartsUnlessStopped());
    assertTrue(p.capDropAll);
    assertTrue(p.noNewPrivileges);
    assertTrue(p.init);
    assertFalse(p.agentVolumes());
    assertEquals(Optional.empty(), p.refusal(preparerEntry(spec), IMAGES), "no work key needed");
    assertTrue(
        p.refusal(preparerEntry(spec(WS_IMAGE, env(), "1001")), IMAGES).isPresent(),
        "a release image alone");
    assertTrue(
        p.refusal(preparerEntry(spec(RELEASE_IMAGE, env(), "0")), IMAGES).isPresent(),
        "never root");

    SlotPolicy.Mounts mounts =
        new SlotPolicy.Mounts(
            "qits-system-runner-release-work-1a2b3c4d",
            "qits_shared_dot_claude",
            "qits_shared_m2",
            "qits_shared_pnpm",
            "qits-system-runner-ci-git-1a2b3c4d",
            "qits-system-runner-ci-daemon-1a2b3c4d",
            "qits-system-runner-node-git-1a2b3c4d");
    ContainerSpec c = p.containerSpec(NAME, spec, mounts, LEASES);
    assertEquals(
        List.of(new ContainerSpec.VolumeMount("qits-system-runner-release-work-1a2b3c4d", "/work")),
        c.volumeMounts(),
        "the release work volume whole, and nothing else of the node's");
    assertEquals(List.of(), c.sharedMounts());
    assertEquals(List.of("/bin/sh"), c.entrypoint());
    assertEquals(List.of("-c", SlotPolicy.PREPARER_WRAPPER), c.args());
    assertEquals(
        new ContainerSpec.SecurityPosture(true, true, "1024m", null, null, null, null),
        c.security());
    assertEquals(LEASES, c.network());
  }

  @Test
  void thePreparerWrapperRunsItsStepInWorkOrHoldsTheContainerOpen(
      @org.junit.jupiter.api.io.TempDir java.nio.file.Path work) throws Exception {
    String wrapper = SlotPolicy.PREPARER_WRAPPER.replace("/work", work.toString());
    ProcessBuilder pb = new ProcessBuilder("/bin/sh", "-c", wrapper);
    pb.environment().put(SystemRunnerProtocol.RELEASE_STEP, "pwd; echo err >&2; exit 4");
    Process p = pb.start();
    String out = new String(p.getInputStream().readAllBytes());
    assertEquals(4, p.waitFor());
    assertEquals(work + "\nerr\n", out);
    assertTrue(SlotPolicy.PREPARER_WRAPPER.endsWith("exec tail -f /dev/null\n"));
    ProcessBuilder held = new ProcessBuilder("/bin/sh", "-c", wrapper);
    held.environment().remove(SystemRunnerProtocol.RELEASE_STEP);
    Process h = held.start();
    assertFalse(h.waitFor(300, java.util.concurrent.TimeUnit.MILLISECONDS), "held open");
    h.destroyForcibly().waitFor();
  }

  @Test
  void aReleaseImageMustBeInTheBuildImagesDirectory() {
    for (String image :
        List.of(
            REGISTRY + "build-images/ci-slot:1",
            REGISTRY + "build-images/go@sha256:abc",
            REGISTRY + "build-images:1")) {
      assertEquals(
          Optional.empty(),
          SlotPolicy.RELEASE.refusal(
              entry(SlotType.RELEASE, spec(image, stepEnv(), "1001"), RELEASE_KEY), IMAGES),
          image);
    }
    for (String image :
        List.of(
            REGISTRY + "build-images-other/x:1",
            REGISTRY + "build-images",
            REGISTRY + "workspace:1",
            "docker.io/library/alpine:3")) {
      assertTrue(
          SlotPolicy.RELEASE
              .refusal(entry(SlotType.RELEASE, spec(image, stepEnv(), "1001"), RELEASE_KEY), IMAGES)
              .orElseThrow()
              .contains("is not a RELEASE image"),
          image);
    }
    assertTrue(
        SlotPolicy.RELEASE
            .refusal(
                entry(SlotType.RELEASE, spec(RELEASE_IMAGE, stepEnv(), "1001"), RELEASE_KEY),
                new SlotImages(
                    REGISTRY + "ci-", REGISTRY + "workspace", REGISTRY + "project-agent", REGISTRY + "agent"))
            .orElseThrow()
            .contains("no RELEASE image is pinned"),
        "a host from before qits-3372 names no release prefix");
    assertTrue(SlotPolicy.underDirectory("r/qits/build-images/x", "r/qits/build-images/"));
    assertFalse(SlotPolicy.underDirectory("r/qits/build-images/", "r/qits/build-images/"));
  }

  @Test
  void aReleaseLeaseNeedsARelWorkKeyAndRunsAsNoRoot() {
    for (String wrong : java.util.Arrays.asList(null, "ws-1", "rr-1", "desk-1", "rel-../x", "rel-A")) {
      assertTrue(
          SlotPolicy.RELEASE
              .refusal(entry(SlotType.RELEASE, spec(RELEASE_IMAGE, stepEnv(), "1001"), wrong), IMAGES)
              .isPresent(),
          String.valueOf(wrong));
    }
    for (String root : List.of("0", "root", "0:0")) {
      assertTrue(
          SlotPolicy.RELEASE
              .refusal(entry(SlotType.RELEASE, spec(RELEASE_IMAGE, stepEnv(), root), RELEASE_KEY), IMAGES)
              .isPresent(),
          root);
    }
    assertTrue(
        SlotPolicy.WORKSPACE
            .refusal(entry(SlotType.WORKSPACE, spec(WS_IMAGE, env(), "1000"), RELEASE_KEY), IMAGES)
            .isPresent(),
        "a release request's volume is never a workspace's");
  }

  // --- the request's own image builder (qits-3959) ----------------------------------------------

  private static Map<String, String> builderEnv(String value) {
    Map<String, String> env = new LinkedHashMap<>(env());
    env.put(SystemRunnerProtocol.RELEASE_IMAGE_BUILDER, value);
    return env;
  }

  @Test
  void aRequestLeaseThatAsksForItsBuilderDropsNoNewPrivilegesAndMayMakeUserNamespaces() {
    LeaseSpec builder =
        spec(RELEASE_IMAGE, builderEnv(SystemRunnerProtocol.IMAGE_BUILDER_ROOTLESS), "1001");
    LeaseEntry entry = entry(SlotType.RELEASE, builder, RELEASE_KEY);
    assertEquals(Optional.empty(), SlotPolicy.RELEASE.refusal(entry, IMAGES));
    assertTrue(SlotPolicy.RELEASE.imageBuilder(builder));

    ContainerSpec c =
        SlotPolicy.RELEASE.containerSpec(
            NAME, builder, releaseMounts().withWorkKey(RELEASE_KEY), null, LEASES);
    assertTrue(c.security().capDropAll(), "cap-drop ALL stays");
    assertFalse(c.security().noNewPrivileges(), "newuidmap's file capabilities need it off");

    LeaseSpec plain = spec(RELEASE_IMAGE, env(), "1001");
    assertFalse(SlotPolicy.RELEASE.imageBuilder(plain), "absent is the policy as it always was");
    ContainerSpec p =
        SlotPolicy.RELEASE.containerSpec(
            NAME, plain, releaseMounts().withWorkKey(RELEASE_KEY), null, LEASES);
    assertTrue(p.security().noNewPrivileges());
    assertEquals(p.volumeMounts(), c.volumeMounts(), "every other cell stays RELEASE's");
    assertEquals(p.network(), c.network());
    assertEquals(p.init(), c.init());
  }

  @Test
  void onlyARequestLeaseWithItsOwnBuilderGetsTheNodesRegistryTablesAndNeverTheSpecsOwn() {
    String registries = "[registry.\"quay.io\"]\n  mirrors = [\"172.31.0.1:47381/m/quay\"]\n";
    String key = SystemRunnerProtocol.RELEASE_BUILDKIT_REGISTRY_CONFIG;
    String encoded =
        java.util.Base64.getEncoder()
            .encodeToString(registries.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    Map<String, String> ownEnv = builderEnv(SystemRunnerProtocol.IMAGE_BUILDER_ROOTLESS);
    ownEnv.put(key, "c3BlYw==");
    LeaseSpec builder = spec(RELEASE_IMAGE, ownEnv, "1001");

    ContainerSpec c =
        SlotPolicy.RELEASE.containerSpec(
            NAME, builder, releaseMounts().withWorkKey(RELEASE_KEY), null, LEASES, Map.of(),
            Map.of(), null, registries);
    assertEquals(encoded, c.env().get(key), "the runner's, base64, never the spec's");
    assertFalse(c.env().get(key).contains("\n"), "one line");

    ContainerSpec none =
        SlotPolicy.RELEASE.containerSpec(
            NAME, builder, releaseMounts().withWorkKey(RELEASE_KEY), null, LEASES, Map.of(),
            Map.of(), null, null);
    assertFalse(none.env().containsKey(key), "no tables, nothing: not even the spec's own");

    ContainerSpec plain =
        SlotPolicy.RELEASE.containerSpec(
            NAME, spec(RELEASE_IMAGE, env(), "1001"), releaseMounts().withWorkKey(RELEASE_KEY),
            null, LEASES, Map.of(), Map.of(), null, registries);
    assertFalse(plain.env().containsKey(key), "a plain request lease builds on the shared builder");
  }

  @Test
  void anImageBuilderNeedsANumericUidThatIsNotZero() {
    for (String user : List.of("build", "root", "0", "1001:1001")) {
      Optional<String> refused =
          SlotPolicy.RELEASE.refusal(
              entry(
                  SlotType.RELEASE,
                  spec(RELEASE_IMAGE, builderEnv(SystemRunnerProtocol.IMAGE_BUILDER_ROOTLESS), user),
                  RELEASE_KEY),
              IMAGES);
      assertTrue(refused.isPresent(), user);
    }
    Optional<String> named =
        SlotPolicy.RELEASE.refusal(
            entry(
                SlotType.RELEASE,
                spec(RELEASE_IMAGE, builderEnv(SystemRunnerProtocol.IMAGE_BUILDER_ROOTLESS), "build"),
                RELEASE_KEY),
            IMAGES);
    assertTrue(named.orElseThrow().contains("numeric uid"), named::toString);
  }

  @Test
  void anImageBuilderOfAnotherKindIsRefused() {
    Optional<String> refused =
        SlotPolicy.RELEASE.refusal(
            entry(SlotType.RELEASE, spec(RELEASE_IMAGE, builderEnv("privileged"), "1001"),
                RELEASE_KEY),
            IMAGES);
    assertTrue(refused.orElseThrow().contains("takes only rootless-buildkit"), refused::toString);
  }

  @Test
  void thePreparerAndEveryOtherTypeAreRefusedAnImageBuilder() {
    Optional<String> refused =
        SlotPolicy.PREPARER.refusal(
            preparerEntry(
                new LeaseSpec(
                    RELEASE_IMAGE, builderEnv(SystemRunnerProtocol.IMAGE_BUILDER_ROOTLESS), "1001",
                    new Limits("4g", null, null, null, null))),
            IMAGES);
    assertTrue(refused.orElseThrow().contains("release preparer's"), refused::toString);
    for (SlotType type : SlotType.values()) {
      if (type == SlotType.RELEASE) {
        continue;
      }
      Map<String, String> env = new LinkedHashMap<>(envOf(type));
      env.put(SystemRunnerProtocol.RELEASE_IMAGE_BUILDER, SystemRunnerProtocol.IMAGE_BUILDER_ROOTLESS);
      LeaseSpec spec =
          new LeaseSpec(imageOf(type), env, "1001", new Limits("4g", null, null, null, null));
      LeaseEntry entry = entry(type, spec, key(type));
      SlotPolicy policy = SlotPolicy.of(entry);
      if (!policy.enabled) {
        continue;
      }
      Optional<String> other = policy.refusal(entry, IMAGES);
      assertTrue(
          other.orElseThrow().contains("RELEASE request lease's alone"), type + ": " + other);
      assertFalse(policy.imageBuilder(spec), type.toString());
    }
  }

  // --- the request's git store read-only (qits-3510) ---------------------------------------------

  private static LeaseSpec gitReadOnly(Map<String, String> env) {
    return new LeaseSpec(
        RELEASE_IMAGE, env, "1001", new Limits("4g", null, null, null, null),
        MountPolicy.GIT_READ_ONLY);
  }

  @Test
  void aRequestLeaseWithGitReadOnlyKeepsItsWorkVolumeAndSeesItsGitStoreReadOnlyOverIt() {
    LeaseEntry entry = entry(SlotType.RELEASE, gitReadOnly(Map.of()), RELEASE_KEY);
    assertEquals(SlotPolicy.RELEASE, SlotPolicy.of(entry));
    assertEquals(Optional.empty(), SlotPolicy.RELEASE.refusal(entry, IMAGES));
    assertTrue(SlotPolicy.RELEASE.gitReadOnly(entry));
    assertFalse(
        SlotPolicy.RELEASE.gitReadOnly(entry(SlotType.RELEASE, spec(RELEASE_IMAGE, Map.of(), "1001"),
            RELEASE_KEY)),
        "absent is the policy as it always was");

    String volume = "qits-system-runner-work-rel-qrels-rr-1-1a2b3c4d";
    ContainerSpec c =
        SlotPolicy.RELEASE.containerSpec(
            NAME, entry.spec(), releaseMounts().withWorkKey(RELEASE_KEY), null, LEASES);
    assertEquals(
        List.of(
            new ContainerSpec.VolumeMount(volume, "/workspace"),
            new ContainerSpec.VolumeMount(volume, "/work/" + RELEASE_KEY)),
        c.volumeMounts(),
        "the work volume stays read-write at both paths");
    assertEquals(
        SlotPolicy.RELEASE.containerSpec(
            NAME, spec(RELEASE_IMAGE, Map.of(), "1001"), releaseMounts().withWorkKey(RELEASE_KEY),
            null, LEASES).volumeMounts(),
        c.volumeMounts(),
        "the policy adds views beside the spec, never a mount of it");

    String git = "qits-system-runner-work-rel-qrels-rr-1-git-1a2b3c4d";
    List<VolumeView> views = SlotPolicy.gitViews(git, RELEASE_KEY);
    assertEquals(
        List.of(
            VolumeView.readOnly(git, "/workspace/git"),
            VolumeView.readOnly(git, "/work/" + RELEASE_KEY + "/git")),
        views);
    assertEquals(
        "type=volume,source=" + git + ",target=/workspace/git,readonly",
        views.getFirst().spelling());
    assertThrows(IllegalArgumentException.class, () -> SlotPolicy.gitViews(git, "rel-../x"));
    assertThrows(IllegalArgumentException.class, () -> SlotPolicy.gitViews(git, "ws-1"));
  }

  @Test
  void thePreparerIsRefusedGitReadOnlyItWritesTheStore() {
    Optional<String> refused =
        SlotPolicy.PREPARER.refusal(preparerEntry(gitReadOnly(env())), IMAGES);
    assertTrue(refused.orElseThrow().contains("preparer"), refused::toString);
    assertTrue(refused.orElseThrow().contains("GIT_READ_ONLY"), refused::toString);
    assertFalse(SlotPolicy.PREPARER.gitReadOnly(preparerEntry(gitReadOnly(env()))));
  }

  @Test
  void everyTypeButReleaseIsRefusedGitReadOnly() {
    for (SlotType type : SlotType.values()) {
      if (type == SlotType.RELEASE) {
        continue;
      }
      LeaseSpec spec =
          new LeaseSpec(
              imageOf(type), envOf(type), "1001", new Limits("4g", null, null, null, null),
              MountPolicy.GIT_READ_ONLY);
      LeaseEntry entry = entry(type, spec, key(type));
      SlotPolicy policy = SlotPolicy.of(entry);
      if (!policy.enabled) {
        continue;
      }
      Optional<String> refused = policy.refusal(entry, IMAGES);
      assertTrue(
          refused.orElseThrow().contains("RELEASE request lease's alone"),
          type + ": " + refused);
      assertFalse(policy.gitReadOnly(entry), type.toString());
    }
  }

  @Test
  void theMountsLabelOfAReleaseLeaseGainsTheMountPolicyOnlyWhenItHasOne() {
    TargetVolumes volumes =
        new TargetVolumes(SystemRunnerIdentity.IDENTITY, "1a2b3c4d", ExternalVolumes.NONE);
    String work = "qits-system-runner-work-rel-qrels-rr-1-1a2b3c4d";
    assertEquals(
        volumes.mountsHash(SlotPolicy.RELEASE, work),
        volumes.mountsHash(SlotPolicy.RELEASE, work, null),
        "a lease without one keeps the label it had");
    assertFalse(
        volumes
            .mountsHash(SlotPolicy.RELEASE, work)
            .equals(volumes.mountsHash(SlotPolicy.RELEASE, work, MountPolicy.GIT_READ_ONLY)),
        "one whose policy came is recreated");
    assertEquals(
        "qits-system-runner-work-rel-qrels-rr-1-git-1a2b3c4d", volumes.workGit(RELEASE_KEY));
    assertFalse(
        volumes.isWork(volumes.workGit(RELEASE_KEY)),
        "the git volume is never reported or purged as a work volume of its own");
    assertTrue(volumes.isWork(work));
    assertTrue(volumes.isWork("qits-system-runner-work-ws-git-1a2b3c4d"), "a workspace's is");
  }

  // --- fixtures ----------------------------------------------------------------------------------

  private static Map<String, String> env() {
    Map<String, String> env = new LinkedHashMap<>();
    env.put("QITS_TOKEN", "qits_tok_X");
    env.put("TZ", "UTC");
    return env;
  }

  /** {@link #env()} with the step a RELEASE lease runs. */
  private static Map<String, String> stepEnv() {
    Map<String, String> env = env();
    env.put(SystemRunnerProtocol.RELEASE_STEP, STEP);
    return env;
  }

  /** The environment a lease of {@code type} needs: a RELEASE lease's carries its step. */
  private static Map<String, String> envOf(SlotType type) {
    return type == SlotType.RELEASE ? stepEnv() : env();
  }

  private static LeaseSpec spec(String image, Map<String, String> env, String user) {
    return new LeaseSpec(image, env, user, new Limits("4g", "8g", 512L, "2", 800));
  }

  private static LeaseEntry entry(SlotType type, LeaseSpec spec, String workKey) {
    if (type == SlotType.IMAGE_BUILD) {
      return new LeaseEntry(
          "l1",
          type,
          DesiredState.RUNNING,
          spec,
          "h1",
          workKey,
          null,
          0,
          null,
          null,
          null,
          new ImageBuild("worktrees/fold", ".", "docker", "Dockerfile", null, null, false, null, Map.of()));
    }
    return new LeaseEntry("l1", type, DesiredState.RUNNING, spec, "h1", workKey, null);
  }

  private static String imageOf(SlotType type) {
    return switch (type) {
      case CI -> CI_IMAGE;
      case WORKSPACE -> WS_IMAGE;
      case DESK -> DESK_IMAGE;
      case AGENT -> AGENT_IMAGE;
      case RELEASE, IMAGE_BUILD -> RELEASE_IMAGE;
    };
  }

  private static String key(SlotType type) {
    return switch (type) {
      case CI -> null;
      case WORKSPACE -> "ws-42";
      case DESK -> "desk-7";
      case AGENT -> "agent-9";
      case RELEASE, IMAGE_BUILD -> RELEASE_KEY;
    };
  }

  @Test
  void imageBuildRunsFixedWrapperWithBuildPlaneAndNodeMirrorArgs() {
    SlotPolicy policy = SlotPolicy.of(SlotType.IMAGE_BUILD);
    assertTrue(policy.buildNetwork);
    assertTrue(policy.injectsBuildkitHost);
    assertTrue(policy.workVolume);
    assertTrue(policy.capDropAll);
    assertTrue(policy.noNewPrivileges);
    assertFalse(policy.step);

    ImageBuild build =
        new ImageBuild(
            "worktrees/fold",
            ".",
            "docker",
            "Dockerfile",
            "sbom",
            null,
            false,
            ".sbom",
            Map.of("QITS_DOMAIN", "example.eu"));
    LeaseEntry valid =
        new LeaseEntry(
            "l1",
            SlotType.IMAGE_BUILD,
            DesiredState.RUNNING,
            spec(RELEASE_IMAGE, Map.of(), "build"),
            "h1",
            RELEASE_KEY,
            null,
            0,
            null,
            null,
            null,
            build);
    assertEquals(Optional.empty(), policy.refusal(valid, IMAGES));

    LeaseEntry noBuild =
        new LeaseEntry(
            "l1",
            SlotType.IMAGE_BUILD,
            DesiredState.RUNNING,
            spec(RELEASE_IMAGE, Map.of(), "build"),
            "h1",
            RELEASE_KEY,
            null);
    assertTrue(policy.refusal(noBuild, IMAGES).orElse("").contains("imageBuild"));

    LeaseEntry withStep =
        new LeaseEntry(
            "l1",
            SlotType.IMAGE_BUILD,
            DesiredState.RUNNING,
            spec(RELEASE_IMAGE, stepEnv(), "build"),
            "h1",
            RELEASE_KEY,
            null,
            0,
            null,
            null,
            null,
            build);
    assertTrue(
        policy.refusal(withStep, IMAGES).orElse("").contains(SystemRunnerProtocol.RELEASE_STEP));

    ContainerSpec cs =
        policy.containerSpec(
            NAME,
            valid.spec(),
            ALL_MOUNTS.withWorkKey(RELEASE_KEY),
            BUILD,
            LEASES,
            Map.of(
                "GOPROXY", "http://172.18.0.1:47380/artifacts/registry/artifacts/go/go",
                "QITS_NPM_PROXY_URL", "http://172.18.0.1:47380/artifacts/mirror/npm/npmjs/"),
            Map.of(),
            build);
    assertEquals(BUILD.buildkitHost(), cs.env().get(SlotPolicy.BUILDKIT_HOST));
    assertEquals(List.of("/bin/sh"), cs.entrypoint());
    String script = cs.args().get(1);
    assertTrue(script.contains("buildctl build --frontend dockerfile.v0"));
    assertTrue(script.contains("build-arg:GOPROXY=http://172.18.0.1:47380/artifacts/registry/artifacts/go/go"));
    assertTrue(script.contains("build-arg:QITS_NPM_PROXY_URL=http://172.18.0.1:47380/artifacts/mirror/npm/npmjs/"));
    assertTrue(script.contains("build-arg:QITS_NPM_REPLACE_REGISTRY_HOST=always"));
    assertTrue(script.contains("build-arg:QITS_DOMAIN=example.eu"));
    assertTrue(script.contains("--opt target='sbom'"));
    assertTrue(script.contains("--output 'type=local,dest=.sbom'"));
    assertFalse(script.contains("--secret"));
  }

  private static ImageBuild pushBuild(List<String> tags, String cacheFrom, boolean inline, Map<String, String> args) {
    return new ImageBuild(
        "worktrees/fold", ".", "docker", "Dockerfile", null, "r.example.eu/qits/x:1", true, null,
        args, tags, cacheFrom, inline);
  }

  @Test
  void imageBuildWrapperPushWithoutTagsOrCacheIsUnchanged() {
    String script = SlotPolicy.imageBuildWrapper(pushBuild(List.of(), null, false, Map.of()), Map.of());
    assertTrue(script.contains(" --output 'type=image,name=r.example.eu/qits/x:1,push=true' --metadata-file"));
    assertFalse(script.contains("--import-cache"));
    assertFalse(script.contains("--export-cache"));
  }

  @Test
  void imageBuildWrapperQuotesNameListWhenTagged() {
    String script =
        SlotPolicy.imageBuildWrapper(
            pushBuild(List.of("r.example.eu/qits/x:latest"), null, false, Map.of()), Map.of());
    assertTrue(
        script.contains(
            " --output 'type=image,\"name=r.example.eu/qits/x:1,r.example.eu/qits/x:latest\",push=true'"
                + " --metadata-file"));
  }

  @Test
  void imageBuildWrapperEmitsCacheImportAndInlineExportBeforeMetadata() {
    String script =
        SlotPolicy.imageBuildWrapper(
            pushBuild(List.of(), "r.example.eu/qits/x:latest", true, Map.of()), Map.of());
    assertTrue(
        script.contains(
            " --import-cache 'type=registry,ref=r.example.eu/qits/x:latest' --export-cache 'type=inline'"
                + " --metadata-file"));
  }

  @Test
  void explicitEmptyBuildArgSuppressesNodeArtifactInjection() {
    String script =
        SlotPolicy.imageBuildWrapper(
            pushBuild(List.of(), null, false, Map.of("QITS_MAVEN_CENTRAL_URL", "")),
            Map.of("QITS_MAVEN_CENTRAL_URL", "http://node/central"));
    assertFalse(script.contains("http://node/central"));
    int first = script.indexOf("build-arg:QITS_MAVEN_CENTRAL_URL=");
    assertTrue(first >= 0);
    assertEquals(-1, script.indexOf("build-arg:QITS_MAVEN_CENTRAL_URL=", first + 1));
    assertTrue(script.contains("'build-arg:QITS_MAVEN_CENTRAL_URL='"));
  }
}
