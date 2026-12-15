package se.deversity.asynctest;

import org.junit.jupiter.api.Test;
import se.deversity.asynctest.diagnostics.NioAsyncChannelConcurrencyDetector;

import java.nio.ByteBuffer;
import java.nio.channels.CompletionHandler;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Completion tracking behind the woven asynchronous channel calls (#2190). */
class AsyncChannelOpsTest {

    private final Object channel = new Object();

    @Test
    void aWrappedHandlerRecordsTheCompletionBeforeTheUsersHandlerRuns() {
        NioAsyncChannelConcurrencyDetector detector = new NioAsyncChannelConcurrencyDetector();
        ByteBuffer first = ByteBuffer.allocate(4);
        List<String> seen = new ArrayList<>();
        AsyncChannelOps.submit(detector, channel, true, first);
        CompletionHandler<Integer, Object> chained = new CompletionHandler<>() {
            @Override
            public void completed(Integer result, Object attachment) {
                seen.add("completed " + result);
                // A write chained from the handler: the previous one must already be completed.
                AsyncChannelOps.submit(detector, channel, true, ByteBuffer.allocate(4));
            }

            @Override
            public void failed(Throwable exc, Object attachment) {
                seen.add("failed");
            }
        };
        AsyncChannelOps.<Integer, Object>completing(detector, channel, first, chained).completed(4, null);
        assertEquals(List.of("completed 4"), seen);
        assertFalse(detector.analyze().hasIssues(), "a completion-chained write is not an overlap");
    }

    @Test
    void aSecondWriteWhileTheFirstIsPendingIsReported() {
        NioAsyncChannelConcurrencyDetector detector = new NioAsyncChannelConcurrencyDetector();
        ByteBuffer first = ByteBuffer.allocate(4);
        AsyncChannelOps.submit(detector, channel, true, first);
        AsyncChannelOps.track(detector, channel, first, new CompletableFuture<Integer>());
        AsyncChannelOps.submit(detector, channel, true, ByteBuffer.allocate(4));
        assertTrue(detector.analyze().hasIssues(), "the first write's future is not done");
    }

    @Test
    void aCompletionAnotherThreadIsSweepingIsRecordedBeforeTheNextSubmissionIsJudged() throws Exception {
        NioAsyncChannelConcurrencyDetector detector = new NioAsyncChannelConcurrencyDetector();
        java.util.concurrent.atomic.AtomicBoolean stop = new java.util.concurrent.atomic.AtomicBoolean();
        // A woven ByteBuffer call on any thread sweeps too; this one does nothing else.
        Thread sweeper = new Thread(() -> {
            while (!stop.get()) {
                AsyncChannelOps.sweep();
            }
        }, "sweeper");
        sweeper.start();
        try {
            for (int i = 0; i < 100_000; i++) {
                ByteBuffer buffer = ByteBuffer.allocate(4);
                CompletableFuture<Integer> future = new CompletableFuture<>();
                AsyncChannelOps.submit(detector, channel, true, buffer);
                AsyncChannelOps.track(detector, channel, buffer, future);
                future.complete(4);
            }
        } finally {
            stop.set(true);
            sweeper.join();
        }
        assertFalse(detector.analyze().hasIssues(),
                () -> "every write completed before the next was submitted: " + detector.analyze());
    }

    @Test
    void aDoneFutureIsSweptAsCompletedBeforeTheNextSubmission() {
        NioAsyncChannelConcurrencyDetector detector = new NioAsyncChannelConcurrencyDetector();
        ByteBuffer first = ByteBuffer.allocate(4);
        CompletableFuture<Integer> future = new CompletableFuture<>();
        AsyncChannelOps.submit(detector, channel, true, first);
        AsyncChannelOps.track(detector, channel, first, future);
        future.complete(4);
        AsyncChannelOps.submit(detector, channel, true, ByteBuffer.allocate(4));
        assertFalse(detector.analyze().hasIssues(), "the first write had completed");
    }

    @Test
    void wovenWritesFromTwoThreadsWithNothingBetweenThemAreUnordered() throws InterruptedException {
        NioAsyncChannelConcurrencyDetector detector = new NioAsyncChannelConcurrencyDetector();
        Runnable awaited = () -> {
            ByteBuffer buffer = ByteBuffer.allocate(4);
            AsyncChannelOps.submit(detector, channel, true, buffer);
            AsyncChannelOps.track(detector, channel, buffer, CompletableFuture.completedFuture(4));
        };
        runOn("writer-1", awaited);
        runOn("writer-2", awaited);
        assertEquals(List.of("unorderedSubmission"), detector.analyze().structuredViolations.stream()
                .map(v -> v.attributes().get("issue")).toList());
    }

    @Test
    void aWriteChainedFromTheHandlerOnAnotherThreadIsOrdered() throws InterruptedException {
        NioAsyncChannelConcurrencyDetector detector = new NioAsyncChannelConcurrencyDetector();
        ByteBuffer first = ByteBuffer.allocate(4);
        AsyncChannelOps.submit(detector, channel, true, first);
        CompletionHandler<Integer, Object> chaining = new CompletionHandler<>() {
            @Override
            public void completed(Integer result, Object attachment) {
                ByteBuffer next = ByteBuffer.allocate(4);
                AsyncChannelOps.submit(detector, channel, true, next);
                detector.recordCompleted(channel, next);
            }

            @Override
            public void failed(Throwable exc, Object attachment) {
            }
        };
        CompletionHandler<Integer, ? super Object> wrapped =
                AsyncChannelOps.<Integer, Object>completing(detector, channel, first, chaining);
        // The JDK calls the handler on a pool thread of its own.
        runOn("pool", () -> wrapped.completed(4, null));
        assertFalse(detector.analyze().hasIssues(), () -> detector.analyze().toString());
    }

    private static void runOn(String name, Runnable body) throws InterruptedException {
        Thread thread = new Thread(body, name);
        thread.start();
        thread.join();
    }

    @Test
    void nothingIsWrappedWhenNoRunRecords() {
        CompletionHandler<Integer, Object> handler = new CompletionHandler<>() {
            @Override
            public void completed(Integer result, Object attachment) {
            }

            @Override
            public void failed(Throwable exc, Object attachment) {
            }
        };
        assertSame(handler, AsyncChannelOps.completing(null, channel, ByteBuffer.allocate(1), handler));
    }
}
