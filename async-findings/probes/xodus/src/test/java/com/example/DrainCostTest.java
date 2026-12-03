package com.example;

import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import se.deversity.asynctest.AsyncTest;

/**
 * No Xodus. Each body makes and drops 2000 short-lived objects, writing a field of each. With
 * "shared" the first 200 writes of a body also go to fields of one object all threads of the round
 * share, whose records the library has to keep. Prints the wall time of the whole run.
 */
class DrainCostTest {
    static final class Box {
        int a;
        int b;
    }

    abstract static class Subject {
        final boolean shared;
        final AtomicInteger bodies = new AtomicInteger();
        final java.util.concurrent.ConcurrentHashMap<Integer, Box> perRound = new java.util.concurrent.ConcurrentHashMap<>();
        long begin;
        static volatile int sink;

        Subject(boolean shared) {
            this.shared = shared;
        }

        @BeforeEach
        void time() {
            begin = System.nanoTime();
        }

        @AfterEach
        void report() {
            System.out.println("PROBE " + getClass().getSimpleName() + " bodies=" + bodies + " ms=" + (System.nanoTime() - begin) / 1_000_000);
        }

        void work() {
            int n = bodies.getAndIncrement();
            Box common = perRound.computeIfAbsent(n / 8, k -> new Box());
            for (int i = 0; i < 2000; i++) {
                Box own = new Box();
                own.a = i;
                own.b = own.a + 1;
                sink = own.b;
                if (shared && i % 10 == 0) common.a = i;
            }
        }
    }

    @Nested
    class Confined50 extends Subject {
        Confined50() { super(false); }

        @AsyncTest(threads = 8, invocations = 50, detectAll = true, timeoutMs = 900_000)
        void body() {
            work();
        }
    }
    @Nested
    class Confined100 extends Subject {
        Confined100() { super(false); }

        @AsyncTest(threads = 8, invocations = 100, detectAll = true, timeoutMs = 900_000)
        void body() {
            work();
        }
    }
    @Nested
    class Confined200 extends Subject {
        Confined200() { super(false); }

        @AsyncTest(threads = 8, invocations = 200, detectAll = true, timeoutMs = 900_000)
        void body() {
            work();
        }
    }
    @Nested
    class Shared50 extends Subject {
        Shared50() { super(true); }

        @AsyncTest(threads = 8, invocations = 50, detectAll = true, timeoutMs = 900_000)
        void body() {
            work();
        }
    }
    @Nested
    class Shared100 extends Subject {
        Shared100() { super(true); }

        @AsyncTest(threads = 8, invocations = 100, detectAll = true, timeoutMs = 900_000)
        void body() {
            work();
        }
    }
    @Nested
    class Shared200 extends Subject {
        Shared200() { super(true); }

        @AsyncTest(threads = 8, invocations = 200, detectAll = true, timeoutMs = 900_000)
        void body() {
            work();
        }
    }
}
