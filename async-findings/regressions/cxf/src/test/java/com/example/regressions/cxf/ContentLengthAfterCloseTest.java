package com.example.regressions.cxf;

// caught-by #1995: INVARIANT

import com.example.regressions.usefulness.Usefulness;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

import static com.example.regressions.cxf.Runs.causeChain;
import static com.example.regressions.cxf.Runs.config;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Apache CXF 4.2.4 {@code HttpClientHTTPConduit.HttpClientBodyPublisher}: {@code contentLength()}
 * tests the plain field {@code stream} for null and then reads {@code stream.contentLen}, with no
 * lock, while the {@code synchronized} {@code close()} sets {@code stream} to null, so the call
 * throws {@code NullPointerException: Cannot read field "contentLen" because "this.stream" is null}
 * (async-findings report 134, #1995). In CXF the JDK {@code HttpClient} makes that call on its own
 * thread while the caller's thread closes the publisher, and the request fails with the NPE wrapped
 * in a {@code ProcessingException}.
 *
 * <p>The invariant: {@code contentLength()} never throws, before or after {@code close()}, and
 * after it returns the length {@code close()} carried over. The JIT merges the two reads, so the
 * window is open only in interpreted code; the report saw 6 to 12 NPEs in 300,000 rounds under
 * {@code -Xint} and none compiled. This build keeps only {@code contentLength()} interpreted
 * ({@code -XX:CompileCommand=exclude} in the pom), as it is right after start-up; without that line
 * the 20,000 rounds below made 9,974,624 calls and none threw. The test drives
 * the publisher class itself, the way the report's {@code PublisherRace} does, because a request
 * through a loopback server reached the window once in 4,800 calls even with the agent widening it.
 *
 * <p>Two workers per round on a publisher of their own: one plays the {@code HttpClient} thread and
 * calls {@code contentLength()} in a loop until it sees the close, the other waits until that loop
 * has started and calls {@code close()}. The test allows up to 20,000 rounds and the runner stops at
 * the first failing one. The twin is the patch the report confirmed (0 NPE in 300,000 rounds under
 * {@code -Xint}): each {@code contentLength()} call holds the publisher's monitor, the lock
 * {@code close()} already takes, and every round must end with the length carried over.
 */
class ContentLengthAfterCloseTest {

    private static final long LENGTH = 42;
    private static final String NPE_MESSAGE = "Cannot read field \"contentLen\" because \"this.stream\" is null";

    private static final Constructor<?> PUBLISHER;
    private static final Method CONTENT_LENGTH;
    private static final Method CLOSE;
    private static final Field STREAM;
    private static final Class<?> WRAPPED_STREAM;
    private static final Field CONTENT_LEN;
    private static final sun.misc.Unsafe UNSAFE;

    static {
        try {
            Class<?> publisher = Class.forName("org.apache.cxf.transport.http.HttpClientHTTPConduit$HttpClientBodyPublisher");
            WRAPPED_STREAM = Class.forName("org.apache.cxf.transport.http.HttpClientHTTPConduit$HttpClientWrappedOutputStream");
            PUBLISHER = publisher.getDeclaredConstructor(WRAPPED_STREAM, Supplier.class);
            PUBLISHER.setAccessible(true);
            CONTENT_LENGTH = publisher.getDeclaredMethod("contentLength");
            CONTENT_LENGTH.setAccessible(true);
            CLOSE = publisher.getDeclaredMethod("close");
            CLOSE.setAccessible(true);
            STREAM = publisher.getDeclaredField("stream");
            STREAM.setAccessible(true);
            CONTENT_LEN = WRAPPED_STREAM.getDeclaredField("contentLen");
            CONTENT_LEN.setAccessible(true);
            Field unsafe = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
            unsafe.setAccessible(true);
            UNSAFE = (sun.misc.Unsafe) unsafe.get(null);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    /** One round's publisher and the two workers' hand-off flags. */
    private static final class Round {
        final Object publisher;
        volatile boolean reading;
        volatile boolean closed;

        Round(Object publisher) {
            this.publisher = publisher;
        }
    }

    /**
     * A publisher over a stream whose request body was {@value #LENGTH} bytes. The stream is the
     * conduit's inner output stream, which needs a live conduit and message to construct;
     * {@code contentLength()} and {@code close()} read only its {@code contentLen}, so it is allocated
     * bare and that one field set.
     */
    private static Object newPublisher(int round) {
        try {
            Object stream = UNSAFE.allocateInstance(WRAPPED_STREAM);
            CONTENT_LEN.setLong(stream, LENGTH);
            return PUBLISHER.newInstance(stream, null);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static long contentLength(Object publisher, boolean locked) throws Throwable {
        try {
            if (locked) {
                synchronized (publisher) {
                    return (long) CONTENT_LENGTH.invoke(publisher);
                }
            }
            return (long) CONTENT_LENGTH.invoke(publisher);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    private static void run(boolean locked, int rounds) throws Throwable {
        AtomicInteger bodies = new AtomicInteger();
        AtomicInteger roundsDone = new AtomicInteger();
        AtomicLong reads = new AtomicLong();
        Map<Integer, Round> perRound = new ConcurrentHashMap<>();
        try {
            Usefulness.run(config(2, rounds).build(), () -> {
                int body = bodies.getAndIncrement();
                int round = body / 2;
                Round r = perRound.computeIfAbsent(round, n -> new Round(newPublisher(n)));
                Usefulness.meet();
                if (body % 2 == 0) {
                    long calls = 0;
                    try {
                        do {
                            assertEquals(LENGTH, contentLength(r.publisher, locked));
                            calls++;
                            r.reading = true;
                        } while (!r.closed);
                    } finally {
                        r.reading = true; // never leave the closer waiting
                        reads.addAndGet(calls);
                    }
                    if (STREAM.get(r.publisher) != null) {
                        throw new AssertionError("close() did not release the stream in round " + round);
                    }
                    assertEquals(LENGTH, contentLength(r.publisher, locked), "the length close() carried over");
                    roundsDone.incrementAndGet();
                } else {
                    while (!r.reading) {
                        Thread.onSpinWait();
                    }
                    for (int spin = ThreadLocalRandom.current().nextInt(64); spin > 0; spin--) {
                        Thread.onSpinWait();
                    }
                    CLOSE.invoke(r.publisher);
                    r.closed = true;
                }
                perRound.remove(round - 1);
            });
        } finally {
            System.out.println("cxf contentLength " + (locked ? "locked" : "unlocked") + ": rounds done=" + roundsDone
                    + " of " + rounds + ", contentLength() calls before close=" + reads);
        }
        assertEquals(rounds, roundsDone.get(), "rounds whose reader saw the close and the carried-over length");
    }

    @Test
    @Tag("async-finding-1995")
    void contentLengthRacingCloseThrowsNullPointerException() {
        Throwable thrown = assertThrows(Throwable.class, () -> run(false, 20_000));
        String chain = causeChain(thrown);
        assertTrue(chain.contains("NullPointerException") && chain.contains(NPE_MESSAGE), chain);
    }

    @Test
    void contentLengthUnderThePublishersMonitorNeverThrows() throws Throwable {
        run(true, 2_000);
    }
}
