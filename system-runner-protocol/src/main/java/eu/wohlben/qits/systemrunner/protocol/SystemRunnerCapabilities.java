package eu.wohlben.qits.systemrunner.protocol;

import eu.wohlben.qits.runner.protocol.RunnerCapabilities;
import eu.wohlben.qits.runner.protocol.WireMaps;
import eu.wohlben.qits.systemrunner.protocol.SystemRunnerProtocol.Field;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * What a target says about itself in its {@code Hello}'s {@code capabilities} (and its
 * registration): the base's {@code docker}, {@code arch} and {@code os}, and this runner's
 * extension keys {@code slots}, {@code engineId}, {@code hostname}, {@code credentialVolume} and
 * {@code buildkit}, {@code releaseIsolation}, {@code kvm} and {@code pullsBeforeDrain}, in that
 * order after the base's.
 *
 * @param docker whether the docker socket is here
 * @param arch {@code amd64}, {@code arm64}, …
 * @param os {@code linux}
 * @param slots {@code QITS_SYSTEM_RUNNER_SLOTS}: <b>the server records it as the reported figure
 *     only</b> — the target's total is the server's own, decided from the target's memory and an
 *     operator's setting, and sent back in every {@code Ack}'s {@code slots}
 * @param engineId {@code docker info --format '{{.ID}}'}, or null when docker did not say: what
 *     legacy adoption matches an old runner's node by
 * @param hostname the docker engine's host name ({@code docker info --format '{{.Name}}'}), or
 *     null: the fallback match when no engine id is recorded
 * @param credentialVolume the credential volume every WORKSPACE and DESK lease mounts
 * @param buildkit whether this target has a build plane
 * @param releaseIsolation whether this runner honours {@link LeaseSpec#mountPolicy()} and {@link
 *     Exec#secretFiles()} (qits-3510). qits-system sends neither to a runner without it, so an old
 *     runner never silently runs a step with less isolation than asked; absent reads as false
 * @param kvm whether this node's {@code /dev/kvm} is there, a character device, and opens
 *     read-write for the runner (qits-4172): a lease whose {@link LeaseSpec#requires()} holds
 *     {@code kvm} is placed only here, and gets the device. Absent reads as false
 * @param pullsBeforeDrain the runner pulls its new image while it still serves, drains only after
 *     the pull succeeds and says so with {@code UpgradeReady}; qits-system keeps such a runner
 *     serving until then (qits-4786). Absent reads as false
 */
public record SystemRunnerCapabilities(
    boolean docker,
    String arch,
    String os,
    int slots,
    String engineId,
    String hostname,
    String credentialVolume,
    boolean buildkit,
    boolean releaseIsolation,
    boolean kvm,
    boolean pullsBeforeDrain) {

  /** Capabilities of a runner before qits-4786: it drains before it pulls. */
  public SystemRunnerCapabilities(
      boolean docker,
      String arch,
      String os,
      int slots,
      String engineId,
      String hostname,
      String credentialVolume,
      boolean buildkit,
      boolean releaseIsolation,
      boolean kvm) {
    this(
        docker, arch, os, slots, engineId, hostname, credentialVolume, buildkit, releaseIsolation,
        kvm, false);
  }

  /** Capabilities of a runner before qits-4172: no kvm. */
  public SystemRunnerCapabilities(
      boolean docker,
      String arch,
      String os,
      int slots,
      String engineId,
      String hostname,
      String credentialVolume,
      boolean buildkit,
      boolean releaseIsolation) {
    this(
        docker, arch, os, slots, engineId, hostname, credentialVolume, buildkit, releaseIsolation,
        false, false);
  }

  /** Capabilities of a runner before qits-3510: no release isolation. */
  public SystemRunnerCapabilities(
      boolean docker,
      String arch,
      String os,
      int slots,
      String engineId,
      String hostname,
      String credentialVolume,
      boolean buildkit) {
    this(
        docker, arch, os, slots, engineId, hostname, credentialVolume, buildkit, false, false,
        false);
  }

  /** The wire value: the base's keys and these extensions, no labels. */
  public RunnerCapabilities toWire() {
    Map<String, Object> ext = new LinkedHashMap<>();
    ext.put(Field.SLOTS, slots);
    ext.put(Field.ENGINE_ID, engineId);
    ext.put(Field.HOSTNAME, hostname);
    ext.put(Field.CREDENTIAL_VOLUME, credentialVolume);
    ext.put(Field.BUILDKIT, buildkit);
    ext.put(Field.RELEASE_ISOLATION, releaseIsolation);
    ext.put(Field.KVM, kvm);
    ext.put(Field.PULLS_BEFORE_DRAIN, pullsBeforeDrain);
    return new RunnerCapabilities(docker, arch, os, Map.of(), ext);
  }

  /** The values out of a decoded {@code capabilities}; an absent extension is null, 0 or false. */
  public static SystemRunnerCapabilities of(RunnerCapabilities capabilities) {
    Map<String, Object> ext = capabilities.extensions();
    return new SystemRunnerCapabilities(
        capabilities.docker(),
        capabilities.arch(),
        capabilities.os(),
        WireMaps.intVal(ext, Field.SLOTS),
        WireMaps.str(ext, Field.ENGINE_ID),
        WireMaps.str(ext, Field.HOSTNAME),
        WireMaps.str(ext, Field.CREDENTIAL_VOLUME),
        WireMaps.boolVal(ext, Field.BUILDKIT),
        WireMaps.boolVal(ext, Field.RELEASE_ISOLATION),
        WireMaps.boolVal(ext, Field.KVM),
        WireMaps.boolVal(ext, Field.PULLS_BEFORE_DRAIN));
  }
}
