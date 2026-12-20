package eu.wohlben.qits.systemrunner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.runner.toolkit.RunnerDocker;
import eu.wohlben.qits.runner.toolkit.RunnerIdentity;
import eu.wohlben.qits.runner.toolkit.testing.FakeDocker;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link PullRoom} (qits-4266): a speculative pull is not started when the free disk less the
 * image's estimated size would fall below the reserve, the larger of a byte figure and a share of
 * the disk.
 */
class PullRoomTest {

  private static final RunnerIdentity IDENTITY = SystemRunnerIdentity.IDENTITY;
  private static final long GIB = PullRoom.GIB;
  private static final String REGISTRY = "registry.example:5000/qits/";
  private static final String NEW_WS = REGISTRY + "workspace:2026.1220.2";

  @TempDir Path dockerDir;

  @Test
  void theReserveReadsBytesASharePairsOfBothAndZeroAndRefusesNonsense() {
    assertEquals(
        Optional.of(new PullRoom.Reserve(20 * GIB, 15)), PullRoom.Reserve.read("20GiB,15%"));
    assertEquals(Optional.of(new PullRoom.Reserve(30 * GIB, 0)), PullRoom.Reserve.read("30G"));
    assertEquals(Optional.of(new PullRoom.Reserve(0, 10)), PullRoom.Reserve.read(" 10 % "));
    assertEquals(
        Optional.of(new PullRoom.Reserve(512L * 1024 * 1024, 0)), PullRoom.Reserve.read("512MiB"));
    assertEquals(Optional.of(new PullRoom.Reserve(0, 0)), PullRoom.Reserve.read("0"));
    assertTrue(PullRoom.Reserve.read("0").orElseThrow().off());
    assertEquals(Optional.empty(), PullRoom.Reserve.read("lots"));
    assertEquals(Optional.empty(), PullRoom.Reserve.read("120%"));
    assertEquals(Optional.empty(), PullRoom.Reserve.read("20GiB,"));

    assertEquals(
        PullRoom.DEFAULT_RESERVE, PullRoom.Reserve.parse(IDENTITY, Map.<String, String>of()::get));
    assertEquals(
        PullRoom.DEFAULT_RESERVE,
        PullRoom.Reserve.parse(IDENTITY, Map.of(IDENTITY.env("PULL_RESERVE"), "plenty")::get));
    assertEquals(
        new PullRoom.Reserve(0, 25),
        PullRoom.Reserve.parse(IDENTITY, Map.of(IDENTITY.env("PULL_RESERVE"), "25%")::get));
  }

  @Test
  void theReserveIsTheLargerOfItsBytesAndItsShareOfTheDisk() {
    PullRoom.Reserve reserve = PullRoom.DEFAULT_RESERVE;
    assertEquals(20 * GIB, reserve.of(100 * GIB), "15% of 100 GiB is less than 20 GiB");
    assertEquals((long) (150 * GIB * 0.15), reserve.of(150 * GIB), "the platform host");
  }

  /** The platform host on 2026-12-20: 150 GiB, 34.5 GiB free, a 4.4 GB slot image. */
  @Test
  void aPullThatWouldLeaveLessThanTheReserveIsRefusedAndOneThatFitsIsAdmitted() {
    AtomicLong free = new AtomicLong(34 * GIB);
    PullRoom room = room(free, 150 * GIB, OptionalLong.of(4_400_000_000L));

    assertEquals(Optional.empty(), room.refusal(NEW_WS), "34 - 4.1 GiB leaves more than 22.5");
    assertTrue(room.admits(NEW_WS));

    free.set(25 * GIB);
    Optional<String> why = room.refusal(NEW_WS);
    assertTrue(why.isPresent(), "25 - 4.1 GiB leaves less than 22.5");
    assertEquals(
        "25.0 GiB free of 150.0 GiB, less about 4.1 GiB for the image, leaves 20.9 GiB, below the"
            + " pull reserve of 22.5 GiB (20.0 GiB or 15%)",
        why.get());
    assertFalse(room.admits(NEW_WS));
    assertFalse(room.admits(NEW_WS), "refused for as long as it does not fit");

    free.set(40 * GIB);
    assertTrue(room.admits(NEW_WS), "admitted again once the disk has room");
  }

  @Test
  void anImageWithNothingOfItsRepositoryHereCountsAsTheUnknownSize() {
    PullRoom room = room(new AtomicLong(24 * GIB), 100 * GIB, OptionalLong.empty());
    assertTrue(room.refusal(NEW_WS).isPresent(), "24 - 5 GiB leaves less than 20 GiB");
    PullRoom roomy = room(new AtomicLong(24 * GIB), 100 * GIB, OptionalLong.of(GIB));
    assertEquals(Optional.empty(), roomy.refusal(NEW_WS));
  }

  @Test
  void anUnreadableDiskOrAnOffReserveRefusesNothing() {
    PullRoom blind =
        new PullRoom(
            new PullRoom.Disk() {
              @Override
              public OptionalLong free() {
                return OptionalLong.empty();
              }

              @Override
              public OptionalLong total() {
                return OptionalLong.empty();
              }
            },
            image -> OptionalLong.of(100 * GIB),
            PullRoom.DEFAULT_RESERVE);
    assertTrue(blind.admits(NEW_WS));

    PullRoom off =
        new PullRoom(
            disk(new AtomicLong(1), 100 * GIB),
            image -> OptionalLong.of(100 * GIB),
            PullRoom.Reserve.OFF);
    assertTrue(off.admits(NEW_WS));
  }

  @Test
  @EnabledOnOs(OS.LINUX)
  void theSizeIsTheLargestTaggedImageOfTheSameRepositoryOnTheNode() throws Exception {
    FakeDocker docker = new FakeDocker(dockerDir);
    docker.answer(
        "image-ls",
        0,
        String.join(
                "\n",
                REGISTRY + "workspace:2026.1219.1",
                REGISTRY + "workspace:2026.1220.1",
                REGISTRY + "workspace:<none>",
                REGISTRY + "workspaces:1",
                REGISTRY + "project-agent:2026.1220.1")
            + "\n",
        "");
    docker.answerFor("image-inspect", REGISTRY + "workspace:2026.1219.1", 0, "4300000000\n", "");
    docker.answerFor("image-inspect", REGISTRY + "workspace:2026.1220.1", 0, "4400000000\n", "");
    docker.answerFor("image-inspect", REGISTRY + "workspaces:1", 0, "9900000000\n", "");
    RunnerDocker runner = new RunnerDocker(IDENTITY, docker.binary(), Duration.ofSeconds(10));

    assertEquals(OptionalLong.of(4_400_000_000L), PullRoom.sizeOfRepository(runner, NEW_WS));
    assertEquals(
        OptionalLong.empty(),
        PullRoom.sizeOfRepository(runner, REGISTRY + "build-images/release-tools:1"));
  }

  private static PullRoom room(AtomicLong free, long total, OptionalLong size) {
    return new PullRoom(disk(free, total), image -> size, PullRoom.DEFAULT_RESERVE);
  }

  private static PullRoom.Disk disk(AtomicLong free, long total) {
    return new PullRoom.Disk() {
      @Override
      public OptionalLong free() {
        return OptionalLong.of(free.get());
      }

      @Override
      public OptionalLong total() {
        return OptionalLong.of(total);
      }
    };
  }
}
