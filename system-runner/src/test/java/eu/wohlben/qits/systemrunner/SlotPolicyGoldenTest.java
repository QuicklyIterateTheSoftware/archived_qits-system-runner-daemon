package eu.wohlben.qits.systemrunner;

import static org.junit.jupiter.api.Assertions.assertEquals;

import eu.wohlben.qits.containers.driver.docker.DockerArgv;
import eu.wohlben.qits.containers.driver.spec.ContainerSpec;
import eu.wohlben.qits.containers.driver.spec.LabelNamespace;
import eu.wohlben.qits.systemrunner.protocol.LeaseSpec;
import eu.wohlben.qits.systemrunner.protocol.Limits;
import eu.wohlben.qits.systemrunner.protocol.SlotType;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The {@code docker create} argv of every WORKSPACE, DESK and AGENT lease shape, compared byte
 * for byte with the recording in {@value #GOLDEN}. Recorded before qits-3377 gave RELEASE leases
 * the node mirror's addresses, so it proves that change left the other types as they were.
 *
 * <p>To record again after a change that is meant to move these argvs, run the test with {@code
 * -Dgolden.record=true} and review the diff of the file.
 */
class SlotPolicyGoldenTest {

  static final String GOLDEN = "src/test/resources/golden/slot-policy-create-argv.txt";

  private static final String NAMESPACE = SystemRunnerIdentity.IDENTITY.driverNamespace();
  private static final String NAME = "qits-system-runner-lease-l1-1a2b3c4d";
  private static final String LEASES = "qits-system-runner-leases-1a2b3c4d";
  private static final String REGISTRY = "registry.qits.example.eu/qits/";
  private static final SlotPolicy.Mounts ALL_MOUNTS =
      new SlotPolicy.Mounts(
          "qits-system-runner-work-x-1a2b3c4d",
          "qits_shared_dot_claude",
          "qits_shared_m2",
          "qits_shared_pnpm",
          "qits-system-runner-node-git-1a2b3c4d");
  private static final SlotPolicy.Build BUILD =
      new SlotPolicy.Build(
          "qits-system-runner-build-1a2b3c4d",
          "tcp://qits-system-runner-buildkitd-1a2b3c4d:1234");

  @Test
  void theAgentTypesCreateExactlyTheRecordedArgv() throws IOException {
    String rendered = render();
    Path golden = Path.of(GOLDEN);
    if (Boolean.getBoolean("golden.record")) {
      Files.createDirectories(golden.getParent());
      Files.writeString(golden, rendered, StandardCharsets.UTF_8);
    }
    assertEquals(Files.readString(golden, StandardCharsets.UTF_8), rendered);
  }

  static final String RELEASE_GOLDEN = "src/test/resources/golden/slot-policy-release-create-argv.txt";

  /**
   * The RELEASE lease's argv per spec environment and node mirror state, recorded deliberately
   * with qits-3377's git base: the artifacts values replace the spec's, {@code QITS_NODE_GIT_URL}
   * is added only while the git routing is written, and a spec's own of either is dropped.
   */
  @Test
  void releaseCreatesExactlyTheRecordedArgv() throws IOException {
    String rendered = renderRelease();
    Path golden = Path.of(RELEASE_GOLDEN);
    if (Boolean.getBoolean("golden.record")) {
      Files.createDirectories(golden.getParent());
      Files.writeString(golden, rendered, StandardCharsets.UTF_8);
    }
    assertEquals(Files.readString(golden, StandardCharsets.UTF_8), rendered);
  }

  static String renderRelease() {
    Map<String, String> artifacts = NodeMirrorPlane.nodeArtifacts("172.30.0.1");
    Map<String, String> git = Map.of(NodeMirrorPlane.NODE_GIT_URL, "http://172.30.0.1:47380/git/");
    Map<String, String> both = new LinkedHashMap<>(artifacts);
    both.putAll(git);
    Map<String, Map<String, String>> envs = new LinkedHashMap<>();
    Map<String, String> plain = plain();
    plain.put("QITS_RELEASE_STEP", "echo step");
    envs.put("plain", plain);
    Map<String, String> platform = platform();
    platform.put("QITS_RELEASE_STEP", "echo step");
    envs.put("platform-addresses", platform);
    Map<String, String> forged = new LinkedHashMap<>(platform);
    forged.put("QITS_NODE_GOPROXY", "http://10.0.0.9:47380/artifacts/registry/evil,off");
    forged.put(NodeMirrorPlane.NODE_GIT_URL, "http://10.0.0.9:47380/git/");
    envs.put("forged-node-values", forged);
    Map<String, Map<String, String>> mirrors = new LinkedHashMap<>();
    mirrors.put("mirror-off", Map.of());
    mirrors.put("mirror-artifacts", artifacts);
    mirrors.put("mirror-git", git);
    mirrors.put("mirror-artifacts-and-git", both);
    SlotPolicy policy = SlotPolicy.RELEASE;
    StringBuilder out = new StringBuilder();
    for (Map.Entry<String, Map<String, String>> env : envs.entrySet()) {
      for (Map.Entry<String, Map<String, String>> mirror : mirrors.entrySet()) {
        LeaseSpec spec =
            new LeaseSpec(
                REGISTRY + "build-images/ci-slot:1",
                env.getValue(),
                "1001",
                new Limits("4g", "8g", 512L, "2", 800));
        ContainerSpec container =
            policy.containerSpec(NAME, spec, ALL_MOUNTS, null, LEASES, mirror.getValue());
        List<String> argv =
            DockerArgv.create(
                "docker",
                new LabelNamespace(NAMESPACE),
                NAME,
                container,
                Map.of(NAMESPACE + "spec-hash", "h1"),
                policy.lifecycle());
        out.append("# RELEASE ")
            .append(env.getKey())
            .append(' ')
            .append(mirror.getKey())
            .append('\n');
        argv.forEach(arg -> out.append(arg).append('\n'));
        out.append("# networks ").append(policy.networks(null, LEASES)).append("\n\n");
      }
    }
    return out.toString();
  }

  /** One block per type, spec environment and node mirror state. */
  static String render() {
    Map<String, String> node = NodeMirrorPlane.nodeArtifacts("172.30.0.1");
    Map<String, Map<String, String>> envs = new LinkedHashMap<>();
    envs.put("plain", plain());
    envs.put("platform-addresses", platform());
    Map<String, String> forged = platform();
    forged.put("QITS_NODE_GOPROXY", "http://10.0.0.9:47380/artifacts/registry/evil,off");
    envs.put("forged-node-goproxy", forged);
    Map<String, Map<String, String>> mirrors = new LinkedHashMap<>();
    mirrors.put("mirror-off", Map.of());
    mirrors.put("mirror-on", node);
    StringBuilder out = new StringBuilder();
    for (SlotType type :
        List.of(SlotType.WORKSPACE, SlotType.DESK, SlotType.AGENT)) {
      SlotPolicy policy = SlotPolicy.of(type);
      for (Map.Entry<String, Map<String, String>> env : envs.entrySet()) {
        for (Map.Entry<String, Map<String, String>> mirror : mirrors.entrySet()) {
          LeaseSpec spec =
              new LeaseSpec(
                  REGISTRY + type.name().toLowerCase() + ":1",
                  env.getValue(),
                  "1001",
                  new Limits("4g", "8g", 512L, "2", 800));
          ContainerSpec container =
              policy.containerSpec(NAME, spec, ALL_MOUNTS, BUILD, LEASES, mirror.getValue());
          List<String> argv =
              DockerArgv.create(
                  "docker",
                  new LabelNamespace(NAMESPACE),
                  NAME,
                  container,
                  Map.of(NAMESPACE + "spec-hash", "h1"),
                  policy.lifecycle());
          out.append("# ")
              .append(type)
              .append(' ')
              .append(env.getKey())
              .append(' ')
              .append(mirror.getKey())
              .append('\n');
          argv.forEach(arg -> out.append(arg).append('\n'));
          out.append("# networks ").append(policy.networks(BUILD, LEASES)).append("\n\n");
        }
      }
    }
    return out.toString();
  }

  private static Map<String, String> plain() {
    Map<String, String> env = new LinkedHashMap<>();
    env.put("QITS_TOKEN", "qits_tok_X");
    env.put("TZ", "UTC");
    return env;
  }

  private static Map<String, String> platform() {
    Map<String, String> env = plain();
    env.put("QITS_MAVEN_REPOSITORY_URL", "https://registry.qits.example.eu/artifacts/maven/maven");
    env.put("QITS_MAVEN_CENTRAL_URL", "https://registry.qits.example.eu/artifacts/maven/central");
    env.put("QITS_NPM_REGISTRY_URL", "https://registry.qits.example.eu/artifacts/npm/npm/");
    env.put("QITS_NPM_PROXY_URL", "https://registry.qits.example.eu/artifacts/npm/npmjs/");
    env.put(
        "GOPROXY",
        "https://registry.qits.example.eu/artifacts/go/go,"
            + "https://registry.qits.example.eu/artifacts/go/golang,off");
    env.put("GONOSUMDB", "qits.example.eu");
    return env;
  }
}
