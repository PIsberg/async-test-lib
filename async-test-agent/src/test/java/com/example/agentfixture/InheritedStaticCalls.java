package com.example.agentfixture;

import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/** Calls of a static method of a JDK class from a subclass, which javac writes with the subclass as the owner. */
public final class InheritedStaticCalls {

    private InheritedStaticCalls() {
    }

    /** A sleep, as a reference. */
    public interface Nap {
        void take(long millis) throws InterruptedException;
    }

    /** Sleeps as a {@code Thread} does. */
    public static class Worker extends Thread {
        public static void nap() throws InterruptedException {
            sleep(1);
        }

        public static Nap napLater() {
            return Worker::sleep;
        }
    }

    /** Has a {@code sleep} of its own. */
    public static class Sleepless extends Thread {
        public static int asked;

        public static void sleep(long millis) {
            asked++;
        }

        public static void nap() {
            sleep(1);
        }
    }

    /** Inherits that one. */
    public static class SleeplessToo extends Sleepless {
        public static void nap() {
            sleep(1);
        }
    }

    /** Has a {@code sleep} of its own beside the one it inherits. */
    public static class HalfSleepless extends Thread {
        public static int asked;

        public static void sleep(long millis) {
            asked++;
        }

        public static void sleep(String how) {
            asked++;
        }

        public static void nap() throws InterruptedException {
            sleep(1, 0);
            sleep(1);
        }
    }

    /** Has a {@code sleep} that takes something else. */
    public static class Sleeper extends Thread {
        public static void sleep(String how) {
        }

        public static void nap() throws InterruptedException {
            sleep(1);
        }
    }

    /** Starts work as a {@code CompletableFuture} does. */
    public static class Promise extends CompletableFuture<Integer> {
        public static CompletableFuture<Integer> later(Supplier<Integer> work) {
            return supplyAsync(work);
        }
    }
}
