package se.deversity.asynctest.agent;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Which thread is weaving a class is told by the thread's id, never by its own code (#2382). */
class TransformingThreadsTest {

    /** A thread that is the same as every other of its kind, by what it says itself. */
    private static final class LikeTheOthers extends Thread {

        LikeTheOthers(Runnable work) {
            super(work);
        }

        @Override
        public int hashCode() {
            return 1;
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof LikeTheOthers;
        }
    }

    @Test
    @DisplayName("a thread that is weaving a class weaves no other meanwhile, and does again after")
    void oneAtATime() {
        TransformingThreads threads = new TransformingThreads();

        assertTrue(threads.acquire());
        assertFalse(threads.acquire(), "a class loaded for the weaving itself is left alone");
        threads.release();
        assertTrue(threads.acquire());
    }

    @Test
    @DisplayName("a thread that equals one that is weaving a class has its own class woven all the same")
    void threadsThatEqualEachOther() throws InterruptedException {
        TransformingThreads threads = new TransformingThreads();
        AtomicBoolean second = new AtomicBoolean();
        Thread first = new LikeTheOthers(() -> {
            threads.acquire();
            Thread other = new LikeTheOthers(() -> second.set(threads.acquire()));
            other.start();
            try {
                other.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        first.start();
        first.join();

        assertTrue(second.get(), "its class would be left unwoven, and nothing in it seen");
    }
}
