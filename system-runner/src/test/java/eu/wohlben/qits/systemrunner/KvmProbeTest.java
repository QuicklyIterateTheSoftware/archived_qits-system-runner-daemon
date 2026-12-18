package eu.wohlben.qits.systemrunner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** qits-4172: the node has kvm only when its device is there, a char device, and opens rw. */
class KvmProbeTest {

  private static final Path KVM = Path.of("/dev/kvm");

  /** A device as the test says it is. */
  private record Fake(boolean exists, boolean charDevice, int gid, boolean writable)
      implements KvmProbe.Filesystem {

    @Override
    public boolean exists(Path path) {
      return exists;
    }

    @Override
    public boolean characterDevice(Path path) {
      return charDevice;
    }

    @Override
    public int gid(Path path) {
      return gid;
    }

    @Override
    public void openReadWrite(Path path) throws IOException {
      if (!writable) {
        throw new AccessDeniedException(path.toString());
      }
    }
  }

  @Test
  void aCharacterDeviceThatOpensReadWriteIsKvmWithTheGroupThatOwnsIt() {
    assertEquals(
        Optional.of(new KvmProbe.Device("/dev/kvm", 994)),
        KvmProbe.of(KVM, new Fake(true, true, 994, true)).probe());
  }

  @Test
  void noDeviceIsNoKvm() {
    assertEquals(Optional.empty(), KvmProbe.of(KVM, new Fake(false, true, 994, true)).probe());
  }

  @Test
  void aPathThatIsNotACharacterDeviceIsNoKvm() {
    assertEquals(Optional.empty(), KvmProbe.of(KVM, new Fake(true, false, 994, true)).probe());
  }

  @Test
  void aDeviceTheRunnerCannotOpenReadWriteIsNoKvm() {
    assertEquals(Optional.empty(), KvmProbe.of(KVM, new Fake(true, true, 994, false)).probe());
  }

  @Test
  void aReadThatFailsIsNoKvmAndNeverThrows() {
    assertEquals(Optional.empty(), KvmProbe.of(KVM, failing()).probe());
  }

  private static KvmProbe.Filesystem failing() {
    return new KvmProbe.Filesystem() {
      @Override
      public boolean exists(Path path) {
        return true;
      }

      @Override
      public boolean characterDevice(Path path) throws IOException {
        throw new IOException("unix attributes unreadable");
      }

      @Override
      public int gid(Path path) {
        return 0;
      }

      @Override
      public void openReadWrite(Path path) {}
    };
  }

  @Test
  void theRealFilesystemTellsACharacterDeviceFromAFileAndFromNothing(@TempDir Path dir)
      throws IOException {
    // /dev/null: a character device every Linux opens read-write for everyone
    Path devNull = Path.of("/dev/null");
    Optional<KvmProbe.Device> device = KvmProbe.of(devNull, KvmProbe.Filesystem.REAL).probe();
    assertTrue(device.isPresent(), "/dev/null is a usable character device");
    assertEquals("/dev/null", device.get().path());
    assertEquals(
        (int) (Integer) Files.getAttribute(devNull, "unix:gid"), device.get().gid());

    Path file = Files.writeString(dir.resolve("kvm"), "");
    assertEquals(Optional.empty(), KvmProbe.of(file, KvmProbe.Filesystem.REAL).probe());
    assertEquals(
        Optional.empty(), KvmProbe.of(dir.resolve("absent"), KvmProbe.Filesystem.REAL).probe());
  }
}
