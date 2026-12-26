package io.github.aglibs.lathe.server;

import java.util.Optional;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * How many whole-module test runs go on at once, over every call of the server: a few side by side,
 * or one alone. Each is a JVM of the build's own size, and two modules may want the same port or
 * file, which the build, running them in turn, never sees.
 */
final class ModuleRunSlots {

  private final int slots;
  private final Semaphore free;
  private final Object lock = new Object();
  private int running;
  private long started;

  ModuleRunSlots(final int slots) {
    this.slots = slots;
    // Fair, so a run alone is not passed by for ever.
    this.free = new Semaphore(slots, true);
  }

  // A run's answer, and whether another module's run overlapped it.
  record Ran<T>(T value, boolean besideOthers) {}

  // Empty when no slot came free in time.
  <T> Optional<Ran<T>> beside(final long waitNanos, final Supplier<T> run) {
    return within(1, waitNanos, run);
  }

  <T> Optional<Ran<T>> alone(final long waitNanos, final Supplier<T> run) {
    return within(slots, waitNanos, run);
  }

  private <T> Optional<Ran<T>> within(
      final int permits, final long waitNanos, final Supplier<T> run) {
    try {
      if (!free.tryAcquire(permits, waitNanos, TimeUnit.NANOSECONDS)) {
        return Optional.empty();
      }
    } catch (final InterruptedException e) {
      Thread.currentThread().interrupt();
      return Optional.empty();
    }

    final boolean othersAtStart;
    final long startedBefore;
    synchronized (lock) {
      othersAtStart = running > 0;
      running++;
      started++;
      startedBefore = started;
    }

    try {
      final T value = run.get();
      synchronized (lock) {
        return Optional.of(new Ran<>(value, othersAtStart || started > startedBefore));
      }
    } finally {
      synchronized (lock) {
        running--;
      }

      free.release(permits);
    }
  }
}
