package com.miller;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public final class AirlineLimiter {
    private final Map<String, Semaphore> slots;

    public AirlineLimiter(Map<String, Integer> limits) {
        Map<String, Semaphore> values = new HashMap<>();

        limits.forEach((airline, limit) -> {
            if (limit == null || limit <= 0) {
                throw new IllegalArgumentException("invalid limit for " + airline);
            }

            values.put(airline, new Semaphore(limit, true));
        });

        slots = Map.copyOf(values);
    }

    public Permit tryAcquire(String airline) {
        Semaphore semaphore = slots(airline);

        return semaphore.tryAcquire() ? new Permit(semaphore) : null;
    }

    public Permit acquireUntil(String airline, long stopNanos) throws InterruptedException {
        Semaphore semaphore = slots(airline);
        long remaining = stopNanos - System.nanoTime();

        if (remaining <= 0 || !semaphore.tryAcquire(remaining, TimeUnit.NANOSECONDS)) {
            return null;
        }

        if (stopNanos - System.nanoTime() <= 0) {
            semaphore.release();
            return null;
        }

        return new Permit(semaphore);
    }

    private Semaphore slots(String airline) {
        Semaphore semaphore = slots.get(airline);
        if (semaphore == null) {
            throw new IllegalArgumentException("unknown airline " + airline);
        }

        return semaphore;
    }

    public static final class Permit implements AutoCloseable {
        private final Semaphore semaphore;
        private final AtomicBoolean released = new AtomicBoolean();

        private Permit(Semaphore semaphore) {
            this.semaphore = semaphore;
        }

        @Override
        public void close() {
            if (released.compareAndSet(false, true)) {
                semaphore.release();
            }
        }
    }
}
