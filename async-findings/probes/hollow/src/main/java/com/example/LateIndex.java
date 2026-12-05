package com.example;

import com.netflix.hollow.api.consumer.HollowConsumer;
import com.netflix.hollow.api.producer.HollowProducer;
import com.netflix.hollow.core.index.HollowHashIndex;
import com.netflix.hollow.core.index.HollowPrimaryKeyIndex;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.locks.Lock;

/**
 * No async-test-lib. Indexes are created and told to follow delta updates on a second thread while the consumer
 * refreshes. Once the refreshes have stopped, one more delta is applied and each index is compared with a new one.
 * -Dlock=true holds consumer.getRefreshLock() around the creation.
 */
public final class LateIndex {
    static final int ROUNDS = Integer.getInteger("rounds", 150);
    static final int RECORDS = 4000;

    public static void main(String[] args) throws Exception {
        for (String kind : args.length > 0 ? args : new String[] {"primaryKey", "hash"}) {
            Path dir = Data.dir();
            HollowProducer producer = Data.producer(dir);
            HollowConsumer consumer = Data.consumer(dir);
            Random random = new Random(5);
            long[] versions = new long[RECORDS];
            consumer.triggerRefreshTo(cycle(producer, random, versions, 1));
            int c = 1, stale = 0, threw = 0;
            List<String> examples = new ArrayList<>();
            for (int r = 0; r < ROUNDS; r++) {
                long a = cycle(producer, random, versions, ++c);
                var engine = consumer.getStateEngine();
                Object[] made = new Object[1];
                Throwable[] failure = new Throwable[1];
                int delay = random.nextInt(4000);
                Thread creator = new Thread(() -> {
                    long until = System.nanoTime() + delay * 1000L;
                    while (System.nanoTime() < until) Thread.onSpinWait();
                    Lock lock = Boolean.getBoolean("lock") ? consumer.getRefreshLock() : null;
                    if (lock != null) lock.lock();
                    try {
                        if (kind.equals("primaryKey")) {
                            var index = new HollowPrimaryKeyIndex(engine, "Movie", "id");
                            index.listenForDeltaUpdates();
                            made[0] = index;
                        } else {
                            var index = new HollowHashIndex(engine, "Movie", "", "id");
                            index.listenForDeltaUpdates();
                            made[0] = index;
                        }
                    } catch (Throwable e) {
                        failure[0] = e;
                    } finally {
                        if (lock != null) lock.unlock();
                    }
                });
                creator.start();
                consumer.triggerRefreshTo(a);
                creator.join();
                consumer.triggerRefreshTo(cycle(producer, random, versions, ++c));
                consumer.triggerRefreshTo(cycle(producer, random, versions, ++c));
                if (failure[0] != null) {
                    threw++;
                    if (examples.size() < 3) examples.add("round " + r + " threw " + failure[0]);
                    continue;
                }
                var truth = new HollowPrimaryKeyIndex(engine, "Movie", "id");
                int wrong = 0;
                for (int id = 0; id < RECORDS; id++) {
                    int expected = truth.getMatchingOrdinal(id);
                    int got;
                    if (made[0] instanceof HollowPrimaryKeyIndex p) {
                        got = p.getMatchingOrdinal(id);
                    } else {
                        var result = ((HollowHashIndex) made[0]).findMatches(id);
                        got = result == null ? -1 : result.iterator().next();
                    }
                    if (got != expected) wrong++;
                }
                if (wrong > 0) {
                    stale++;
                    if (examples.size() < 3) examples.add("round " + r + ": " + wrong + " of " + RECORDS + " ids answered differently from a new index");
                }
                if (made[0] instanceof HollowPrimaryKeyIndex p) p.detachFromDeltaUpdates();
                else ((HollowHashIndex) made[0]).detachFromDeltaUpdates();
            }
            System.out.println("RESULT " + kind + (Boolean.getBoolean("lock") ? " under the refresh lock" : "") + ": rounds=" + ROUNDS + " indexes stale afterwards=" + stale + " creation threw=" + threw + " " + examples);
        }
        System.exit(0);
    }

    static long cycle(HollowProducer producer, Random random, long[] versions, int c) {
        for (int id = 0; id < RECORDS; id++) {
            if (random.nextInt(5) == 0) versions[id] = c;
        }
        return producer.runCycle(state -> {
            for (int id = 0; id < RECORDS; id++) state.add(new Data.Movie(id, versions[id]));
        });
    }
}
