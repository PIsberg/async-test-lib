package com.example;

import com.netflix.hollow.api.consumer.HollowConsumer;
import com.netflix.hollow.api.producer.HollowProducer;
import com.netflix.hollow.core.index.HollowPrimaryKeyIndex;
import com.netflix.hollow.core.index.HollowSparseIntegerSet;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.*;

/**
 * No async-test-lib. A HollowSparseIntegerSet over the primary key "id", following delta updates. Records 0 to 999 are
 * never removed; some of them are modified in each delta. One thread uses the set after each delta; -Dreaders=N adds N
 * threads asking for those ids while the deltas are applied.
 */
public final class SparseSet {
    static final int IDS = 1000;

    public static void main(String[] args) throws Exception {
        Path dir = Data.dir();
        HollowProducer producer = Data.producer(dir);
        HollowConsumer consumer = Data.consumer(dir);
        long[] versions = new long[IDS];
        consumer.triggerRefreshTo(cycle(producer, versions, new Random(1), 0));
        var engine = consumer.getStateEngine();
        var set = new HollowSparseIntegerSet(engine, "Movie", "id");
        set.listenForDeltaUpdates();
        System.out.println("RESULT before any delta: ids held=" + held(set) + "/" + IDS + " cardinality=" + set.cardinality());
        Random random = new Random(2);
        AtomicBoolean stop = new AtomicBoolean();
        LongAdder asked = new LongAdder(), absent = new LongAdder();
        List<Thread> readers = new ArrayList<>();
        for (int r = 0; r < Integer.getInteger("readers", 0); r++) {
            Thread t = new Thread(() -> {
                while (!stop.get()) {
                    if (!set.get(java.util.concurrent.ThreadLocalRandom.current().nextInt(IDS))) absent.increment();
                    asked.increment();
                }
            });
            readers.add(t);
            t.start();
        }
        for (int c = 1; c <= Integer.getInteger("cycles", 20); c++) {
            consumer.triggerRefreshTo(cycle(producer, versions, random, c));
            if (c <= 5 || c % 10 == 0) {
                var index = new HollowPrimaryKeyIndex(engine, "Movie", "id");
                int inData = 0;
                for (int id = 0; id < IDS; id++) if (index.getMatchingOrdinal(id) >= 0) inData++;
                System.out.println("RESULT after delta " + c + ": ids in the data=" + inData + " held by the set=" + held(set) + " cardinality=" + set.cardinality());
            }
        }
        stop.set(true);
        for (Thread t : readers) t.join();
        if (!readers.isEmpty()) System.out.println("RESULT concurrent get on ids that are in every version: asked=" + asked + " answered false=" + absent);
        System.exit(0);
    }

    static int held(HollowSparseIntegerSet set) {
        int n = 0;
        for (int id = 0; id < IDS; id++) if (set.get(id)) n++;
        return n;
    }

    static long cycle(HollowProducer producer, long[] versions, Random random, int c) {
        for (int id = 0; id < IDS; id++) if (c > 0 && random.nextInt(10) == 0) versions[id] = c;
        return producer.runCycle(state -> {
            for (int id = 0; id < IDS; id++) state.add(new Data.Movie(id, versions[id]));
        });
    }
}
