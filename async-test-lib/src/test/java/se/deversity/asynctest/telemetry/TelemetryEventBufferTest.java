package se.deversity.asynctest.telemetry;

import org.junit.jupiter.api.Test;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class TelemetryEventBufferTest {

    @Test
    void publishGivesUpInsteadOfHangingWhenNoConsumerEverDrains() {
        TelemetryEventBuffer buffer = new TelemetryEventBuffer(4);
        for (int i = 1; i <= 4; i++) {
            buffer.publish(i, "Field#" + i, true);
        }

        // Before the fix this spun forever: with no consumer nothing ever advances the
        // cursor, so a full buffer turned every publishing (instrumented) thread into a
        // busy-spinning hostage — the JVM-shutdown hang, since woven application code
        // keeps publishing after the shutdown hook stopped the drain thread.
        assertTimeoutPreemptively(Duration.ofSeconds(10),
                () -> buffer.publish(5L, "Field#overflow", true),
                "publish into a full buffer with no consumer must give up after the wait bound, not hang");

        assertEquals(1L, buffer.droppedCount(), "the overflow event must be counted as dropped");
        assertEquals(4L, buffer.publishedCount(), "a dropped event must not claim a sequence");

        List<String> drained = new ArrayList<>();
        buffer.drain((tid, field, write) -> drained.add(field));
        assertEquals(List.of("Field#1", "Field#2", "Field#3", "Field#4"), drained,
                "the four buffered events must survive the drop intact");
    }

    @Test
    void theReceiverReachesTheConsumerAndTheRingDoesNotKeepIt() throws InterruptedException {
        TelemetryEventBuffer buffer = new TelemetryEventBuffer(4);
        Object receiver = new Object();
        java.lang.ref.WeakReference<Object> watch = new java.lang.ref.WeakReference<>(receiver);
        buffer.publish(10L, "ClassA.field", true, 0L, false, Integer.MIN_VALUE,
                System.identityHashCode(receiver), false, 0, 0, 0, receiver, null, 0L);

        List<Object> seen = new ArrayList<>();
        buffer.drain(new TelemetryEventBuffer.DrainCallback() {
            @Override
            public void onEvent(long threadId, String targetField, boolean isWrite) {
                fail("the receiver-carrying overload must be the one the drain calls");
            }

            @Override
            public void onEvent(long threadId, String targetField, boolean isWrite,
                                long lockFingerprint, boolean volatileField, int constantTag,
                                int identity, boolean afterVolatileRead, int ownMonitor,
                                int methodMonitor, int storedIdentity, Object delivered,
                                se.deversity.asynctest.diagnostics.HappensBefore.Stamp stamp,
                                long round) {
                seen.add(delivered);
            }
        });
        assertEquals(1, seen.size());
        assertSame(receiver, seen.get(0), "the object the field belongs to reaches the consumer");

        seen.clear();
        receiver = null;
        for (int attempt = 0; attempt < 50 && watch.get() != null; attempt++) {
            System.gc();
            Thread.sleep(20);
        }
        assertNull(watch.get(), "the drained slot still referenced the receiver, so the ring "
                + "kept an object alive that the code under test had already dropped");
    }

    @Test
    void testBasicPublishAndDrain() {
        TelemetryEventBuffer buffer = new TelemetryEventBuffer(4);
        buffer.publish(10L, "ClassA#field1", true);
        buffer.publish(20L, "ClassB#field2", false);

        List<String> results = new ArrayList<>();
        int count = buffer.drain((tid, field, write) -> {
            results.add(tid + ":" + field + ":" + write);
        });

        assertEquals(2, count);
        assertEquals(List.of("10:ClassA#field1:true", "20:ClassB#field2:false"), results);
        assertEquals(2L, buffer.publishedCount());
    }

    @Test
    void testMpscConcurrency() throws Exception {
        runMpsc(0);
    }

    @Test
    void testMpscConcurrencyWithAStarvedConsumer() throws Exception {
        // The drain thread starts only after the publish give-up bound (1 s) has dropped an
        // event, which is what a full-suite run does to a scheduled drainer now and then (#987).
        runMpsc(1_300);
    }

    private void runMpsc(long drainDelayMillis) throws Exception {
        int capacity = 1024;
        TelemetryEventBuffer buffer = new TelemetryEventBuffer(capacity);
        int producerThreadsCount = 8;
        int eventsPerProducer = 500;
        ExecutorService executor = Executors.newFixedThreadPool(producerThreadsCount);

        List<String> drainedEvents = Collections.synchronizedList(new ArrayList<>());
        ScheduledExecutorService drainExecutor = Executors.newSingleThreadScheduledExecutor();

        CountDownLatch latch = new CountDownLatch(producerThreadsCount);
        for (int p = 0; p < producerThreadsCount; p++) {
            final long threadId = p + 100;
            executor.submit(() -> {
                try {
                    for (int i = 0; i < eventsPerProducer; i++) {
                        buffer.publish(threadId, "TargetClass#field" + i, true);
                    }
                } finally {
                    latch.countDown();
                }
            });
        }

        if (drainDelayMillis > 0) {
            // A starved consumer: the drainer arrives only after the producers have filled the
            // buffer and the publish give-up has dropped an event. Waiting on that state, not on
            // a wall-clock delay, keeps the test from depending on how fast the pool starts (#1152).
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (buffer.droppedCount() == 0) {
                if (System.nanoTime() > deadline) {
                    fail("No event was dropped within 10 s of a full buffer with no consumer");
                }
                Thread.sleep(10);
            }
        }

        // Run consumer in background to drain buffer constantly.
        drainExecutor.scheduleAtFixedRate(() -> {
            buffer.drain((tid, field, write) -> {
                drainedEvents.add(tid + ":" + field);
            });
        }, 0, 10, TimeUnit.MILLISECONDS);

        assertTrue(latch.await(5, TimeUnit.SECONDS), "Producers did not finish publishing in time");

        executor.shutdown();
        assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS), "Producer pool did not terminate");

        // Stop the background drainer BEFORE the final flush: the buffer is
        // single-consumer, and an in-flight scheduled drain overlapping the manual
        // drain below would race on the consumer cursor and skip/double-read slots.
        drainExecutor.shutdown();
        assertTrue(drainExecutor.awaitTermination(5, TimeUnit.SECONDS), "Drain executor did not terminate");

        // Final flush — now the sole consumer.
        buffer.drain((tid, field, write) -> {
            drainedEvents.add(tid + ":" + field);
        });

        // The buffer drops an event by design after a second with no consumer progress, and a
        // loaded machine can starve the scheduled drainer that long, so assert the accounting:
        // every event is either drained exactly once or counted as dropped (#987).
        assertEquals(producerThreadsCount * eventsPerProducer,
                drainedEvents.size() + buffer.droppedCount(), "Drained plus dropped mismatch");
        assertEquals(drainedEvents.size(), new java.util.HashSet<>(drainedEvents).size(),
                "An event was drained twice");
        if (drainDelayMillis > 0) {
            assertTrue(buffer.droppedCount() > 0, "A starved consumer should have cost a drop");
        }
    }

    @Test
    void testBufferBlockOnFull() throws Exception {
        int capacity = 4;
        TelemetryEventBuffer buffer = new TelemetryEventBuffer(capacity);

        // Publish capacity events: should fill the buffer perfectly.
        buffer.publish(1L, "Field#1", true);
        buffer.publish(2L, "Field#2", true);
        buffer.publish(3L, "Field#3", true);
        buffer.publish(4L, "Field#4", true);

        ExecutorService executor = Executors.newSingleThreadExecutor();
        CountDownLatch started = new CountDownLatch(1);
        AtomicInteger step = new AtomicInteger(0);

        // This 5th publish should block/spin-wait because the buffer is full (seq = 4, consumerCursor = -1, seq - consumerCursor = 5 > 4).
        Future<?> future = executor.submit(() -> {
            started.countDown();
            buffer.publish(5L, "Field#5", true);
            step.set(1);
        });

        assertTrue(started.await(500, TimeUnit.MILLISECONDS));
        Thread.sleep(100); // Allow thread to block
        assertEquals(0, step.get(), "Producer did not block on full buffer");

        // Drain 1 event.
        List<String> drained = new ArrayList<>();
        // The first drain event will be seq 0, consumerCursor becomes 0.
        // For the 5th publish: seq = 4, consumerCursor = 0, seq - consumerCursor = 4 which is not > 4, so it should unblock!
        int count = buffer.drain((tid, field, isWrite) -> {
            drained.add(field);
        });
        // We only drain as much as available. Drains seq 0, 1, 2, 3 (4 events). consumerCursor becomes 3.
        assertEquals(4, count);
        assertEquals(List.of("Field#1", "Field#2", "Field#3", "Field#4"), drained);

        // Wait for the blocked producer to finish.
        future.get(1, TimeUnit.SECONDS);
        assertEquals(1, step.get(), "Blocked producer did not unblock after drain");

        // Drain the newly published event.
        List<String> drained2 = new ArrayList<>();
        int count2 = buffer.drain((tid, field, isWrite) -> {
            drained2.add(field);
        });
        assertEquals(1, count2);
        assertEquals(List.of("Field#5"), drained2);

        executor.shutdown();
    }

    /** A consumer written before the mark existed must not read a cached value as an identity (#1252). */
    @Test
    void anOlderConsumerSeesNeitherTheCacheMarkNorItsValue() {
        TelemetryEventBuffer buffer = new TelemetryEventBuffer(4);
        buffer.publish(10L, "Name.hash", true, 0L, false, Integer.MIN_VALUE + 1, 99, false, 0, 0, 1234,
                new Object(), null, 0L);
        buffer.publish(10L, "Name.ref", true, 0L, false, 5, 99, false, 0, 0, 1234, new Object(), null, 0L);

        List<String> seen = new ArrayList<>();
        buffer.drain(new TelemetryEventBuffer.DrainCallback() {
            @Override
            public void onEvent(long threadId, String targetField, boolean isWrite) {
                fail("the stored-identity overload must be the one the drain reaches");
            }

            @Override
            public void onEvent(long threadId, String targetField, boolean isWrite,
                                long lockFingerprint, boolean volatileField, int constantTag,
                                int identity, boolean afterVolatileRead, int ownMonitor,
                                int methodMonitor, int storedIdentity) {
                seen.add(targetField + " " + (constantTag == Integer.MIN_VALUE) + " " + storedIdentity);
            }
        });

        assertEquals(List.of("Name.hash true 0", "Name.ref false 1234"), seen);
    }
}
