package eu.wohlben.qits.systemrunner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.containers.driver.spec.ContainerSpec;
import eu.wohlben.qits.runner.toolkit.DockerCommand;
import eu.wohlben.qits.runner.toolkit.RunnerDocker;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link PlatformDns} against a scripted {@link DockerCommand} (qits-3261): on the platform host a
 * lease gets qits-dns's VIP first and the runner's upstreams after, less loopback and less
 * {@code qits-private}'s subnets; any miss there is a refusal with the reason, never the spec
 * unchanged; off the platform host the spec is unchanged and nothing past the network is asked.
 */
class PlatformDnsTest {

  private static final Duration DEADLINE = Duration.ofSeconds(7);
  private static final String NET_ID = "0a1b2c3d4e5f";
  private static final String SERVICE = "svc9dns";
  private static final String LEASE = "qits-system-runner-lease-l1-r1";

  private static final String NETWORK_INSPECT =
      "docker network inspect --format {{.Id}} qits-private";
  private static final String SUBNETS_INSPECT =
      "docker network inspect --format {{range .IPAM.Config}}";
  private static final String SERVICE_LS =
      "docker service ls -q --filter label=qits.platform.deployments.app-name=qits-dns";
  private static final String SERVICE_INSPECT = "docker service inspect --format ";

  /** What the fake answers per argv prefix, and every argv it was asked, with its deadline. */
  private final Map<String, RunnerDocker.Result> answers = new LinkedHashMap<>();

  private final List<List<String>> calls = new ArrayList<>();
  private final List<Duration> deadlines = new ArrayList<>();

  @TempDir Path dir;
  private Path resolvConf;
  private PlatformDns dns;

  @BeforeEach
  void setUp() throws Exception {
    resolvConf = dir.resolve("resolv.conf");
    // The platform host's runner as it runs today: on qits-private, created with the overlay
    // edge's VIP first, so docker's ExtServers line still names it.
    Files.writeString(
        resolvConf,
        "nameserver 127.0.0.11\n"
            + "options ndots:0\n"
            + "# ExtServers: [10.231.2.106 185.12.64.1]\n"
            + "# Overrides: [nameservers]\n");
    dns =
        new PlatformDns(
            DockerCommand.of(
                "docker",
                DEADLINE,
                (argv, deadline) -> {
                  calls.add(argv);
                  deadlines.add(deadline);
                  for (Map.Entry<String, RunnerDocker.Result> a : answers.entrySet()) {
                    if (String.join(" ", argv).startsWith(a.getKey())) {
                      return a.getValue();
                    }
                  }
                  return new RunnerDocker.Result(
                      1, "", "Error response from daemon: network qits-private not found", false,
                      false);
                }),
            resolvConf);
  }

  private void answer(String argvPrefix, String stdout) {
    answers.put(argvPrefix, new RunnerDocker.Result(0, stdout, "", false, false));
  }

  /** The platform host: the overlay and its subnet, one qits-dns service, its VIP on the overlay. */
  private void platformHost() {
    answer(NETWORK_INSPECT, NET_ID + "\n");
    answer(SUBNETS_INSPECT, "10.231.0.0/20 \n");
    answer(SERVICE_LS, SERVICE + "\n");
    answer(SERVICE_INSPECT, "ingress00 10.0.0.7/24\n" + NET_ID + " 10.231.0.110/20\n");
  }

  private static ContainerSpec spec() {
    return ContainerSpec.builder("registry.example:5000/qits/workspace:1")
        .name(LEASE)
        .network("bridge")
        .user("1000")
        .env("QITS_TOKEN", "qits_tok_LEASE")
        .mount("qits-system-runner-work-ws-42-r1", "/workspace")
        .build();
  }

  // ---- the platform host ------------------------------------------------------------------------

  @Test
  void onThePlatformHostTheLeaseJoinsQitsPrivateWithQitsDnsFirstAndNoEdge() {
    platformHost();
    ContainerSpec spec = spec();

    PlatformDns.Applied applied = dns.apply(spec, LEASE);

    assertFalse(applied.refused(), applied::refusal);
    ContainerSpec resolved = applied.spec();
    assertEquals(List.of("qits-private"), resolved.extraNetworks());
    assertEquals(
        List.of("10.231.0.110", "185.12.64.1"),
        resolved.dns(),
        "qits-dns, then the public upstream; the old edge VIP in ExtServers is dropped");
    assertEquals(
        spec,
        PlatformDns.with(resolved, List.of(), List.of()),
        "every other component copied as it was");
    assertEquals(
        List.of(
            List.of("docker", "network", "inspect", "--format", "{{.Id}}", "qits-private"),
            List.of(
                "docker",
                "service",
                "ls",
                "-q",
                "--filter",
                "label=qits.platform.deployments.app-name=qits-dns"),
            List.of(
                "docker",
                "service",
                "inspect",
                "--format",
                "{{range .Endpoint.VirtualIPs}}{{.NetworkID}} {{.Addr}}{{\"\\n\"}}{{end}}",
                SERVICE),
            List.of(
                "docker",
                "network",
                "inspect",
                "--format",
                "{{range .IPAM.Config}}{{.Subnet}} {{end}}",
                "qits-private")),
        calls,
        "only qits-dns is asked after: no edge application");
    assertEquals(List.of(DEADLINE, DEADLINE, DEADLINE, DEADLINE), deadlines);
  }

  @Test
  void theChoiceIsTheVipApplyPutsFirst() {
    platformHost();

    PlatformDns.Lookup choice = dns.choice();

    assertTrue(choice.found());
    assertEquals("10.231.0.110", choice.vip());
    assertEquals(choice.vip(), dns.apply(spec(), LEASE).spec().dns().getFirst());
    assertEquals(List.of("10.231.0.110", "185.12.64.1"), dns.successorResolvers().dns());
  }

  @Test
  void aSpecAlreadyOnQitsPrivateIsNotJoinedToItTwice() {
    platformHost();
    ContainerSpec primary =
        ContainerSpec.builder("registry.example:5000/qits/workspace:1")
            .network("qits-private")
            .build();
    ContainerSpec listed =
        ContainerSpec.builder("registry.example:5000/qits/workspace:1")
            .network("bridge")
            .extraNetwork("qits-private")
            .build();

    assertEquals(List.of(), dns.apply(primary, LEASE).spec().extraNetworks());
    assertEquals(List.of("qits-private"), dns.apply(listed, LEASE).spec().extraNetworks());
  }

  @Test
  void aSubnetInspectThatFailsDropsNothingButTheVip() throws Exception {
    platformHost();
    answers.put(
        SUBNETS_INSPECT, new RunnerDocker.Result(1, "", "Error: no answer", false, false));
    Files.writeString(resolvConf, "nameserver 10.231.0.110\nnameserver 192.168.188.1\n");

    assertEquals(List.of("10.231.0.110", "192.168.188.1"), dns.apply(spec(), LEASE).spec().dns());
  }

  // ---- the platform host without qits-dns: refused, never a fallback ---------------------------

  /** The refusal, asserting nothing of the spec was changed and the reason names the overlay. */
  private String refused(String expectedPart) {
    ContainerSpec spec = spec();
    PlatformDns.Applied applied = dns.apply(spec, LEASE);
    assertTrue(applied.refused(), "refused");
    assertSame(spec, applied.spec());
    assertTrue(applied.refusal().contains("this node has the qits-private network"), applied::refusal);
    assertTrue(applied.refusal().contains(expectedPart), applied::refusal);
    PlatformDns.Lookup choice = dns.choice();
    assertTrue(choice.overlay() && !choice.found(), "no choice, and the overlay said");
    return applied.refusal();
  }

  @Test
  void noQitsDnsServiceIsRefusedEvenWhereAnEdgeRuns() {
    platformHost();
    answer(SERVICE_LS, "");
    // An edge still deployed is never asked: the walk names one application.
    answer(
        "docker service ls -q --filter label=qits.platform.deployments.app-name=qits-edge-overlay",
        "svc8edge\n");

    refused("found 0");
    assertTrue(
        calls.stream().noneMatch(c -> String.join(" ", c).contains("qits-edge")), calls::toString);
  }

  @Test
  void twoQitsDnsServicesAreRefused() {
    platformHost();
    answer(SERVICE_LS, SERVICE + "\nsvc2other\n");

    refused("found 2");
  }

  @Test
  void noSingleVipOnTheOverlayIsRefused() {
    platformHost();
    answer(SERVICE_INSPECT, "ingress00 10.0.0.7/24\n");
    refused("no single virtual IP on qits-private");
    answer(SERVICE_INSPECT, NET_ID + " 10.231.0.110/20\n" + NET_ID + " 10.231.0.111/20\n");
    refused("no single virtual IP");
    answer(SERVICE_INSPECT, NET_ID + " dns/20\n");
    refused("no single virtual IP");
  }

  @Test
  void noUpstreamBesidesLoopbackAndTheOverlayIsRefusedRatherThanAVipOnlyList() throws Exception {
    platformHost();
    Files.writeString(resolvConf, "nameserver 127.0.0.53\nnameserver ::1\n");
    refused("names no upstream resolver");
    Files.writeString(resolvConf, "# ExtServers: [10.231.2.106 10.231.0.110]\n");
    refused("names no upstream resolver");
    Files.delete(resolvConf);
    refused("names no upstream resolver");
  }

  @Test
  void dockerFailingOrTimingOutAtAnyQuestionOnTheOverlayIsRefused() {
    RunnerDocker.Result timedOut =
        new RunnerDocker.Result(-1, "", "did not answer within 7s", true, false);
    RunnerDocker.Result failed =
        new RunnerDocker.Result(
            1, "", "Error response from daemon: This node is not a swarm manager", false, false);

    answers.put(NETWORK_INSPECT, timedOut);
    refused("docker could not say whether qits-private exists");
    answers.put(
        NETWORK_INSPECT,
        new RunnerDocker.Result(
            1, "", "Error response from daemon: rpc error: code = Unavailable", false, false));
    refused("docker could not say whether qits-private exists");

    platformHost();
    answers.put(SERVICE_LS, failed);
    refused("not a swarm manager");
    answers.put(SERVICE_LS, timedOut);
    refused("docker service ls answered");

    platformHost();
    answers.put(SERVICE_INSPECT, failed);
    refused("docker service inspect " + SERVICE);
  }

  @Test
  void aDockerCommandThatThrowsIsRefused() {
    PlatformDns throwing =
        new PlatformDns(
            DockerCommand.of(
                "docker",
                DEADLINE,
                (argv, deadline) -> {
                  throw new IllegalStateException("no docker here");
                }),
            resolvConf);

    PlatformDns.Applied applied = throwing.apply(spec(), LEASE);

    assertTrue(applied.refused());
    assertTrue(applied.refusal().contains("no docker here"), applied::refusal);
    assertFalse(throwing.successorResolvers().found());
    assertTrue(throwing.successorResolvers().overlay(), "a node that cannot tell is refused");
  }

  // ---- off the platform host --------------------------------------------------------------------

  @Test
  void withoutTheNetworkTheSpecIsUnchangedNothingElseIsAskedAndTheTunnelDecides() {
    ContainerSpec spec = spec();

    PlatformDns.Applied applied = dns.apply(spec, LEASE);

    assertFalse(applied.refused());
    assertSame(spec, applied.spec());
    assertEquals(1, calls.size(), calls::toString);
    PlatformDns.Lookup choice = dns.choice();
    assertFalse(choice.overlay());
    assertFalse(choice.found());
    assertNull(choice.why());
  }

  @Test
  void aNetworkInspectThatAnswersNoIdIsNoNetwork() {
    ContainerSpec spec = spec();
    answer(NETWORK_INSPECT, "");
    assertSame(spec, dns.apply(spec, LEASE).spec());
    answer(NETWORK_INSPECT, "Not An Id!\n");
    assertFalse(dns.apply(spec, LEASE).refused());
    assertEquals(2, calls.size(), calls::toString);
  }

  // ---- the resolv.conf and the overlay's subnets ------------------------------------------------

  @Test
  void theExtServersLineWinsOverTheNameserversWithHostFormsUnwrapped() {
    assertEquals(
        List.of("192.168.188.1", "1.1.1.1", "2606:4700:4700::1111"),
        PlatformDns.upstreams(
            """
            # Generated by Docker Engine.
            nameserver 127.0.0.11
            options ndots:0

            # Based on host file: '/etc/resolv.conf' (internal resolver)
            # ExtServers: [host(192.168.188.1) 1.1.1.1 host(127.0.0.53) 2606:4700:4700::1111]
            # ExtServers: [9.9.9.9]
            # Overrides: []
            """));
  }

  @Test
  void withoutAnExtServersLineTheNameserversAreTheUpstreamsInOrder() {
    assertEquals(
        List.of("192.168.188.1", "8.8.8.8", "2001:4860:4860::8888"),
        PlatformDns.upstreams(
            """
            nameserver 192.168.188.1
            nameserver 127.0.0.53
            nameserver ::1
            nameserver 8.8.8.8 # a trailing comment
            nameserver 192.168.188.1
            nameserver resolver.example
            nameserver 2001:4860:4860::8888
            search fritz.box
            """));
  }

  @Test
  void anAddressInsideTheOverlaySubnetIsNoUpstream() throws Exception {
    Files.writeString(
        resolvConf, "# ExtServers: [10.231.2.106 185.12.64.1 2a01:4ff:ff00::add:1 10.232.0.1]\n");

    assertEquals(
        List.of("185.12.64.1", "2a01:4ff:ff00::add:1", "10.232.0.1"),
        PlatformDns.upstreamsBesides(resolvConf, "10.231.0.110", List.of("10.231.0.0/20")));
    assertEquals(
        List.of("10.231.2.106", "185.12.64.1", "2a01:4ff:ff00::add:1", "10.232.0.1"),
        PlatformDns.upstreamsBesides(resolvConf, "10.231.0.110", List.of("not a subnet")),
        "a subnet that does not parse drops nothing");
  }

  @Test
  void insideIsAnIpv4CidrTest() {
    assertTrue(PlatformDns.inside("10.231.2.106", "10.231.0.0/20"));
    assertFalse(PlatformDns.inside("10.231.16.1", "10.231.0.0/20"));
    assertFalse(PlatformDns.inside("2a01::1", "10.231.0.0/20"));
    assertFalse(PlatformDns.inside("10.231.2.106", "10.231.0.0"));
  }

  @Test
  void theVipIsTheOneLineOnTheOverlayWithItsPrefixStripped() {
    assertEquals(
        Optional.of("10.231.0.110"),
        PlatformDns.vipOn("ingress00 10.0.0.7/24\n" + NET_ID + " 10.231.0.110/20\n", NET_ID));
    assertEquals(Optional.of("10.231.0.110"), PlatformDns.vipOn(NET_ID + " 10.231.0.110\n", NET_ID));
    assertEquals(Optional.empty(), PlatformDns.vipOn("", NET_ID));
    assertEquals(Optional.empty(), PlatformDns.vipOn("ingress00 10.0.0.7/24\n", NET_ID));
  }

  @Test
  void theResolversAndNetworksAreReplacedAndAKvmLeasesDeviceAndGroupKept() {
    ContainerSpec kvm =
        ContainerSpec.builder("img:1").device("/dev/kvm").groupAdd("994").build();
    ContainerSpec resolved = PlatformDns.with(kvm, List.of("10.0.0.2"), List.of("qits-private"));
    assertEquals(List.of("/dev/kvm"), resolved.devices(), "qits-4172");
    assertEquals(List.of("994"), resolved.groupAdd());
    assertEquals(List.of("10.0.0.2"), resolved.dns());
    assertEquals(List.of("qits-private"), resolved.extraNetworks());
  }
}
