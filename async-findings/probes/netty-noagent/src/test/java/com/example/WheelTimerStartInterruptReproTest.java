package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.netty.util.HashedWheelTimer;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * Plain repro, no agent: a caller whose interrupt flag is set schedules the first task on a fresh
 * HashedWheelTimer. newTimeout() starts the worker and waits for it in start(); that wait's
 * InterruptedException is ignored, so the caller comes back with its flag cleared.
 */
class WheelTimerStartInterruptReproTest {
    @Test
    void newTimeoutKeepsTheCallersInterrupt() {
        int lost = 0;
        int attempts = 50;
        for (int i = 0; i < attempts; i++) {
            HashedWheelTimer timer = new HashedWheelTimer(1, TimeUnit.MILLISECONDS);
            try {
                Thread.currentThread().interrupt();
                timer.newTimeout(t -> { }, 10, TimeUnit.MILLISECONDS);
                if (!Thread.interrupted()) {   // reads and clears, ready for the next attempt
                    lost++;
                }
            } finally {
                timer.stop();
            }
        }
        assertEquals(0, lost, "attempts (of " + attempts + ") where newTimeout() cleared the caller's interrupt flag");
    }
}
