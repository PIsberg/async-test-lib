package com.example.regressions.arrow;

// caught-by #2035: INVARIANT

import com.example.regressions.usefulness.Usefulness;
import org.apache.arrow.memory.ArrowBuf;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.OutOfMemoryException;
import org.apache.arrow.memory.RootAllocator;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static com.example.regressions.arrow.Runs.causeChain;
import static com.example.regressions.arrow.Runs.config;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Apache Arrow Java 20.0.0 {@code arrow-memory-core}: a request the allocator refuses makes other
 * threads' requests that fit fail with {@code OutOfMemoryException} (async-findings report 152,
 * #2035). {@code Accountant.allocate} adds the request to {@code locallyHeldMemory} first, checks the
 * limit after and subtracts on refusal, so until the subtract every other thread sees the refused
 * bytes. With a limit of 1,000 bytes and 100 held, the report saw 367,943 of 16.3 million 64-byte
 * allocations refused (2.2%) on a root allocator.
 *
 * <p>The invariant: a request that fits under the limit is granted. Each round one worker asks for
 * 1,000 bytes {@value #ATTEMPTS} times (always refused, correctly, since 100 bytes are held) while
 * three workers allocate and free 64 bytes {@value #ATTEMPTS} times each; at most 100 + 3 x 64 = 292
 * of 1,000 bytes are ever held, so every 64-byte request fits. The twin makes the same calls under
 * one lock, and every 64-byte request is granted and every 1,000-byte one refused.
 *
 * <p>Arrow's unsafe allocation manager needs {@code --add-opens java.base/java.nio=ALL-UNNAMED}, set
 * in the surefire {@code argLine}.
 */
class RefusedAllocationTest {

    private static final int THREADS = 4;
    private static final int ATTEMPTS = 2_000;
    private static final long LIMIT = 1_000;
    private static final long HELD = 100;
    private static final long FITS = 64;

    private record Counts(long granted, long refused) { }

    private static Counts run(boolean locked, int rounds) throws Throwable {
        AtomicInteger bodies = new AtomicInteger();
        AtomicLong granted = new AtomicLong();
        AtomicLong refused = new AtomicLong();
        Object lock = new Object();
        try (RootAllocator root = new RootAllocator(LIMIT); ArrowBuf held = root.buffer(HELD)) {
            Usefulness.run(config(THREADS, rounds).build(), () -> {
                boolean oversize = bodies.getAndIncrement() % THREADS == 0;
                for (int i = 0; i < ATTEMPTS; i++) {
                    if (oversize) {
                        try {
                            allocate(root, LIMIT, locked, lock);
                            throw new AssertionError("a " + LIMIT + "-byte request was granted beside " + HELD + " held bytes under a " + LIMIT + "-byte limit");
                        } catch (OutOfMemoryException expected) {
                            refused.incrementAndGet();
                        }
                    } else {
                        try {
                            allocate(root, FITS, locked, lock);
                        } catch (OutOfMemoryException e) {
                            throw new AssertionError("a " + FITS + "-byte request that fits was refused: at most "
                                    + (HELD + (THREADS - 1) * FITS) + " of " + LIMIT + " bytes were held", e);
                        }
                        granted.incrementAndGet();
                    }
                }
            });
        }
        return new Counts(granted.get(), refused.get());
    }

    private static void allocate(BufferAllocator allocator, long size, boolean locked, Object lock) {
        if (locked) {
            synchronized (lock) {
                allocator.buffer(size).close();
            }
        } else {
            allocator.buffer(size).close();
        }
    }

    @Test
    @Tag("async-finding-2035")
    void aRefusedRequestMakesRequestsThatFitFail() {
        Throwable thrown = assertThrows(Throwable.class, () -> run(false, 100));
        String chain = causeChain(thrown);
        assertTrue(chain.contains("a " + FITS + "-byte request that fits was refused") && chain.contains("OutOfMemoryException"), chain);
    }

    @Test
    void requestsUnderOneLockAreGrantedWhenTheyFit() throws Throwable {
        int rounds = 20;
        Counts counts = run(true, rounds);
        assertEquals((long) rounds * (THREADS - 1) * ATTEMPTS, counts.granted());
        assertEquals((long) rounds * ATTEMPTS, counts.refused());
    }
}
