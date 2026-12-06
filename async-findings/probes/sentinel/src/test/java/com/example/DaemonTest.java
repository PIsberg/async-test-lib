package com.example;

import se.deversity.asynctest.AsyncTest;

/** Control for the thread-leak line: a process-wide daemon thread started by a static initializer on first use. */
class DaemonTest {
    static final class Clock {
        static volatile long now;

        static {
            var ticker = new Thread(() -> {
                while (true) {
                    now = System.currentTimeMillis();
                    try {
                        Thread.sleep(1);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            }, "clock-tick-thread");
            ticker.setDaemon(true);
            ticker.start();
        }

        static long millis() {
            return now;
        }
    }

    @AsyncTest(threads = 2, invocations = 5, detectAll = true)
    void readTheClock() {
        Clock.millis();
    }
}
