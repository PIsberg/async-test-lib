package com.example;

import com.netflix.hollow.api.consumer.HollowConsumer;
import com.netflix.hollow.api.producer.HollowProducer;
import com.netflix.hollow.core.index.HollowHashIndex;
import com.netflix.hollow.core.index.HollowPrimaryKeyIndex;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/**
 * No async-test-lib. READERS threads look up records that never change, through indexes that follow delta updates,
 * while the consumer applies one delta every PAUSE ms. Every lookup of an unchanged record must find it, whole.
 */
public final class Reads {
    static final int READERS = Integer.getInteger("readers", 6);
    static final int STABLE = 500;
    static final int CHURN = 3000;
    static final int CYCLES = Integer.getInteger("cycles", 150);
    static final int PAUSE = Integer.getInteger("pause", 50);

    public static void main(String[] args) throws Exception {
        for (String kind : args.length > 0 ? args : new String[] {"primaryKey", "hash"}) {
            Path dir = Data.dir();
            HollowProducer producer = Data.producer(dir);
            HollowConsumer consumer = Data.consumer(dir);
            Random random = new Random(11);
            consumer.triggerRefreshTo(cycle(producer, random, 0));
            var engine = consumer.getStateEngine();
            java.util.function.IntUnaryOperator lookup;
            switch (kind) {
                case "primaryKey" -> {
                    var index = new HollowPrimaryKeyIndex(engine, "Movie", "id");
                    index.listenForDeltaUpdates();
                    lookup = id -> index.getMatchingOrdinal(id);
                }
                default -> {
                    var index = new HollowHashIndex(engine, "Movie", "", "id");
                    index.listenForDeltaUpdates();
                    lookup = id -> {
                        var result = index.findMatches(id);
                        return result == null ? -1 : result.iterator().next();
                    };
                }
            }
            int minShards = Integer.MAX_VALUE, maxShards = 0;
            AtomicBoolean stop = new AtomicBoolean();
            LongAdder reads = new LongAdder(), missing = new LongAdder(), wrong = new LongAdder(), threw = new LongAdder();
            Set<String> examples = ConcurrentHashMap.newKeySet();
            Thread[] readers = new Thread[READERS];
            for (int r = 0; r < READERS; r++) {
                readers[r] = new Thread(() -> {
                    var local = ThreadLocalRandom.current();
                    while (!stop.get()) {
                        int id = local.nextInt(STABLE);
                        try {
                            int ordinal = lookup.applyAsInt(id);
                            if (ordinal < 0) {
                                missing.increment();
                                if (examples.size() < 3) examples.add("missing " + id);
                            } else {
                                String bad = Data.check(consumer, ordinal, id);
                                if (bad != null) {
                                    wrong.increment();
                                    if (examples.size() < 6) examples.add(bad);
                                }
                            }
                        } catch (Throwable e) {
                            threw.increment();
                            if (examples.size() < 9) examples.add(e.getClass().getSimpleName() + " " + e.getStackTrace()[0]);
                        }
                        reads.increment();
                    }
                });
                readers[r].start();
            }
            for (int c = 1; c <= CYCLES; c++) {
                consumer.triggerRefreshTo(cycle(producer, random, c));
                int shards = ((com.netflix.hollow.core.read.engine.object.HollowObjectTypeReadState) engine.getTypeState("Movie")).numShards();
                minShards = Math.min(minShards, shards);
                maxShards = Math.max(maxShards, shards);
                Thread.sleep(PAUSE);
            }
            stop.set(true);
            for (Thread t : readers) t.join();
            System.out.println("RESULT " + kind + ": deltas=" + CYCLES + " shards=" + minShards + ".." + maxShards + " reads=" + reads + " missing=" + missing + " wrong=" + wrong + " threw=" + threw + " " + examples);
        }
        System.exit(0);
    }

    static long cycle(HollowProducer producer, Random random, int c) {
        List<Data.Movie> movies = new ArrayList<>();
        for (int id = 0; id < STABLE; id++) movies.add(new Data.Movie(id, 0));
        for (int id = STABLE; id < STABLE + CHURN; id++) {
            if (random.nextInt(4) > 0) movies.add(new Data.Movie(id, c / (1 + random.nextInt(3))));
        }
        if (Boolean.getBoolean("swing") && c % 20 >= 10) {
            for (int id = STABLE + CHURN; id < STABLE + CHURN * 12; id++) movies.add(new Data.Movie(id, c));
        }
        return producer.runCycle(state -> movies.forEach(state::add));
    }
}
