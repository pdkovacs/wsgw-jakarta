package io.github.pdkovacs.wsgw.integration;

import java.time.Duration;
import java.util.concurrent.Semaphore;

/**
 * A semaphore whose permits arrive gradually: none at first, then evenly over {@code rampUp}
 * until there are {@code peak}. Used to ramp up concurrent pushes rather than fire them all at
 * once.
 *
 * <p>Why: over HTTP/1.1 every concurrent push needs its own TCP connection. Thousands of pushes
 * fired at the same instant mean thousands of connection attempts at once; they overflow the
 * gateway's accept queue, the kernel drops the excess SYNs, and the client retransmits them only
 * after 1 s, then 3 s. Each permit handed out can open at most one new TCP connection, so the
 * ramp caps the rate of new connections at {@code peak / rampUp}. Once pushes complete, their
 * HTTP connections are reused, and peak concurrency is the same as without the ramp.
 *
 * <p>The ramp starts when the instance is created.
 */
final class RampedSemaphore implements AutoCloseable {

    private static final Duration STEP = Duration.ofMillis(10);

    private final Semaphore permits = new Semaphore(0);
    private final Thread ramp;
    private volatile int released;

    RampedSemaphore(int peak, Duration rampUp) {
        int steps = (int) Math.max(1, rampUp.dividedBy(STEP));
        this.ramp = Thread.ofVirtual().name("ramp-up").start(() -> {
            try {
                for (int step = 1; step <= steps; step++) {
                    // Cumulative target, so rounding never leaves the last step short of peak
                    int target = (int) ((long) peak * step / steps);
                    permits.release(target - released);
                    released = target;
                    if (step < steps) {
                        Thread.sleep(STEP);
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt(); // close() ends the ramp early
            }
        });
    }

    void acquire() throws InterruptedException {
        permits.acquire();
    }

    void release() {
        permits.release();
    }

    /**
     * Waits until the ramp has finished and every permit has been given back.
     */
    void awaitAllReleased() throws InterruptedException {
        ramp.join();
        permits.acquire(released);
    }

    /**
     * Permits currently held: concurrent pushes in flight.
     */
    int inUse() {
        return released - permits.availablePermits();
    }

    @Override
    public void close() {
        ramp.interrupt();
    }
}
