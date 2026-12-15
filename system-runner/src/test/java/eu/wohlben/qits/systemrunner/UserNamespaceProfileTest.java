package eu.wohlben.qits.systemrunner;

import static org.junit.jupiter.api.Assertions.assertEquals;

import eu.wohlben.qits.containers.driver.spec.UserNamespaces;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** qits-3959: the image builder's seccomp profile is the driver's; AppArmor unconfined where on. */
class UserNamespaceProfileTest {

  @TempDir Path state;
  @TempDir Path sys;

  @Test
  void writesTheDriversProfileAndRewritesAnyOther() throws Exception {
    UserNamespaceProfile profile = new UserNamespaceProfile(state, sys.resolve("absent"));
    Path file = state.resolve(UserNamespaceProfile.FILE);

    UserNamespaces nested = profile.get(1001).orElseThrow();
    assertEquals(file.toAbsolutePath().toString(), nested.seccompProfile());
    assertEquals(1001, nested.gid());
    assertEquals(null, nested.appArmorProfile());
    assertEquals(UserNamespaces.SECCOMP_PROFILE, Files.readString(file));

    Files.writeString(file, "{\"defaultAction\":\"SCMP_ACT_ALLOW\"}");
    profile.get(1001);
    assertEquals(UserNamespaces.SECCOMP_PROFILE, Files.readString(file), "never another profile");
    try (var left = Files.list(state)) {
      assertEquals(1, left.count(), "no temporary file stays");
    }
  }

  @Test
  void anAppArmorHostRunsTheBuilderUnconfined() throws Exception {
    Path enabled = Files.writeString(sys.resolve("enabled"), "Y\n");
    UserNamespaceProfile profile = new UserNamespaceProfile(state, enabled);
    assertEquals("unconfined", profile.get(1001).orElseThrow().appArmorProfile());
    assertEquals(UserNamespaces.SECCOMP_PROFILE, Files.readString(state.resolve(UserNamespaceProfile.FILE)));

    Files.writeString(enabled, "N\n");
    assertEquals(null, profile.get(1001).orElseThrow().appArmorProfile(), "the module there but off");
  }

  @Test
  void anUnreadableAppArmorStateCountsAsOn() throws Exception {
    Path dir = Files.createDirectory(sys.resolve("enabled"));
    UserNamespaceProfile profile = new UserNamespaceProfile(state, dir);
    assertEquals("unconfined", profile.get(1001).orElseThrow().appArmorProfile());
  }
}
