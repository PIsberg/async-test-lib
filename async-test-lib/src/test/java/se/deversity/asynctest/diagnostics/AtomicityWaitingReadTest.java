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
    private static final int NO_TAG = Integer.MIN_VALUE;
    private static final String FIELD = "Lock.serving";

    private final AtomicityValidator validator = new AtomicityValidator();
    private final Object owner = new Object();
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
        validator.recordFieldAccessUnderLocks(FIELD, null, write, Thread.currentThread().threadId(), 0L, 0, 0, true, tag,
                System.identityHashCode(owner), 0, owner, HappensBefore.current(), 0L);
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
    @DisplayName("a look after the wait that another store overtakes is a check gone stale")
    void aLookAfterTheWaitIsReported() throws Exception {
        read(second, WAITING_READ);
        read(second, NO_TAG);
        write(first, 1);
        write(second, 2);

        assertTrue(validator.analyzeAtomicity().hasIssues(), "the store of the first came between the look and the store");
    }
}
