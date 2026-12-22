package eu.wohlben.qits.systemrunner;

import eu.wohlben.qits.runner.toolkit.RunnerDocker;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import org.jboss.logging.Logger;

/**
 * <b>The node's {@code tunnel.json} follows network-access</b> (qits-3259, task T5.1). The join
 * writes {@code /etc/qits/node-tunnel/tunnel.json} once; this keeps it current, so a node learns
 * the networks the edge routes ({@code edge.routedCidrs}) without a person on the node.
 *
 * <p>One round runs after each {@link NodeTunnelUpdate} round, on its thread, so after the binary
 * is current:
 *
 * <ol>
 *   <li>{@code GET <network-access>/api/nodes/<targetId>/tunnel} with the runner's own bearer. Any
 *       answer but a 200 with a valid tunnel leaves the node as it is;
 *   <li>the host's {@code tunnel.json}, read by the helper (mode {@code tunnel-read}). Equal to the
 *       answer: nothing to do;
 *   <li><b>the rule</b>: the answer may change only {@code edge.routedCidrs} and {@code edge.mtu}.
 *       Every other field must equal the file's: the peer, the tunnel address, the edge's key, its
 *       endpoint ({@code publicAddress}, {@code listenPort}), the tunnel network, the DNS address and
 *       the domain. The answer has no field that marks a new endpoint as current, so a new key or
 *       endpoint is refused; such a node joins again with the install line;
 *   <li>the answer, written as {@code qits-node-tunnel} writes it, is staged in the state volume and
 *       the helper (mode {@code tunnel-install}) keeps the file as {@code tunnel.json.old}, swaps
 *       the new one in by rename and restarts the unit. It counts as started as the binary does:
 *       active with one main PID 3 s and 10 s after the restart. Otherwise the old file goes back;
 *   <li>when the tunnel's DNS answered the runner before the restart, it must answer again within
 *       {@link #BACK}; otherwise the helper (mode {@code tunnel-restore}) puts {@code
 *       tunnel.json.old} back and restarts the unit. An answer put back is not tried again by this
 *       process. A restore whose helper docker did not run is tried again first thing in the next
 *       round, unless the tunnel answers by then (qits-4383).
 * </ol>
 *
 * <p>Each outcome is logged once when it differs from the round before, and at DEBUG while it
 * stays the same: a 403 until qits-idp states {@code context_id} is one line, not one per round.
 * The file holds no secret. Never throws.
 */
final class NodeTunnelFile {

  private static final Logger LOG = Logger.getLogger(NodeTunnelFile.class);

  /** Where the staged file sits below the state directory, and so below {@code /state}. */
  static final String STAGED = "node-tunnel/tunnel.json";

  /** How long the tunnel's DNS has to answer again after the restart. */
  static final Duration BACK = Duration.ofSeconds(60);

  /** How often it is asked within {@link #BACK}. */
  static final Duration PROBE_EVERY = Duration.ofSeconds(2);

  /** The helper's exit when the new file did not stay up and the old one is back. */
  static final int ROLLED_BACK = NodeTunnelUpdate.ROLLED_BACK;

  /** The node's side; the seam a suite scripts. */
  interface Host {
    /** The host's {@code tunnel.json}, {@code "absent"} when it has none, else empty. */
    Optional<String> read();

    /** Install the staged file of {@code sha256}: the helper's result. */
    RunnerDocker.Result installFile(String sha256);

    /** Put {@code tunnel.json.old} back and restart the unit: the helper's result. */
    RunnerDocker.Result restore();
  }

  /** A pause between two probes; the seam a suite skips. */
  @FunctionalInterface
  interface Pause {
    void pause(Duration duration) throws InterruptedException;
  }

  private final String url;
  private final String targetId;
  private final Path stateDir;
  private final Host host;
  private final NodeTunnelUpdate.Fetch fetch;
  private final Supplier<Supplier<CompletionStage<String>>> bearer;
  private final NodeTunnel.Probe probe;
  private final String probeName;
  private final Pause pause;

  /** Where each changed outcome goes; a suite counts them. */
  BiConsumer<Logger.Level, String> log = (level, message) -> LOG.log(level, message);

  // Only the update thread touches these.
  private String state = "";
  private final Set<String> refused = new HashSet<>();

  /** The tunnel's DNS whose restore docker did not run, else null. */
  private InetSocketAddress restoring;

  /** The helper's exits that are its own answer: not joined, nothing done, or not staying up. */
  private static final Set<Integer> ANSWERS = Set.of(10, 11, 21);

  NodeTunnelFile(
      String url,
      String targetId,
      Path stateDir,
      Host host,
      NodeTunnelUpdate.Fetch fetch,
      Supplier<Supplier<CompletionStage<String>>> bearer,
      NodeTunnel.Probe probe,
      String probeName,
      Pause pause) {
    this.url = url;
    this.targetId = targetId;
    this.stateDir = stateDir;
    this.host = host;
    this.fetch = fetch;
    this.bearer = bearer;
    this.probe = probe;
    this.probeName = probeName;
    this.pause = pause;
  }

  /** The last round's outcome. */
  String state() {
    return state;
  }

  void roundSafely() {
    try {
      round();
    } catch (RuntimeException e) {
      note(Logger.Level.WARN, "failed", "system-runner could not refresh tunnel.json: " + e.getMessage());
    }
  }

  /** One round; see the class javadoc. */
  void round() {
    if (restoring != null) {
      // before anything that needs the tunnel to be up
      InetSocketAddress dns = restoring;
      restoring = null;
      if (!probe.answers(dns, probeName, NodeTunnel.PROBE_TIMEOUT)) {
        restore(dns, "an earlier change");
        return;
      }
    }
    String token;
    try {
      token = bearer.get().get().toCompletableFuture().get(1, TimeUnit.MINUTES);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return;
    } catch (Exception e) {
      note(Logger.Level.WARN, "no-bearer",
          "system-runner cannot ask for its tunnel answer: no bearer (" + e.getMessage() + ")");
      return;
    }
    String target = url + "/api/nodes/" + targetId + "/tunnel";
    NodeTunnelUpdate.Answer answer;
    try {
      answer = fetch.get(target, token, List.of());
    } catch (Exception e) {
      note(Logger.Level.WARN, "unreachable",
          "system-runner could not ask " + url + " for its tunnel answer: " + e.getMessage()
              + "; tunnel.json is left as it is");
      return;
    }
    if (answer.status() != 200) {
      note(Logger.Level.WARN, "status-" + answer.status(),
          "system-runner asked for its tunnel answer and got " + answer.status()
              + (answer.status() == 403
                  ? " (its bearer must name this target: context_id, qits-3282)"
                  : "")
              + "; tunnel.json is left as it is");
      return;
    }
    Tunnel served;
    try {
      served = Tunnel.parse(new String(answer.body(), StandardCharsets.UTF_8));
    } catch (IllegalArgumentException e) {
      note(Logger.Level.WARN, "invalid-answer",
          "system-runner refuses its tunnel answer: " + e.getMessage());
      return;
    }
    Optional<String> read = host.read();
    if (read.isEmpty()) {
      note(Logger.Level.WARN, "unreadable",
          "system-runner could not read the node's tunnel.json; it is left as it is");
      return;
    }
    if (read.get().equals("absent")) {
      note(Logger.Level.INFO, "absent",
          "system-runner's node has no tunnel.json; it writes none (the install line does)");
      return;
    }
    Tunnel current;
    try {
      current = Tunnel.parse(read.get());
    } catch (IllegalArgumentException e) {
      note(Logger.Level.WARN, "invalid-file",
          "system-runner leaves the node's tunnel.json as it is: " + e.getMessage());
      return;
    }
    if (current.equals(served)) {
      note(Logger.Level.DEBUG, "current", "system-runner's tunnel.json is current");
      return;
    }
    Optional<String> foreign = current.differsBeyondRoutes(served);
    if (foreign.isPresent()) {
      note(Logger.Level.WARN, "foreign-" + foreign.get(),
          "system-runner refuses a tunnel answer with another " + foreign.get()
              + "; tunnel.json is left as it is. Join again with the install line to take it");
      return;
    }
    byte[] body = served.render().getBytes(StandardCharsets.UTF_8);
    String sha = NodeTunnelUpdate.sha256(body);
    if (refused.contains(sha)) {
      note(Logger.Level.DEBUG, "refused-" + sha,
          "system-runner does not try again a tunnel answer that did not come up");
      return;
    }
    apply(current, served, body, sha);
  }

  private void apply(Tunnel current, Tunnel served, byte[] body, String sha) {
    InetSocketAddress dns = new InetSocketAddress(current.dnsAddress(), NodeTunnel.DNS_PORT);
    boolean answeredBefore = probe.answers(dns, probeName, NodeTunnel.PROBE_TIMEOUT);
    Path staged = stateDir.resolve(STAGED);
    String change = current.describeChange(served);
    try {
      try {
        Files.createDirectories(staged.getParent());
        Files.write(staged, body);
      } catch (IOException e) {
        note(Logger.Level.WARN, "stage-failed",
            "system-runner could not stage tunnel.json in " + staged + ": " + e.getMessage());
        return;
      }
      LOG.infof("system-runner updates tunnel.json: %s", change);
      RunnerDocker.Result result = host.installFile(sha);
      if (result.exitCode() == ROLLED_BACK) {
        refused.add(sha);
        note(Logger.Level.WARN, "rolled-back",
            "system-runner put tunnel.json back: the unit did not stay up with " + change);
        return;
      }
      if (!result.ok()) {
        note(Logger.Level.ERROR, "install-failed",
            "system-runner could not update tunnel.json: exit " + result.exitCode()
                + (result.timedOut() ? " (timed out)" : "") + ", " + result.detail());
        return;
      }
    } finally {
      try {
        Files.deleteIfExists(staged);
      } catch (IOException e) {
        LOG.debugf("system-runner could not remove %s: %s", staged, e.getMessage());
      }
    }
    if (!answeredBefore) {
      note(Logger.Level.INFO, "applied",
          "system-runner updated tunnel.json (" + change + "); the unit stays up. The tunnel's"
              + " DNS did not answer before the change either, so it is not checked");
      return;
    }
    if (backWithin(dns)) {
      note(Logger.Level.INFO, "applied",
          "system-runner updated tunnel.json (" + change + "); the tunnel answers again");
      return;
    }
    refused.add(sha);
    restore(dns, change);
  }

  private void restore(InetSocketAddress dns, String change) {
    RunnerDocker.Result restored = host.restore();
    if (restored.ok()) {
      note(Logger.Level.WARN, "restored",
          "system-runner put the previous tunnel.json back: the tunnel did not answer within "
              + BACK.toSeconds() + " s of " + change);
    } else {
      boolean again = !ANSWERS.contains(restored.exitCode());
      if (again) {
        restoring = dns;
      }
      note(Logger.Level.ERROR, "restore-failed",
          "system-runner could not put the previous tunnel.json back (exit "
              + restored.exitCode() + ", " + restored.detail() + ")"
              + (again ? "; it tries again in the next round" : "") + ". On the node: cp -p "
              + "/etc/qits/node-tunnel/tunnel.json.old /etc/qits/node-tunnel/tunnel.json &&"
              + " systemctl restart qits-node-tunnel");
    }
  }

  private boolean backWithin(InetSocketAddress dns) {
    long tries = Math.max(1, BACK.toMillis() / PROBE_EVERY.toMillis());
    for (long i = 0; i < tries; i++) {
      if (probe.answers(dns, probeName, NodeTunnel.PROBE_TIMEOUT)) {
        return true;
      }
      try {
        pause.pause(PROBE_EVERY);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return false;
      }
    }
    return false;
  }

  /** Logs {@code message} at {@code level} when the outcome is not the last round's, else DEBUG. */
  private void note(Logger.Level level, String next, String message) {
    log.accept(next.equals(state) ? Logger.Level.DEBUG : level, message);
    state = next;
  }

  /**
   * One tunnel answer, as qits-network-access's {@code TunnelDto} and the access client's {@code
   * tunnel.Tunnel}. {@code routedCidrs} is empty when the answer leaves it out.
   */
  record Tunnel(
      String peerId,
      String tunnelIp,
      String publicKey,
      String publicAddress,
      int listenPort,
      String dnsAddress,
      String tunnelCidr,
      int mtu,
      String domain,
      List<String> routedCidrs) {

    Tunnel {
      routedCidrs = routedCidrs == null ? List.of() : List.copyOf(routedCidrs);
    }

    /** Reads and validates a tunnel answer; the message names every problem. */
    static Tunnel parse(String json) {
      JsonObject root;
      JsonObject edge;
      Tunnel t;
      try {
        root = new JsonObject(json == null ? "" : json.strip());
        edge = root.getJsonObject("edge");
        if (edge == null) {
          throw new IllegalArgumentException("the tunnel answer has no edge");
        }
        JsonArray routed = edge.getJsonArray("routedCidrs");
        List<String> cidrs = new ArrayList<>();
        if (routed != null) {
          for (int i = 0; i < routed.size(); i++) {
            cidrs.add(routed.getString(i));
          }
        }
        t =
            new Tunnel(
                root.getString("peerId"),
                root.getString("tunnelIp"),
                edge.getString("publicKey"),
                edge.getString("publicAddress"),
                integer(edge, "listenPort"),
                edge.getString("dnsAddress"),
                edge.getString("tunnelCidr"),
                integer(edge, "mtu"),
                edge.getString("domain"),
                cidrs);
      } catch (IllegalArgumentException e) {
        throw e;
      } catch (RuntimeException e) {
        throw new IllegalArgumentException("the tunnel answer is not one: " + e.getMessage());
      }
      List<String> problems = t.problems();
      if (!problems.isEmpty()) {
        throw new IllegalArgumentException(
            "the tunnel answer is unusable: " + String.join("; ", problems));
      }
      return t;
    }

    private static int integer(JsonObject o, String key) {
      Object value = o.getValue(key);
      if (!(value instanceof Number n) || n.doubleValue() != Math.rint(n.doubleValue())) {
        throw new IllegalArgumentException("edge." + key + " is not a whole number");
      }
      return n.intValue();
    }

    /** The access client's {@code tunnel.Validate}, rule for rule. */
    List<String> problems() {
      List<String> problems = new ArrayList<>();
      if (peerId == null || peerId.isBlank()) {
        problems.add("no peerId");
      }
      long[] network = Ipv4.prefix(tunnelCidr);
      if (network == null) {
        problems.add("edge.tunnelCidr \"" + tunnelCidr + "\" is not an IPv4 CIDR");
      }
      for (String[] field :
          new String[][] {{"tunnelIp", tunnelIp}, {"edge.dnsAddress", dnsAddress}}) {
        long address = Ipv4.address(field[1]);
        if (address < 0) {
          problems.add(field[0] + " \"" + field[1] + "\" is not an IPv4 address");
        } else if (network != null && !Ipv4.contains(network, address)) {
          problems.add(field[0] + " " + field[1] + " is outside " + tunnelCidr);
        }
      }
      if (!isKey(publicKey)) {
        problems.add("edge.publicKey is not a WireGuard public key");
      }
      if (publicAddress == null || publicAddress.isBlank()) {
        problems.add("no edge.publicAddress");
      }
      if (listenPort < 1 || listenPort > 65535) {
        problems.add("edge.listenPort " + listenPort + " is not a port");
      }
      if (mtu < 576 || mtu > 9000) {
        problems.add("edge.mtu " + mtu + " is out of range");
      }
      if (domain == null || domain.isBlank()) {
        problems.add("no edge.domain");
      }
      List<long[]> seen = new ArrayList<>();
      for (String cidr : routedCidrs) {
        long[] p = Ipv4.prefix(cidr);
        if (p == null || !Ipv4.masked(p) || p[1] < 8) {
          problems.add("edge.routedCidrs \"" + cidr + "\" is not an IPv4 network (/8 to /32)");
          continue;
        }
        if (network != null && Ipv4.overlaps(p, network)) {
          problems.add("edge.routedCidrs " + cidr + " overlaps the tunnel network " + tunnelCidr);
          continue;
        }
        for (long[] other : seen) {
          if (Ipv4.overlaps(p, other)) {
            problems.add("edge.routedCidrs " + cidr + " overlaps another routed network");
          }
        }
        seen.add(p);
      }
      return problems;
    }

    private static boolean isKey(String key) {
      if (key == null) {
        return false;
      }
      try {
        return Base64.getDecoder().decode(key.strip()).length == 32;
      } catch (IllegalArgumentException e) {
        return false;
      }
    }

    /**
     * The first field, besides {@code routedCidrs} and {@code mtu}, in which {@code next} differs
     * from this one: the rule of the class javadoc. Empty when there is none.
     */
    Optional<String> differsBeyondRoutes(Tunnel next) {
      if (!Objects.equals(peerId, next.peerId)) {
        return Optional.of("peerId");
      }
      if (!Objects.equals(tunnelIp, next.tunnelIp)) {
        return Optional.of("tunnelIp");
      }
      if (!Objects.equals(publicKey, next.publicKey)) {
        return Optional.of("edge.publicKey");
      }
      if (!Objects.equals(publicAddress, next.publicAddress)) {
        return Optional.of("edge.publicAddress");
      }
      if (listenPort != next.listenPort) {
        return Optional.of("edge.listenPort");
      }
      if (!Objects.equals(tunnelCidr, next.tunnelCidr)) {
        return Optional.of("edge.tunnelCidr");
      }
      if (!Objects.equals(dnsAddress, next.dnsAddress)) {
        return Optional.of("edge.dnsAddress");
      }
      if (!Objects.equals(domain, next.domain)) {
        return Optional.of("edge.domain");
      }
      return Optional.empty();
    }

    /** What changes from this one to {@code next}, for the log. */
    String describeChange(Tunnel next) {
      List<String> parts = new ArrayList<>();
      if (!routedCidrs.equals(next.routedCidrs)) {
        parts.add("routedCidrs " + routedCidrs + " -> " + next.routedCidrs);
      }
      if (mtu != next.mtu) {
        parts.add("mtu " + mtu + " -> " + next.mtu);
      }
      return parts.isEmpty() ? "no field" : String.join(", ", parts);
    }

    /**
     * The file as the access client's {@code tunnel.Save} writes it: Go's {@code
     * json.MarshalIndent(t, "", "  ")} and a newline, {@code routedCidrs} left out when empty.
     */
    String render() {
      StringBuilder b = new StringBuilder();
      b.append("{\n");
      b.append("  \"peerId\": ").append(quote(peerId)).append(",\n");
      b.append("  \"tunnelIp\": ").append(quote(tunnelIp)).append(",\n");
      b.append("  \"edge\": {\n");
      b.append("    \"publicKey\": ").append(quote(publicKey)).append(",\n");
      b.append("    \"publicAddress\": ").append(quote(publicAddress)).append(",\n");
      b.append("    \"listenPort\": ").append(listenPort).append(",\n");
      b.append("    \"dnsAddress\": ").append(quote(dnsAddress)).append(",\n");
      b.append("    \"tunnelCidr\": ").append(quote(tunnelCidr)).append(",\n");
      b.append("    \"mtu\": ").append(mtu).append(",\n");
      b.append("    \"domain\": ").append(quote(domain));
      if (!routedCidrs.isEmpty()) {
        b.append(",\n    \"routedCidrs\": [\n");
        for (int i = 0; i < routedCidrs.size(); i++) {
          b.append("      ").append(quote(routedCidrs.get(i)));
          b.append(i + 1 < routedCidrs.size() ? ",\n" : "\n");
        }
        b.append("    ]");
      }
      b.append("\n  }\n}\n");
      return b.toString();
    }

    /** A JSON string as Go's encoder writes it, HTML characters escaped. */
    static String quote(String s) {
      StringBuilder b = new StringBuilder("\"");
      for (int i = 0; i < s.length(); i++) {
        char c = s.charAt(i);
        switch (c) {
          case '"' -> b.append("\\\"");
          case '\\' -> b.append("\\\\");
          case '\n' -> b.append("\\n");
          case '\r' -> b.append("\\r");
          case '\t' -> b.append("\\t");
          default -> {
            if (c < 0x20 || c == '<' || c == '>' || c == '&' || c == ' ' || c == ' ') {
              b.append(String.format("\\u%04x", (int) c));
            } else {
              b.append(c);
            }
          }
        }
      }
      return b.append('"').toString();
    }
  }

  /** IPv4 addresses and prefixes as Go's {@code netip} parses them: four decimal octets. */
  static final class Ipv4 {

    private Ipv4() {}

    private static final String OCTET = "(25[0-5]|2[0-4][0-9]|1[0-9][0-9]|[1-9]?[0-9])";
    private static final String ADDRESS = OCTET + "\\." + OCTET + "\\." + OCTET + "\\." + OCTET;

    /** The address as an unsigned 32-bit value, or -1. */
    static long address(String text) {
      if (text == null || !text.matches(ADDRESS)) {
        return -1;
      }
      long value = 0;
      for (String part : text.split("\\.")) {
        value = (value << 8) | Long.parseLong(part);
      }
      return value;
    }

    /** {@code {address, bits}}, or null. */
    static long[] prefix(String text) {
      if (text == null) {
        return null;
      }
      int slash = text.indexOf('/');
      if (slash < 0 || !text.substring(slash + 1).matches("[0-9]|[12][0-9]|3[0-2]")) {
        return null;
      }
      long address = address(text.substring(0, slash));
      return address < 0 ? null : new long[] {address, Long.parseLong(text.substring(slash + 1))};
    }

    private static long mask(long bits) {
      return bits == 0 ? 0 : (0xFFFFFFFFL << (32 - bits)) & 0xFFFFFFFFL;
    }

    static boolean masked(long[] p) {
      return (p[0] & mask(p[1])) == p[0];
    }

    static boolean contains(long[] p, long address) {
      return (address & mask(p[1])) == (p[0] & mask(p[1]));
    }

    static boolean overlaps(long[] a, long[] b) {
      long bits = Math.min(a[1], b[1]);
      return (a[0] & mask(bits)) == (b[0] & mask(bits));
    }
  }
}
