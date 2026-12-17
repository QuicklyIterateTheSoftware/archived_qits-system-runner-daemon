package eu.wohlben.qits.systemrunner;

import eu.wohlben.qits.runner.toolkit.RunnerIdentity;
import eu.wohlben.qits.runner.toolkit.health.DefaultHealthChecks;
import eu.wohlben.qits.runner.toolkit.health.HealthChecks;
import eu.wohlben.qits.runner.toolkit.health.RunnerHealthCheck;
import eu.wohlben.qits.systemrunner.protocol.LoginState;
import eu.wohlben.qits.systemrunner.protocol.NodeMirror;
import eu.wohlben.qits.systemrunner.protocol.SystemRunnerBinary;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;
import org.jboss.logging.Logger;

/**
 * The target runner's health checks, all run on every {@code healthCheck}, in this order; the
 * answer is ok only when every one is:
 *
 * <ol>
 *   <li>{@code docker} — {@link DefaultHealthChecks#docker()}: the daemon answers; {@code data:
 *       {serverVersion}}. Read-only.
 *   <li>{@code nodeInventory} — {@link DefaultHealthChecks#nodeInventory}, at {@link
 *       SystemRunnerBinary#VERSION}: the runner's labelled containers and volumes and its own
 *       container. Read-only.
 *   <li>{@code login} — the last login probe's result, with no new probe; {@code data: {claude,
 *       kimi, checkedAt, volume}}. Read-only, and <b>always ok</b>: it reports, and the server
 *       decides — presence is the operator's to change, so an absent login must never hold a target
 *       in quarantine.
 *   <li>{@code session} — {@link DefaultHealthChecks#session()}: {@code data: {connected,
 *       connectedSince, slots, held}}. Read-only.
 *   <li>{@code buildkit} — the target's builder runs under the stamp the next image build lease would start
 *       it with; {@code data: {container, presence, state, stamp, configuredStamp, resolvers,
 *       address, image, stateVolume}}. Read-only ({@link BuildPlane#builder()}); never started from
 *       here. A builder never created is <b>ok</b>: it comes up on the first image build lease. A stale
 *       stamp is <b>ok</b> too, with {@code stale: true}: the next image build lease replaces it, and a
 *       failure would quarantine the target out of the very image build lease that does (qits-2090). A
 *       stopped builder or a foreign container under its name fails. {@code resolvers} is
 *       {@link BuildPlane#resolvers()}, the node tunnel's answer the builder is (or would be)
 *       started with.
 *   <li>{@code network} — the build network exists; {@code data: {network, presence, driver,
 *       builder}}. Missing is ok while no builder was ever created, and fails once one exists: a
 *       builder whose network went is one no image build lease can reach.
 *   <li>{@code resolvers} (qits-2090) — never probes anything; {@code data: {own}}, the {@code
 *       nameserver} addresses of the runner's own {@code resolv.conf}, in order. Read-only, and
 *       <b>always ok</b>: it reports what this runner itself (not its builder) resolves through, so
 *       an operator can see the node tunnel resolver (100.96.0.1) is in effect. An unreadable file
 *       answers an empty list.
 *   <li>{@code nodeMirror} (qits-3003, registered by the domain) — the node mirror's state, one
 *       inspect; {@code data: {option, container, state, health, stamp, configuredStamp,
 *       gateway, routing, artifacts, images, resets}}, {@code state} one of {@code absent},
 *       {@code starting}, {@code healthy}, {@code unhealthy} ({@code unknown}/{@code foreign}
 *       when docker cannot say or the name is taken),
 *       {@code routing} what the git routing file was last written as: {@code mirror}, {@code
 *       githost}, {@code unreachable} (healthy, but the probe from the lease network failed) or
 *       {@code unwritten}; {@code artifacts: {on, ready, routed, ciRouted}} the artifacts part
 *       (qits-3004), {@code images: {on, ready, buildGateway, volume, builder}} the image part
 *       (qits-3005; {@code builder} whether the builder's toml lists the node cache) and {@code
 *       resets: {git, artifacts, images}} the reset generations applied (qits-3021, qits-3004,
 *       qits-3005). Read-only, and <b>always ok</b>: a mirror that is down sends
 *       the leases back to githost, which is no reason to quarantine the target.
 * </ol>
 *
 * <p>The first two of the last three are qits-ci-runner-daemon's {@code BuildkitCheck} and {@code
 * NetworkCheck}, as closures over what they read rather than beans looked up in the context:
 * nothing here is CDI.
 */
final class TargetHealthChecks {

  private static final Logger LOG = Logger.getLogger(TargetHealthChecks.class);

  private TargetHealthChecks() {}

  static void registerDefaults(
      HealthChecks checks,
      RunnerIdentity identity,
      String targetId,
      Supplier<LoginState> lastLogin,
      Supplier<BuildPlane> buildPlane,
      Path resolvConf) {
    checks
        .register(DefaultHealthChecks.docker())
        .register(
            DefaultHealthChecks.nodeInventory(identity, targetId, SystemRunnerBinary.VERSION, null))
        .register(RunnerHealthCheck.named("login", null, ctx -> login(lastLogin.get())))
        .register(DefaultHealthChecks.session())
        .register(RunnerHealthCheck.named("buildkit", null, ctx -> buildkit(buildPlane.get())))
        .register(RunnerHealthCheck.named("network", null, ctx -> network(buildPlane.get())))
        .register(RunnerHealthCheck.named("resolvers", null, ctx -> resolvers(resolvConf)));
  }

  static RunnerHealthCheck.Result buildkit(BuildPlane plane) {
    BuildPlane.Builder builder = plane.builder();
    String container = plane.names().builder();
    List<String> dns = plane.resolvers();
    String configured = plane.configuredStamp(dns);
    Map<String, Object> data = new LinkedHashMap<>();
    data.put("container", container);
    data.put("presence", builder.presence().name());
    data.put("state", builder.status());
    data.put("stamp", builder.stamp());
    data.put("configuredStamp", configured);
    data.put("resolvers", dns);
    data.put("address", plane.names().address());
    data.put("image", plane.image());
    data.put("stateVolume", plane.names().stateVolume());
    return switch (builder.presence()) {
      case ABSENT ->
          RunnerHealthCheck.Result.ok(
              "not started yet: no image build lease on this target has needed " + container, data);
      case UNKNOWN ->
          RunnerHealthCheck.Result.failed(
              "docker did not answer an inspect of " + container + ": " + builder.detail(), data);
      case FOREIGN ->
          RunnerHealthCheck.Result.failed(
              "a container named "
                  + container
                  + " exists and is not this runner's builder (it has no "
                  + plane.stampLabel()
                  + " label); an image build lease here will refuse it",
              data);
      case PRESENT -> {
        if (!"running".equals(builder.status())) {
          yield RunnerHealthCheck.Result.failed(
              container + " is " + builder.status() + "; the next image build lease starts it", data);
        }
        if (!configured.equals(builder.stamp())) {
          // Ok, not failed (qits-2090): the next image build lease replaces it, and a failed check
          // quarantines the target, which then is granted no image build lease to replace it with. The
          // stamp moves with an image bump and with the node tunnel coming or going.
          data.put("stale", true);
          yield RunnerHealthCheck.Result.ok(
              container
                  + " runs stamp "
                  + builder.stamp()
                  + " but the configuration is "
                  + configured
                  + "; the next image build lease replaces it",
              data);
        }
        data.put("stale", false);
        yield RunnerHealthCheck.Result.ok(container + " is running, stamp " + configured, data);
      }
    };
  }

  static RunnerHealthCheck.Result network(BuildPlane plane) {
    BuildPlane.Network network = plane.network();
    String name = plane.names().network();
    Map<String, Object> data = new LinkedHashMap<>();
    data.put("network", name);
    data.put("presence", network.presence().name());
    data.put("driver", network.driver());
    data.put("builder", null);
    return switch (network.presence()) {
      case PRESENT -> RunnerHealthCheck.Result.ok(name + " exists (" + network.driver() + ")", data);
      case UNKNOWN ->
          RunnerHealthCheck.Result.failed(
              "docker did not answer an inspect of " + name + ": " + network.detail(), data);
      case ABSENT, FOREIGN -> {
        BuildPlane.Builder builder = plane.builder();
        data.put("builder", builder.presence().name());
        yield builder.presence() == BuildPlane.Presence.ABSENT
            ? RunnerHealthCheck.Result.ok(
                "not needed yet: " + name + " is created with the builder", data)
            : RunnerHealthCheck.Result.failed(
                name
                    + " is missing while "
                    + plane.names().builder()
                    + " is "
                    + builder.presence().name().toLowerCase(Locale.ROOT)
                    + "; the next image build lease recreates it",
                data);
      }
    };
  }

  /** (qits-3003) The node mirror's state and the routing file's; always ok. */
  static RunnerHealthCheck.Result nodeMirror(NodeMirrorPlane plane, NodeMirror config) {
    Map<String, Object> data = plane.report(config);
    return RunnerHealthCheck.Result.ok(
        "node mirror "
            + (Boolean.TRUE.equals(data.get("option")) ? "on" : "off")
            + ", "
            + data.get("container")
            + " "
            + data.get("state")
            + ", git routed to "
            + data.get("routing")
            + artifacts(data.get("artifacts"))
            + images(data.get("images")),
        data);
  }

  /** {@code , images ready, the builder pulls through it} — or nothing while images is off. */
  private static String images(Object data) {
    if (!(data instanceof Map<?, ?> images) || !Boolean.TRUE.equals(images.get("on"))) {
      return "";
    }
    return ", images "
        + (Boolean.TRUE.equals(images.get("ready")) ? "ready" : "not ready")
        + (Boolean.TRUE.equals(images.get("builder"))
            ? ", the builder pulls through it"
            : ", not in the builder's toml");
  }

  /** {@code , artifacts routed to the mirror} — or nothing while the artifacts option is off. */
  private static String artifacts(Object data) {
    if (!(data instanceof Map<?, ?> artifacts) || !Boolean.TRUE.equals(artifacts.get("on"))) {
      return "";
    }
    return ", artifacts "
        + (Boolean.TRUE.equals(artifacts.get("routed")) ? "routed to the mirror" : "not routed");
  }

  static RunnerHealthCheck.Result login(LoginState last) {
    Map<String, Object> data = new LinkedHashMap<>();
    if (last == null) {
      data.put("claude", null);
      data.put("kimi", null);
      data.put("checkedAt", null);
      data.put("volume", null);
      return RunnerHealthCheck.Result.ok("the login has not been probed yet", data);
    }
    data.put("claude", last.claude().name());
    data.put("kimi", last.kimi().name());
    data.put("checkedAt", last.checkedAt());
    data.put("volume", last.volume());
    return RunnerHealthCheck.Result.ok(
        "claude "
            + last.claude()
            + ", kimi "
            + last.kimi()
            + " on "
            + last.volume()
            + " at "
            + last.checkedAt(),
        data);
  }

  /**
   * (qits-2090) Never probes anything: the {@code nameserver} addresses this runner's own {@code
   * resolvConf} holds, in order — what this runner itself, not its builder, resolves through.
   * {@code data: {own}}; always ok.
   */
  static RunnerHealthCheck.Result resolvers(Path resolvConf) {
    List<String> own = ownResolvers(resolvConf);
    Map<String, Object> data = new LinkedHashMap<>();
    data.put("own", own);
    return RunnerHealthCheck.Result.ok("this runner resolves through " + own, data);
  }

  /**
   * The {@code nameserver <addr>} lines of {@code resolvConf}, verbatim and in order — no {@code #
   * ExtServers} comment, loopback kept, repeats kept: unlike {@link
   * PlatformDns#upstreams(String)}, this reports what the file literally says. Empty when it
   * cannot be read.
   */
  private static List<String> ownResolvers(Path resolvConf) {
    List<String> lines;
    try {
      lines = Files.readAllLines(resolvConf, StandardCharsets.UTF_8);
    } catch (Exception e) {
      LOG.debugf("system-runner could not read %s: %s", resolvConf, e.getMessage());
      return List.of();
    }
    List<String> nameservers = new ArrayList<>();
    for (String line : lines) {
      String[] fields = line.strip().split("\\s+");
      if (fields.length >= 2 && fields[0].equals("nameserver")) {
        nameservers.add(fields[1]);
      }
    }
    return List.copyOf(nameservers);
  }
}
