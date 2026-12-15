package eu.wohlben.qits.systemrunner;

import eu.wohlben.qits.containers.driver.spec.UserNamespaces;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Optional;

/**
 * What a release request's own image builder runs under (qits-3959): the driver's {@link
 * UserNamespaces} with its seccomp profile written where the docker CLI reads it at {@code docker
 * create}, {@value #FILE} in the runner's state directory, written when it is absent or holds
 * anything else, through a temporary file and a move, so a create never reads half a profile.
 *
 * <p><b>On a host with AppArmor</b> docker's {@code docker-default} profile denies the mounts runc
 * makes in the user namespace, so the builder's container runs {@code apparmor=unconfined} there:
 * the release pipeline is the owner's own, on the owner's hardware, and its code is trusted (owner
 * ruling 2026-12-09). A host whose kernel has no AppArmor module, or says {@code N} at {@value
 * #APPARMOR}, gets no AppArmor option at all.
 *
 * <p>The group is the uid's: the release images' build user is {@code 1001:1001}.
 */
final class UserNamespaceProfile {

  /** The file's name in the state directory. */
  static final String FILE = "seccomp-user-namespaces.json";

  /** The AppArmor profile of the builder's container on a host with AppArmor. */
  static final String UNCONFINED = "unconfined";

  /** Where the kernel says whether AppArmor is on: {@code Y} or {@code N}. */
  static final String APPARMOR = "/sys/module/apparmor/parameters/enabled";

  private final Path file;
  private final Path appArmor;

  /** {@value #APPARMOR}; a test points it at a file of its own. */
  static volatile Path appArmorState = Path.of(APPARMOR);

  UserNamespaceProfile(Path stateDir) {
    this(stateDir, null);
  }

  UserNamespaceProfile(Path stateDir, Path appArmor) {
    this.file = stateDir.toAbsolutePath().resolve(FILE);
    this.appArmor = appArmor;
  }

  private Path appArmor() {
    return appArmor == null ? appArmorState : appArmor;
  }

  /** Whether this host runs AppArmor: {@value #APPARMOR} exists and does not say {@code N}. */
  boolean appArmorOn() {
    Path state = appArmor();
    if (!Files.exists(state)) {
      return false;
    }
    try {
      return !Files.readString(state).strip().equals("N");
    } catch (IOException e) {
      return true;
    }
  }

  /**
   * The driver's user namespaces for a container of {@code uid}, the profile written first when it
   * is not the driver's, {@code apparmor=unconfined} on a host with AppArmor.
   *
   * @throws UncheckedIOException when the file cannot be written
   */
  synchronized Optional<UserNamespaces> get(int uid) {
    byte[] want = UserNamespaces.SECCOMP_PROFILE.getBytes(StandardCharsets.UTF_8);
    try {
      if (!Files.isRegularFile(file) || !java.util.Arrays.equals(Files.readAllBytes(file), want)) {
        Files.createDirectories(file.getParent());
        Path staged = Files.createTempFile(file.getParent(), FILE, ".tmp");
        try {
          Files.write(staged, want);
          Files.move(staged, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
          Files.deleteIfExists(staged);
        }
      }
    } catch (IOException e) {
      throw new UncheckedIOException("the seccomp profile " + file + " could not be written", e);
    }
    return Optional.of(new UserNamespaces(file.toString(), appArmorOn() ? UNCONFINED : null, uid));
  }
}
