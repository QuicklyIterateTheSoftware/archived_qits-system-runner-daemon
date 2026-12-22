package eu.wohlben.qits.systemrunner;

import eu.wohlben.qits.containers.driver.docker.SwarmArgv;
import eu.wohlben.qits.containers.driver.spec.ContainerSpec;
import eu.wohlben.qits.containers.driver.spec.ContainersIdentifiers;
import eu.wohlben.qits.runner.toolkit.DockerCommand;
import eu.wohlben.qits.runner.toolkit.RunnerDocker;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;
import org.jboss.logging.Logger;

/**
 * <b>Leases on the platform host resolve through qits-dns</b> (qits-3261; before it the private
 * edges, qits-2062 and qits-2304). Where the node's docker daemon has the {@code qits-private}
 * overlay, a lease joins it and gets qits-dns's virtual IP as its first {@code --dns}, then the
 * runner's own upstreams for public names. qits-dns answers REFUSED for a name outside the
 * platform, so the upstreams must follow it. This is the list qits-deployments hands every private
 * service, and the list qits-bootstrap's {@code PrivateEdgeResolvers} starts the platform host's
 * first runner with. No edge is in it.
 *
 * <p>Asked of the runner's own docker daemon at each create, read-only and under its deadline:
 *
 * <ol>
 *   <li>{@code docker network inspect --format {{.Id}} qits-private}: the overlay's id. A daemon
 *       that answers without it is a node off the platform host; there {@link NodeTunnel} decides
 *       and this class changes nothing;
 *   <li>{@code docker service ls -q --filter label=qits.platform.deployments.app-name=qits-dns}:
 *       exactly one swarm service. The label is the one qits-deployments puts on every service it
 *       deploys, so no service name is needed;
 *   <li>{@code docker service inspect --format} over {@code .Endpoint.VirtualIPs}: the one line on
 *       the overlay's id is the VIP, without its {@code /prefix};
 *   <li>the upstreams from the runner's own {@code /etc/resolv.conf} ({@link #upstreams}), without
 *       loopback, the VIP and every address inside {@code qits-private}'s own subnets ({@code
 *       docker network inspect} over {@code .IPAM.Config}). An address there is a former resolver
 *       VIP: docker's {@code # ExtServers:} line never ages one out (qits-2588), and the runner on
 *       the platform host still lists the overlay edge's.
 * </ol>
 *
 * <p><b>Refused, never a fallback.</b> When the node has the overlay and any step misses (no
 * qits-dns service, two of them, no VIP on the overlay, no upstream, docker failing or timing out)
 * there is no list, and {@link #apply} says why. The lease is not created: such a lease would
 * resolve platform names to addresses it cannot reach. A {@code network inspect} that fails
 * with anything but "not found" counts as the overlay: the node cannot tell, and a guess would be
 * the same silent miss. Logged at ERROR, once per change of reason.
 *
 * <p>The result is applied just before the create and is <b>not hashed</b>: a running lease is not
 * recreated when this class or qits-dns's VIP changes. It is <b>reported per lease</b> instead
 * (qits-2091): {@link #choice} answers the same lookup, {@link NodeResolvers} asks it from the
 * periodic look, and a lease whose first resolver is not qits-dns's VIP is reported {@code
 * resolversStale}. Its owner refreshes it when the lease is idle, by raising its {@code
 * LeaseEntry.generation}.
 *
 * <p>Neither the environment nor anything else of the spec is logged: it carries the lease's
 * token. Never throws.
 */
final class PlatformDns {

  private static final Logger LOG = Logger.getLogger(PlatformDns.class);

  /** The overlay qits-dns serves on, which qits-deployments creates. */
  static final String NETWORK = "qits-private";

  /** The application whose VIP is the first resolver. */
  static final String APPLICATION = "qits-dns";

  /** qits-deployments' {@code DeploymentDriver.APP_NAME_LABEL}: the application's name. */
  static final String APP_NAME_LABEL = "qits.platform.deployments.app-name";

  /** Where the runner's own resolvers are read from. */
  static final Path RESOLV_CONF = Path.of("/etc/resolv.conf");

  /** The comment line docker writes into a container's resolv.conf naming its upstream servers. */
  static final String EXT_SERVERS = "# ExtServers:";

  /** The service inspect's template: one {@code <NetworkID> <Addr>} line per virtual IP. */
  static final String VIPS_FORMAT =
      "{{range .Endpoint.VirtualIPs}}{{.NetworkID}} {{.Addr}}{{\"\\n\"}}{{end}}";

  /** The network inspect's template for the overlay's subnets, space-separated. */
  static final String SUBNETS_FORMAT = "{{range .IPAM.Config}}{{.Subnet}} {{end}}";

  /** A docker object id as {@code network inspect} and {@code service ls -q} print one. */
  private static final Pattern DOCKER_ID = Pattern.compile("[0-9a-z]{1,128}");

  /** The {@code host(x)} spelling docker uses for a server reached from the host's namespace. */
  private static final Pattern HOST_FORM = Pattern.compile("host\\((.*)\\)");

  /** Docker's words for a network that is not there; any other failure does not say so. */
  private static final Pattern NOT_FOUND =
      Pattern.compile("not found|no such network", Pattern.CASE_INSENSITIVE);

  private final DockerCommand docker;
  private final Path resolvConf;

  /** The last refusal logged at ERROR; a repeat goes to DEBUG. */
  private volatile String lastRefusal;

  PlatformDns(DockerCommand docker) {
    this(docker, RESOLV_CONF);
  }

  /** With where the resolv.conf is read from: another path for the suite only. */
  PlatformDns(DockerCommand docker, Path resolvConf) {
    this.docker = docker;
    this.resolvConf = resolvConf;
  }

  /**
   * One lookup: qits-dns's VIP and the upstreams after it, or why not. {@code overlay} is whether
   * the node has {@code qits-private}, or could not say; only without it may a lease go on.
   */
  record Lookup(String vip, List<String> upstreams, boolean overlay, String why) {

    static Lookup offOverlay() {
      return new Lookup(null, List.of(), false, null);
    }

    static Lookup miss(String why) {
      return new Lookup(null, List.of(), true, why);
    }

    boolean found() {
      return vip != null;
    }

    /** The VIP, then the upstreams: one {@code --dns} each. Empty when not found. */
    List<String> dns() {
      if (!found()) {
        return List.of();
      }
      List<String> dns = new ArrayList<>();
      dns.add(vip);
      dns.addAll(upstreams);
      return List.copyOf(dns);
    }
  }

  /**
   * What a create gets: the spec to run, or the reason it must not run. A spec unchanged means the
   * node is off the platform host.
   */
  record Applied(ContainerSpec spec, String refusal) {

    boolean refused() {
      return refusal != null;
    }
  }

  /**
   * {@code spec} on {@code qits-private} with qits-dns's VIP first among its resolvers; {@code
   * spec} itself off the platform host; a refusal on the platform host when the list cannot be
   * made. Never throws.
   */
  Applied apply(ContainerSpec spec, String containerName) {
    Lookup lookup = lookupSafely();
    if (!lookup.overlay()) {
      LOG.debugf(
          "system-runner leaves %s's resolvers to the node tunnel: this node has no %s network",
          containerName, NETWORK);
      return new Applied(spec, null);
    }
    if (!lookup.found()) {
      return new Applied(spec, refuse(containerName, lookup.why()));
    }
    List<String> extraNetworks = new ArrayList<>(spec.extraNetworks());
    if (!NETWORK.equals(spec.network()) && !extraNetworks.contains(NETWORK)) {
      extraNetworks.add(NETWORK);
    }
    ContainerSpec resolved;
    try {
      resolved = with(spec, lookup.dns(), extraNetworks);
    } catch (IllegalArgumentException e) {
      return new Applied(spec, refuse(containerName, e.getMessage()));
    }
    lastRefusal = null;
    LOG.debugf(
        "system-runner puts %s on %s: resolvers %s", containerName, NETWORK, lookup.dns());
    return new Applied(resolved, null);
  }

  /**
   * The node's answer for the periodic look (qits-2091), logged at DEBUG only: the lookup {@link
   * #apply} acts on. Never throws.
   */
  Lookup choice() {
    Lookup lookup = lookupSafely();
    if (lookup.overlay() && !lookup.found()) {
      LOG.debugf("system-runner's node has no qits-dns resolver list: %s", lookup.why());
    }
    return lookup;
  }

  /**
   * The resolvers this runner's successor is started with on {@code qits-private} (qits-2775): the
   * list {@link #apply} gives a lease. Empty off the platform host; empty with an ERROR when the
   * node has the overlay and the list cannot be made. Never throws.
   */
  Lookup successorResolvers() {
    Lookup lookup = lookupSafely();
    if (lookup.overlay() && !lookup.found()) {
      LOG.errorf(
          "system-runner cannot give its successor qits-dns as resolver: %s. It starts it without"
              + " resolvers of its own; if that successor cannot reach its server, the rollover"
              + " times out and this runner stays",
          lookup.why());
    }
    return lookup;
  }

  private String refuse(String containerName, String why) {
    String reason =
        "this node has the "
            + NETWORK
            + " network, but no resolver list with "
            + APPLICATION
            + " first can be made: "
            + why;
    if (!reason.equals(lastRefusal)) {
      LOG.errorf("system-runner refuses to create %s: %s", containerName, reason);
      lastRefusal = reason;
    } else {
      LOG.debugf("system-runner refuses to create %s: %s", containerName, reason);
    }
    return reason;
  }

  private Lookup lookupSafely() {
    try {
      return lookup();
    } catch (RuntimeException e) {
      return Lookup.miss("the lookup failed: " + e.getMessage());
    }
  }

  /** The class javadoc's steps, read-only; a step that fails says why. */
  private Lookup lookup() {
    RunnerDocker.Result network =
        docker.run(SwarmArgv.networkInspect(docker.binary(), NETWORK, "{{.Id}}"));
    if (!network.ok() && (network.timedOut() || !NOT_FOUND.matcher(network.detail()).find())) {
      return Lookup.miss(
          "docker could not say whether " + NETWORK + " exists: " + brief(network));
    }
    String networkId = network.ok() ? lastLine(network.stdout()) : "";
    if (!DOCKER_ID.matcher(networkId).matches()) {
      return Lookup.offOverlay();
    }

    RunnerDocker.Result listed =
        docker.run(
            SwarmArgv.serviceLsQuiet(
                docker.binary(), List.of(SwarmArgv.labelFilter(APP_NAME_LABEL, APPLICATION))));
    if (!listed.ok()) {
      return Lookup.miss("docker service ls answered " + brief(listed));
    }
    List<String> services = lines(listed.stdout());
    if (services.size() != 1 || !DOCKER_ID.matcher(services.getFirst()).matches()) {
      return Lookup.miss(
          "expected exactly one swarm service labelled "
              + APP_NAME_LABEL
              + "="
              + APPLICATION
              + ", found "
              + services.size());
    }

    String service = services.getFirst();
    RunnerDocker.Result inspected =
        docker.run(SwarmArgv.serviceInspect(docker.binary(), service, VIPS_FORMAT));
    if (!inspected.ok()) {
      return Lookup.miss("docker service inspect " + service + " answered " + brief(inspected));
    }
    Optional<String> vip = vipOn(inspected.stdout(), networkId);
    if (vip.isEmpty()) {
      return Lookup.miss(
          "the "
              + APPLICATION
              + " service "
              + service
              + " has no single virtual IP on "
              + NETWORK
              + " ("
              + networkId
              + ")");
    }

    List<String> upstreams = upstreamsBesides(resolvConf, vip.get(), subnets());
    if (upstreams.isEmpty()) {
      return Lookup.miss(
          resolvConf
              + " names no upstream resolver besides loopback and "
              + NETWORK
              + "'s own subnet, and a list holding only "
              + APPLICATION
              + "'s VIP would answer every public name REFUSED");
    }
    return new Lookup(vip.get(), upstreams, true, null);
  }

  /** {@code qits-private}'s subnets; none when the inspect fails, which then drops nothing. */
  private List<String> subnets() {
    RunnerDocker.Result inspected =
        docker.run(SwarmArgv.networkInspect(docker.binary(), NETWORK, SUBNETS_FORMAT));
    if (!inspected.ok()) {
      return List.of();
    }
    List<String> subnets = new ArrayList<>();
    for (String line : lines(inspected.stdout())) {
      for (String subnet : line.split("\\s+")) {
        if (!subnet.isBlank()) {
          subnets.add(subnet);
        }
      }
    }
    return subnets;
  }

  /**
   * The {@code Addr} of the one line whose {@code NetworkID} is the overlay's, without its prefix;
   * empty when no line or more than one names it, or the address is not a literal.
   */
  static Optional<String> vipOn(String vipLines, String networkId) {
    List<String> found = new ArrayList<>();
    for (String line : lines(vipLines)) {
      String[] fields = line.split("\\s+");
      if (fields.length == 2 && fields[0].equals(networkId)) {
        int slash = fields[1].indexOf('/');
        found.add(slash < 0 ? fields[1] : fields[1].substring(0, slash));
      }
    }
    return found.size() == 1 ? dnsServer(found.getFirst()) : Optional.empty();
  }

  /**
   * The runner's upstream resolvers as {@link #upstreams} reads them from {@code resolvConf},
   * without {@code first} (the address the caller puts ahead of them); empty when the file cannot
   * be read. Shared with {@link NodeTunnel}, whose first resolver is the node tunnel's.
   */
  static List<String> upstreamsBesides(Path resolvConf, String first) {
    return upstreamsBesides(resolvConf, first, List.of());
  }

  /** The same, also without every IPv4 address inside one of {@code subnets}. */
  static List<String> upstreamsBesides(Path resolvConf, String first, List<String> subnets) {
    String text;
    try {
      text = Files.readString(resolvConf, StandardCharsets.UTF_8);
    } catch (Exception e) {
      LOG.debugf("system-runner could not read %s: %s", resolvConf, e.getMessage());
      return List.of();
    }
    return upstreams(text).stream()
        .filter(s -> !s.equals(first))
        .filter(s -> subnets.stream().noneMatch(subnet -> inside(s, subnet)))
        .toList();
  }

  /**
   * Whether an IPv4 literal lies inside an IPv4 CIDR. An IPv6 address, or a subnet that does not
   * parse, is never inside, so a bad subnet drops nothing.
   */
  static boolean inside(String address, String cidr) {
    long[] network = NodeTunnelFile.Ipv4.prefix(cidr);
    long value = NodeTunnelFile.Ipv4.address(address);
    return network != null && value >= 0 && NodeTunnelFile.Ipv4.contains(network, value);
  }

  /**
   * The servers of the first {@code # ExtServers: [a b host(c)]} line ({@code host(x)} is {@code
   * x}) when there is one, else every {@code nameserver} line's, in order. Loopback and anything
   * that is not an address literal are skipped, repeats kept once. On a user-defined network the
   * {@code nameserver} is docker's embedded {@code 127.0.0.11} and the comment holds the real
   * upstreams; on {@code bridge} there is no comment and the nameservers are the host's.
   */
  static List<String> upstreams(String resolvConfText) {
    List<String> lines = resolvConfText.lines().map(String::strip).toList();
    List<String> candidates = new ArrayList<>();
    Optional<String> ext = lines.stream().filter(l -> l.startsWith(EXT_SERVERS)).findFirst();
    if (ext.isPresent()) {
      String rest = ext.get().substring(EXT_SERVERS.length()).strip();
      if (rest.startsWith("[")) {
        rest = rest.substring(1);
      }
      int close = rest.lastIndexOf(']');
      if (close >= 0) {
        rest = rest.substring(0, close);
      }
      for (String token : rest.strip().split("\\s+")) {
        var host = HOST_FORM.matcher(token);
        candidates.add(host.matches() ? host.group(1) : token);
      }
    } else {
      for (String line : lines) {
        String[] fields = line.split("\\s+");
        if (fields.length >= 2 && fields[0].equals("nameserver")) {
          candidates.add(fields[1]);
        }
      }
    }
    List<String> servers = new ArrayList<>();
    for (String candidate : candidates) {
      dnsServer(candidate)
          .filter(s -> !loopback(s) && !servers.contains(s))
          .ifPresent(servers::add);
    }
    return List.copyOf(servers);
  }

  private static Optional<String> dnsServer(String candidate) {
    try {
      return Optional.of(ContainersIdentifiers.requireDnsServer(candidate));
    } catch (IllegalArgumentException e) {
      return Optional.empty();
    }
  }

  /** 127.0.0.0/8 or ::1, of a value {@link ContainersIdentifiers#requireDnsServer} passed. */
  private static boolean loopback(String literal) {
    try {
      // A literal never reaches a resolver: ofLiteral parses and nothing else.
      return InetAddress.ofLiteral(literal).isLoopbackAddress();
    } catch (IllegalArgumentException e) {
      return true;
    }
  }

  /**
   * The spec with these two components replaced and every other one as it was — a kvm lease's
   * device and group included (qits-4172); also {@link
   * NodeTunnel}'s route, so both build the spec the same way.
   */
  static ContainerSpec with(
      ContainerSpec spec, List<String> dns, List<String> extraNetworks) {
    return new ContainerSpec(
        spec.image(),
        spec.entrypoint(),
        spec.args(),
        spec.env(),
        spec.extraLabels(),
        spec.network(),
        spec.aliases(),
        spec.addHosts(),
        spec.volumeMounts(),
        spec.sharedMounts(),
        spec.hostDockerSocket(),
        spec.security(),
        spec.pullPolicy(),
        spec.explicitName(),
        spec.user(),
        spec.init(),
        dns,
        extraNetworks,
        spec.devices(),
        spec.groupAdd());
  }

  private static List<String> lines(String output) {
    return output == null
        ? List.of()
        : output.lines().map(String::strip).filter(l -> !l.isEmpty()).toList();
  }

  private static String lastLine(String output) {
    List<String> lines = lines(output);
    return lines.isEmpty() ? "" : lines.getLast();
  }

  private static String brief(RunnerDocker.Result result) {
    return (result.timedOut() ? "" : "exit " + result.exitCode() + ": ")
        + LeaseLauncher.brief(result.detail());
  }
}
