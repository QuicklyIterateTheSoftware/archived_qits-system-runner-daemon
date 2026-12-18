package eu.wohlben.qits.systemrunner;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Optional;

/**
 * Whether this node can give a lease hardware virtualisation (qits-4172): {@code /dev/kvm} is
 * there, is a character device, and opens read-write for the runner. Asked for every {@code Hello}
 * ({@code capabilities.kvm}) and again at every create of a lease whose spec requires {@code kvm},
 * so a device that went away fails the lease rather than starting it without one. Never configured
 * by hand: the device is the whole answer.
 *
 * <p>The runner sees the node's devices only as its own container was given them: a {@code /dev}
 * without {@code kvm} reads as no kvm, whatever the host has.
 *
 * <p>Read-only and never throws: anything the probe cannot read is "no kvm".
 */
@FunctionalInterface
interface KvmProbe {

  /** The device a lease gets, at the same path inside. */
  String DEVICE = "/dev/kvm";

  /** The node's kvm device and the numeric group that owns it, or empty when it has none. */
  Optional<Device> probe();

  /**
   * A usable kvm device.
   *
   * @param path the host path, mapped to the same path in the container
   * @param gid the numeric host group owning it, which the lease's user is added to so a non-root
   *     user opens it ({@code --group-add}, numeric: the group's name need not exist in the image)
   */
  record Device(String path, int gid) {}

  /** No kvm, whatever the host has: the suite's default. */
  KvmProbe ABSENT = Optional::empty;

  /** The node's own {@value #DEVICE}. */
  KvmProbe HOST = of(Path.of(DEVICE), Filesystem.REAL);

  /** A probe of {@code device} through {@code fs}, the seam a suite replaces. */
  static KvmProbe of(Path device, Filesystem fs) {
    return () -> {
      try {
        if (!fs.exists(device) || !fs.characterDevice(device)) {
          return Optional.empty();
        }
        int gid = fs.gid(device);
        fs.openReadWrite(device);
        return Optional.of(new Device(device.toString(), gid));
      } catch (IOException | RuntimeException e) {
        return Optional.empty();
      }
    };
  }

  /** The four reads the probe makes. */
  interface Filesystem {

    boolean exists(Path path);

    boolean characterDevice(Path path) throws IOException;

    int gid(Path path) throws IOException;

    /** Opens {@code path} read-write and closes it again; throws when it cannot. */
    void openReadWrite(Path path) throws IOException;

    /** The file type bits of {@code st_mode}, and a character device's. */
    int S_IFMT = 0170000;

    int S_IFCHR = 0020000;

    Filesystem REAL =
        new Filesystem() {
          @Override
          public boolean exists(Path path) {
            return Files.exists(path);
          }

          @Override
          public boolean characterDevice(Path path) throws IOException {
            int mode = (Integer) Files.getAttribute(path, "unix:mode");
            return (mode & S_IFMT) == S_IFCHR;
          }

          @Override
          public int gid(Path path) throws IOException {
            return (Integer) Files.getAttribute(path, "unix:gid");
          }

          @Override
          public void openReadWrite(Path path) throws IOException {
            try (FileChannel ignored =
                FileChannel.open(path, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
              // opening is the whole test: KVM_CREATE_VM needs the descriptor read-write
            }
          }
        };
  }
}
