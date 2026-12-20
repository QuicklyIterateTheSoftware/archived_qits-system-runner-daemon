package eu.wohlben.qits.systemrunner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * {@link ImagePulls}' account of a running pull (qits-1693): when it started, the {@code STARTING}
 * words that stay the same for the whole pull, and the once-a-minute progress lines; and the pause
 * after a failed pull (qits-3604).
 */
class ImagePullsTest {

  private static final String IMAGE = "registry.example:5000/qits/ci-slot:2026.1027.1";
  private static final Instant STARTED = Instant.parse("2026-10-27T19:55:49.123Z");

  private final ExecutorService executor = Executors.newCachedThreadPool();
  private final ExecutorService warmExecutor = Executors.newSingleThreadExecutor();
  private final Semaphore settled = new Semaphore(0);
  private final MovingClock clock = new MovingClock(STARTED);
  private final ImagePulls pulls =
      new ImagePulls(executor, warmExecutor, settled::release, clock);

  @AfterEach
  void tearDown() {
    executor.shutdownNow();
    warmExecutor.shutdownNow();
  }

  @Test
  void aRunningPullSaysSinceWhenInWordsThatNeverChangeAndNothingOnceItLands() throws Exception {
    CountDownLatch release = new CountDownLatch(1);
    Supplier<Optional<String>> pull = blocking(release, Optional.empty());

    ImagePulls.Status first = pulls.status(IMAGE, pull);
    assertTrue(first.pulling(), first::toString);
    assertEquals("pulling " + IMAGE + " since 2026-10-27T19:55:49Z", first.detail());
    assertEquals(Optional.of(STARTED), pulls.pullingSince(IMAGE));

    clock.now = STARTED.plusSeconds(95);
    ImagePulls.Status later = pulls.status(IMAGE, pull);
    assertEquals(first, later, "the same words for the whole pull");
    assertEquals(Optional.of(STARTED), pulls.pullingSince(IMAGE));
    assertEquals(
        List.of("system-runner still pulls " + IMAGE + " (83.4s)"),
        pulls.stillPulling(STARTED.plusMillis(83_400)));

    release.countDown();
    assertTrue(settled.tryAcquire(10, TimeUnit.SECONDS), "the pull settled");
    assertEquals(Optional.empty(), pulls.pullingSince(IMAGE));
    assertEquals(List.of(), pulls.stillPulling(clock.instant()));
    assertEquals(ImagePulls.Status.READY, pulls.status(IMAGE, pull));
  }

  @Test
  void aWarmPullIsNamedAsOneInTheProgressLines() throws Exception {
    CountDownLatch release = new CountDownLatch(1);
    pulls.warm(IMAGE, blocking(release, Optional.empty()));

    assertEquals(Optional.of(STARTED), pulls.pullingSince(IMAGE));
    assertEquals(
        List.of("system-runner still pulls warm image " + IMAGE + " (120.0s)"),
        pulls.stillPulling(STARTED.plus(Duration.ofMinutes(2))));
    release.countDown();
  }

  @Test
  void aPullThatDidNotAnswerInTimeIsFailedWithThoseWords() throws Exception {
    String deadline = "docker pull " + IMAGE + " did not answer within 1s";
    Supplier<Optional<String>> pull = () -> Optional.of(deadline);

    assertTrue(pulls.status(IMAGE, pull).pulling());
    assertTrue(settled.tryAcquire(10, TimeUnit.SECONDS), "the pull settled");
    assertEquals(Optional.empty(), pulls.pullingSince(IMAGE));
    assertEquals(
        ImagePulls.Status.failed(deadline + " (next pull after 2026-10-27T19:56:19Z)"),
        pulls.status(IMAGE, pull));
  }

  // ---- the pause after a failed pull (qits-3604) ------------------------------------------------

  private static final String REFUSED = "Error response from daemon: connection refused";

  private final AtomicInteger calls = new AtomicInteger();
  private final AtomicReference<Optional<String>> outcome =
      new AtomicReference<>(Optional.of(REFUSED));
  private final Supplier<Optional<String>> counted =
      () -> {
        calls.incrementAndGet();
        return outcome.get();
      };

  @Test
  void aFailedPullIsNotPulledAgainByTheEstatesInsideItsPause() throws Exception {
    assertTrue(pulls.status(IMAGE, counted).pulling());
    settle();
    ImagePulls.Status first = pulls.status(IMAGE, counted);
    assertEquals(
        ImagePulls.Status.failed(REFUSED + " (next pull after 2026-10-27T19:56:19Z)"), first);

    for (int i = 0; i < 10; i++) {
      clock.now = STARTED.plusSeconds(i * 3L);
      pulls.retryReported();
      ImagePulls.Status again = pulls.status(IMAGE, counted);
      assertEquals(first, again, "the same words for the whole pause");
      assertTrue(again.detail().contains("next pull after"), again::toString);
    }
    assertEquals(1, calls.get(), "one pull for ten estates inside the pause");

    clock.now = STARTED.plusSeconds(30);
    pulls.retryReported();
    assertTrue(pulls.status(IMAGE, counted).pulling(), "the first estate after the pause pulls");
    settle();
    assertEquals(2, calls.get());
  }

  @Test
  void thePauseDoublesWithEveryFailureInARowUpToFiveMinutes() throws Exception {
    assertTrue(pulls.status(IMAGE, counted).pulling());
    settle();
    int expected = 1;
    for (long seconds : new long[] {30, 60, 120, 240, 300, 300}) {
      assertPausedFor(Duration.ofSeconds(seconds), ++expected);
    }
  }

  @Test
  void aSuccessfulPullStartsThePauseAfresh() throws Exception {
    assertTrue(pulls.status(IMAGE, counted).pulling());
    settle();
    assertPausedFor(Duration.ofSeconds(30), 2);
    assertPausedFor(Duration.ofSeconds(60), 3);

    // A convergence reports the third failure; the pull after its 120 s pause succeeds.
    assertTrue(pulls.status(IMAGE, counted).failed());
    clock.now = clock.now.plusSeconds(120);
    outcome.set(Optional.empty());
    pulls.retryReported();
    assertTrue(pulls.status(IMAGE, counted).pulling());
    settle();
    assertEquals(ImagePulls.Status.READY, pulls.status(IMAGE, counted));

    // The image goes missing again and the next pull fails: 30 s, not 240.
    outcome.set(Optional.of(REFUSED));
    pulls.retryReported();
    assertTrue(pulls.status(IMAGE, counted).pulling());
    settle();
    assertEquals(5, calls.get());
    assertPausedFor(Duration.ofSeconds(30), 6);
  }

  @Test
  void aFailedWarmPullIsPausedForEstatesReconnectsAndLeasesAlike() throws Exception {
    pulls.warm(IMAGE, counted);
    awaitIdle();
    assertEquals(1, calls.get());

    for (int i = 0; i < 5; i++) {
      clock.now = STARTED.plusSeconds(i * 5L);
      pulls.retryReported();
      pulls.warm(IMAGE, counted);
    }
    pulls.newSession();
    pulls.retryWarm();
    pulls.warm(IMAGE, counted);
    awaitIdle();
    assertEquals(1, calls.get(), "no warm pull inside the pause");

    ImagePulls.Status lease = pulls.status(IMAGE, counted);
    assertEquals(
        ImagePulls.Status.failed(REFUSED + " (next pull after 2026-10-27T19:56:19Z)"), lease);
    assertEquals(lease, pulls.status(IMAGE, counted), "the same words for the whole pause");
    assertEquals(1, calls.get(), "a lease does not pull a paused image either");

    // Past the pause a lease starts its own pull, as before.
    clock.now = STARTED.plusSeconds(30);
    pulls.retryReported();
    assertTrue(pulls.status(IMAGE, counted).pulling());
    settle();
    assertEquals(2, calls.get());
  }

  @Test
  void aFailedWarmPullIsWarmedAgainOnlyAfterItsPause() throws Exception {
    pulls.warm(IMAGE, counted);
    awaitIdle();
    clock.now = STARTED.plusSeconds(29);
    pulls.newSession();
    pulls.retryWarm();
    pulls.warm(IMAGE, counted);
    awaitIdle();
    assertEquals(1, calls.get());

    clock.now = STARTED.plusSeconds(30);
    pulls.retryWarm();
    pulls.warm(IMAGE, counted);
    awaitIdle();
    assertEquals(2, calls.get(), "a reconnect after the pause warms it again");
  }

  @Test
  void aPrefetchInsideThePauseStartsNoPull() throws Exception {
    assertTrue(pulls.status(IMAGE, counted).pulling());
    settle();
    pulls.prefetch(IMAGE, counted);
    assertTrue(pulls.status(IMAGE, counted).failed(), "a convergence reports it");
    clock.now = STARTED.plusSeconds(29);
    pulls.retryReported();
    pulls.prefetch(IMAGE, counted);
    awaitIdle();
    assertEquals(1, calls.get(), "no pre-pull inside the pause");

    clock.now = STARTED.plusSeconds(30);
    pulls.retryReported();
    pulls.prefetch(IMAGE, counted);
    settle();
    assertEquals(2, calls.get());
  }

  @Test
  void zeroPausesTryAgainAtTheNextEstate() throws Exception {
    ImagePulls eager =
        new ImagePulls(
            executor, warmExecutor, settled::release, clock, Duration.ZERO, Duration.ZERO);
    assertTrue(eager.status(IMAGE, counted).pulling());
    settle();
    assertTrue(eager.status(IMAGE, counted).failed());
    eager.retryReported();
    assertTrue(eager.status(IMAGE, counted).pulling());
    settle();
    assertEquals(2, calls.get());
  }

  /**
   * The image failed at {@code clock.now}: one second before the pause is over an estate pulls
   * nothing, and the lease is FAILED saying when; at its end an estate starts pull {@code
   * expected}, which fails again.
   */
  private void assertPausedFor(Duration pause, int expected) throws Exception {
    Instant failedAt = clock.now;
    Instant retryAt = failedAt.plus(pause);
    clock.now = retryAt.minusSeconds(1);
    pulls.retryReported();
    ImagePulls.Status paused = pulls.status(IMAGE, counted);
    assertEquals(
        ImagePulls.Status.failed(
            REFUSED + " (next pull after " + retryAt.truncatedTo(ChronoUnit.SECONDS) + ")"),
        paused,
        "paused for " + pause);
    assertEquals(expected - 1, calls.get(), "no pull inside a pause of " + pause);

    clock.now = retryAt;
    pulls.retryReported();
    assertTrue(pulls.status(IMAGE, counted).pulling(), "pulled again after " + pause);
    settle();
    assertEquals(expected, calls.get());
  }

  /**
   * qits-4266: every pull that succeeded, a warm one's included, tells the hook its image, before
   * a lease's convergence runs again; a failed one never does.
   */
  @Test
  void everySuccessfulPullWarmOnesIncludedTellsTheHookAndAFailedOneDoesNot() throws Exception {
    List<String> told = new java.util.concurrent.CopyOnWriteArrayList<>();
    pulls.afterEveryPull(told::add);
    String warm = IMAGE + "-warm";
    String failing = IMAGE + "-failing";

    pulls.status(IMAGE, () -> Optional.empty());
    settle();
    pulls.warm(warm, () -> Optional.empty());
    awaitIdle();
    pulls.status(failing, () -> Optional.of("no such image"));
    settle();

    assertEquals(List.of(IMAGE, warm), told);
  }

  @Test
  void aHookThatThrowsChangesNothingAboutThePull() throws Exception {
    pulls.afterEveryPull(
        image -> {
          throw new IllegalStateException("boom");
        });
    pulls.status(IMAGE, () -> Optional.empty());
    settle();
    assertEquals(ImagePulls.Status.READY, pulls.status(IMAGE, () -> Optional.empty()));
  }

  private void settle() throws InterruptedException {
    assertTrue(settled.tryAcquire(10, TimeUnit.SECONDS), "the pull settled");
  }

  /** Every pull, a warm one included, has settled. */
  private void awaitIdle() throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (!pulls.stillPulling(clock.instant()).isEmpty()) {
      assertTrue(System.nanoTime() < deadline, "the pulls never settled");
      Thread.sleep(10);
    }
  }

  private static Supplier<Optional<String>> blocking(
      CountDownLatch release, Optional<String> outcome) {
    return () -> {
      try {
        release.await();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      return outcome;
    };
  }

  /** A clock a test moves. */
  private static final class MovingClock extends Clock {
    private volatile Instant now;

    private MovingClock(Instant now) {
      this.now = now;
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return now;
    }
  }
}
