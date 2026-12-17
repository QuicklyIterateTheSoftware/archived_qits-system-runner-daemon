package eu.wohlben.qits.systemrunner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * The removed CI slot type's caches are no lease's and go from the node (qits-4010), and a lease
 * that mounts no volume keeps the mounts hash it had: an image build running when the runner is
 * upgraded must read as current, not be stopped and recreated mid-build.
 */
class TargetVolumesTest {

  private final TargetVolumes volumes =
      new TargetVolumes(SystemRunnerIdentity.IDENTITY, "r1", ExternalVolumes.NONE);

  /** qits-3463, qits-4010: every CI cache the runner ever made is one it removes. */
  @Test
  void theRetiredCiCachesAreRemovedAndNeverALeasesNodeVolume() {
    assertEquals(
        java.util.List.of(
            "qits-system-runner-ci-git-r1",
            "qits-system-runner-ci-daemon-r1",
            "qits-system-runner-ci-m2-r1",
            "qits-system-runner-ci-pnpm-r1",
            "qits-system-runner-ci-gomod-r1"),
        volumes.retiredCiCaches());
    SlotPolicy.Mounts mounts = volumes.mounts("w");
    assertEquals(volumes.m2(), mounts.m2());
    assertEquals(volumes.pnpm(), mounts.pnpm());
    assertEquals(volumes.nodeGit(), mounts.nodeGit());
    for (String old : volumes.retiredCiCaches()) {
      assertFalse(volumes.owned().contains(old), "never an agent type's node volume");
    }
  }

  /** Pinned to the value the removed CI branch hashed, before ci-daemon (qits-1809) existed. */
  @Test
  void aLeaseWithoutVolumesKeepsTheMountsHashItHad() {
    assertEquals("60f91fff36f9", volumes.mountsHash(SlotPolicy.IMAGE_BUILD_GIT, null));
  }

  /**
   * qits-3003: the git routing volume is the runner's own, in every lease's mounts, and outside the
   * agent types' mounts hash — a lease running at the upgrade gains it at its next recreate rather
   * than being stopped for it.
   */
  @Test
  void theGitRoutingVolumeIsInTheMountsAndNotInTheMountsHash() throws Exception {
    assertEquals("qits-system-runner-node-git-r1", volumes.nodeGit());
    assertEquals(volumes.nodeGit(), volumes.mounts("w").nodeGit());
    String before =
        String.join("\n", "w", volumes.credential(), volumes.m2(), volumes.pnpm());
    byte[] digest =
        MessageDigest.getInstance("SHA-256").digest(before.getBytes(StandardCharsets.UTF_8));
    assertEquals(
        HexFormat.of().formatHex(digest, 0, 6), volumes.mountsHash(SlotPolicy.WORKSPACE, "w"));
  }

  @Test
  void dockersWordsForAMissingVolumeAreAbsent() {
    assertTrue(
        TargetVolumes.absent(
            "Error response from daemon: volume qits-system-runner-mirror-state-d2616b57 not"
                + " found"));
    assertTrue(TargetVolumes.absent("Error: No such volume: qits-system-runner-m2-d2616b57"));
    assertFalse(TargetVolumes.absent("Error response from daemon: volume is in use - [abc]"));
    assertFalse(TargetVolumes.absent("Error response from daemon: image not found"));
  }
}
