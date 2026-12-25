package io.github.aglibs.lathe.server;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

final class ModuleRunSlotsTest {

  // A deadline for a busy machine, not a delay.
  private static final long WAIT = TimeUnit.SECONDS.toNanos(30);

  private final ModuleRunSlots slots = new ModuleRunSlots(2);

  @Test
  void beside_onlyRunThenAnOverlappingOne_saysWhetherOthersRan() throws Exception {
    assertThat(slots.beside(WAIT, () -> "a").orElseThrow().besideOthers()).isFalse();

    final var firstStarted = new CountDownLatch(1);
    final var secondDone = new CountDownLatch(1);
    final var first =
        CompletableFuture.supplyAsync(
            () ->
                slots.beside(
                    WAIT,
                    () -> {
                      firstStarted.countDown();
                      return awaited(secondDone);
                    }));
    firstStarted.await();
    assertThat(slots.beside(WAIT, () -> "b").orElseThrow().besideOthers()).isTrue();
    // Over before the first ends, and still counted as beside it.
    secondDone.countDown();

    assertThat(first.get(30, TimeUnit.SECONDS).orElseThrow().besideOthers()).isTrue();
  }

  @Test
  void alone_anotherStillRunning_waitsAndGivesUpInTime() {
    assertThat(slots.beside(WAIT, () -> slots.alone(1, () -> "alone")).orElseThrow().value())
        .isEmpty();
    assertThat(slots.alone(WAIT, () -> slots.beside(1, () -> "beside")).orElseThrow().value())
        .isEmpty();
    assertThat(slots.alone(WAIT, () -> "alone").orElseThrow().besideOthers()).isFalse();
  }

  private static boolean awaited(final CountDownLatch latch) {
    try {
      return latch.await(30, TimeUnit.SECONDS);
    } catch (final InterruptedException e) {
      throw new IllegalStateException(e);
    }
  }
}
