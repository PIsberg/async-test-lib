package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.netflix.hollow.api.consumer.HollowConsumer;
import com.netflix.hollow.api.consumer.longevity.HollowVersionHold;
import com.netflix.hollow.api.consumer.fs.HollowFilesystemBlobRetriever;
import com.netflix.hollow.api.producer.HollowProducer;
import com.netflix.hollow.core.index.HollowPrimaryKeyIndex;
import com.netflix.hollow.core.index.HollowSparseIntegerSet;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import se.deversity.asynctest.AsyncTest;

/**
 * Hollow through async-test-lib. In each round one thread publishes a delta and applies it to the consumer while the
 * other seven read: through a primary key index, through a HollowSparseIntegerSet, and through version holds.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class HollowProbeTest {
    static final int THREADS = 8;
    static final int ROUNDS = 100;
    static final int IDS = 500;

    static Feed index, set, holds;
    static final AtomicInteger indexSlots = new AtomicInteger(), setSlots = new AtomicInteger(), holdSlots = new AtomicInteger();
    static final LongAdder indexBad = new LongAdder(), setAbsent = new LongAdder(), setAsked = new LongAdder(), holdBad = new LongAdder(), holdRead = new LongAdder();
    static HollowPrimaryKeyIndex primary;
    static HollowSparseIntegerSet sparse;

    /** A producer and a consumer; every cycle modifies a tenth of the records and removes none. */
    static final class Feed {
        final HollowProducer producer;
        final HollowConsumer consumer;
        final long[] versions = new long[IDS];
        final Random random = new Random(3);
        final Map<Long, long[]> published = new java.util.concurrent.ConcurrentHashMap<>();
        volatile long latest;
        int cycle;

        Feed(boolean held) throws Exception {
            Path dir = Data.dir();
            producer = Data.producer(dir);
            var builder = HollowConsumer.withBlobRetriever(new HollowFilesystemBlobRetriever(dir));
            if (held) builder.withObjectLongevity(HollowConsumer.ObjectLongevity.held());
            consumer = builder.build();
            advance();
        }

        synchronized void advance() {
            cycle++;
            for (int id = 0; id < IDS; id++) {
                if (cycle > 1 && random.nextInt(10) == 0) versions[id] = cycle;
            }
            long[] now = versions.clone();
            long v = producer.runCycle(state -> {
                for (int id = 0; id < IDS; id++) state.add(new Data.Movie(id, now[id]));
            });
            published.put(v, now);
            consumer.triggerRefreshTo(v);
            latest = v;
        }
    }

    @BeforeAll
    static void open() throws Exception {
        index = new Feed(false);
        set = new Feed(false);
        holds = new Feed(true);
        primary = new HollowPrimaryKeyIndex(index.consumer.getStateEngine(), "Movie", "id");
        primary.listenForDeltaUpdates();
    }

    /** A test of its own, so that the other tests can run without it. */
    @Order(25)
    @Test
    void openSparseSet() {
        sparse = new HollowSparseIntegerSet(set.consumer.getStateEngine(), "Movie", "id");
        sparse.listenForDeltaUpdates();
    }

    @Order(10)
    @AsyncTest(threads = THREADS, invocations = ROUNDS, timeoutMs = 300_000)
    void primaryKeyReadsDuringDeltas() {
        if (indexSlots.getAndIncrement() % THREADS == 0) {
            index.advance();
            return;
        }
        var random = java.util.concurrent.ThreadLocalRandom.current();
        for (int i = 0; i < 100; i++) {
            int id = random.nextInt(IDS);
            int ordinal = primary.getMatchingOrdinal(id);
            if (ordinal < 0 || Data.check(index.consumer, ordinal, id) != null) indexBad.increment();
        }
    }

    @Order(20)
    @Test
    void primaryKeyAlwaysAnswered() {
        System.out.println("RESULT primary key index: bad answers=" + indexBad);
        assertEquals(0, indexBad.sum());
    }

    @Order(30)
    @AsyncTest(threads = THREADS, invocations = ROUNDS, timeoutMs = 300_000)
    void sparseSetReadsDuringDeltas() {
        if (setSlots.getAndIncrement() % THREADS == 0) {
            set.advance();
            return;
        }
        var random = java.util.concurrent.ThreadLocalRandom.current();
        for (int i = 0; i < 100; i++) {
            setAsked.increment();
            if (!sparse.get(random.nextInt(IDS))) setAbsent.increment();
        }
    }

    @Order(40)
    @Test
    void sparseSetStillHoldsEveryId() {
        int held = 0;
        for (int id = 0; id < IDS; id++) {
            if (sparse.get(id)) held++;
        }
        System.out.println("RESULT sparse set: answered false=" + setAbsent + " of " + setAsked + "; ids held after the run=" + held + "/" + IDS);
        assertEquals(IDS, held);
    }

    @Order(50)
    @AsyncTest(threads = THREADS, invocations = ROUNDS, timeoutMs = 300_000)
    void versionHoldsDuringDeltas() {
        if (holdSlots.getAndIncrement() % THREADS == 0) {
            holds.advance();
            return;
        }
        long v = holds.latest;
        try (HollowVersionHold hold = holds.consumer.holdVersion(v)) {
            long[] expected = holds.published.get(v);
            var access = hold.getDataAccess();
            BitSet ordinals = hold.getPopulatedOrdinals("Movie");
            if (ordinals.cardinality() != IDS) holdBad.increment();
            for (int o = ordinals.nextSetBit(0); o >= 0; o = ordinals.nextSetBit(o + 1)) {
                var m = new com.netflix.hollow.api.objects.generic.GenericHollowObject(access, "Movie", o);
                int id = m.getInt("id");
                holdRead.increment();
                if (m.getLong("version") != expected[id] || Data.check(access, o, id) != null) holdBad.increment();
            }
        }
    }

    @Order(60)
    @Test
    void versionHoldsReadTheirVersion() {
        System.out.println("RESULT version holds: records read=" + holdRead + " wrong=" + holdBad);
        assertEquals(0, holdBad.sum());
    }
}
