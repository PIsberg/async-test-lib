package se.deversity.asynctest.diagnostics;

import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A volatile field that several threads write in turns, each after it waited for its own, loses no update (#2292). The reads
 * of the wait find old values, and the agent marks them; one that a store is built on is not marked.
 */
class AtomicityWaitingReadTest {

    /** What the agent sends for a volatile read in a loop that only looks, and for any other access. */
    private static final int WAITING_READ = Integer.MIN_VALUE + 2;
    /** What it sends for a read of a thread field that is only compared with the current thread. */
    private static final int ASKS_FOR_ITSELF = Integer.MIN_VALUE + 3;
    private static final int NO_TAG = Integer.MIN_VALUE;
    private static final String FIELD = "Lock.serving";

    private final AtomicityValidator validator = new AtomicityValidator();
    private final Object owner = new Object();
    private final Object lock = new Object();
    private final ExecutorService first = Executors.newSingleThreadExecutor();
    private final ExecutorService second = Executors.newSingleThreadExecutor();
    private volatile int serving;

    @BeforeEach
    void startARound() {
        validator.markInvocationStart();
    }

    @AfterEach
    void stopTheThreads() {
        first.shutdownNow();
        second.shutdownNow();
    }

    private void access(boolean write, int tag) {
        access(write, tag, true, 0);
    }

    private void access(boolean write, int tag, boolean volatileField, int stored) {
        validator.recordFieldAccessUnderLocks(FIELD, null, write, Thread.currentThread().threadId(), 0L, 0, 0, volatileField, tag,
                System.identityHashCode(owner), stored, owner, HappensBefore.current(), 0L);
    }

    /** {@code holder == Thread.currentThread()} on a plain field. */
    private void asks(ExecutorService thread) throws Exception {
        thread.submit(() -> access(false, ASKS_FOR_ITSELF, false, System.identityHashCode(Thread.currentThread())))
                .get(10, TimeUnit.SECONDS);
    }

    /** {@code holder = stored} on a plain field, after whoever let go of the lock last, and the lock let go of after it. */
    private void names(ExecutorService thread, Object stored) throws Exception {
        thread.submit(() -> {
            HappensBefore.acquire(lock);
            access(true, NO_TAG, false, System.identityHashCode(stored));
            HappensBefore.release(lock);
        }).get(10, TimeUnit.SECONDS);
    }

    private static Thread threadOf(ExecutorService executor) throws Exception {
        return executor.submit(Thread::currentThread).get(10, TimeUnit.SECONDS);
    }

    /** A woven volatile read: recorded, made, and then ordered after the store it saw. */
    private void read(ExecutorService thread, int tag) throws Exception {
        thread.submit(() -> {
            access(false, tag);
            HappensBefore.acquireVolatile(owner, FIELD, serving);
        }).get(10, TimeUnit.SECONDS);
    }

    /** A woven volatile store: recorded, published, and made. */
    private void write(ExecutorService thread, int value) throws Exception {
        thread.submit(() -> {
            access(true, NO_TAG);
            HappensBefore.releaseVolatile(owner, FIELD, value);
            serving = value;
        }).get(10, TimeUnit.SECONDS);
    }

    @Test
    @DisplayName("whoever waited for its turn and then stores loses nothing")
    void turnsAreSilent() throws Exception {
        read(second, WAITING_READ);
        read(first, NO_TAG);
        write(first, 1);
        read(second, WAITING_READ);
        read(second, NO_TAG);
        write(second, 2);

        assertFalse(validator.analyzeAtomicity().hasIssues(), "the second wrote after the first, whatever it saw before");
        assertEquals(Map.of("volatileTurns", 1), validator.verdictCounts(FIELD));
    }

    @Test
    @DisplayName("a read that found an old value and is not one of a wait may be what the store is built on")
    void theSameReadsOutsideAWaitAreReported() throws Exception {
        read(second, NO_TAG);
        read(first, NO_TAG);
        write(first, 1);
        read(second, NO_TAG);
        write(second, 2);

        assertTrue(validator.analyzeAtomicity().hasIssues(), "the second may store what it made of the old value");
    }

    @Test
    @DisplayName("two threads that end their wait at the same value both store: a flag taken twice")
    void theSameTurnTakenTwiceIsReported() throws Exception {
        read(first, WAITING_READ);
        read(second, WAITING_READ);
        write(first, 1);
        write(second, 1);

        assertTrue(validator.analyzeAtomicity().hasIssues(), "nothing orders the two stores");
    }

    @Test
    @DisplayName("whoever asks whether a lock's plain owner is itself gets the right answer whatever the owner stores")
    void aQuestionOfItselfIsSilent() throws Exception {
        asks(second);
        names(first, threadOf(first));
        asks(second);
        names(first, null);
        names(second, threadOf(second));
        asks(first);
        names(second, null);

        assertFalse(validator.analyzeAtomicity().hasIssues(), "no store of the other's could name the one who asks");
        assertEquals(Map.of("ownerAsked", 1), validator.verdictCounts(FIELD));
    }

    @Test
    @DisplayName("a store by another thread that names the one who asks decides the answer")
    void aQuestionAnotherThreadAnswersIsReported() throws Exception {
        asks(second);
        names(first, threadOf(first));
        names(first, threadOf(second));

        assertTrue(validator.analyzeAtomicity().hasIssues(), "the plain store of the first tells the second it is the owner");
    }

    @Test
    @DisplayName("two owners that nothing orders are reported, whatever they asked before")
    void twoOwnersAreReported() throws Exception {
        asks(first);
        asks(second);
        for (ExecutorService thread : java.util.List.of(first, second)) {
            thread.submit(() -> access(true, NO_TAG, false, System.identityHashCode(Thread.currentThread())))
                    .get(10, TimeUnit.SECONDS);
        }

        assertTrue(validator.analyzeAtomicity().hasIssues(), "each found it was not the owner and became it");
    }

    @Test
    @DisplayName("a look after the wait that another store overtakes is a check gone stale")
    void aLookAfterTheWaitIsReported() throws Exception {
        read(second, WAITING_READ);
        read(second, NO_TAG);
        write(first, 1);
        write(second, 2);

        assertTrue(validator.analyzeAtomicity().hasIssues(), "the store of the first came between the look and the store");
    }
}
