package com.example;

import com.netflix.hollow.api.consumer.HollowConsumer;
import com.netflix.hollow.api.producer.HollowProducer;
import com.netflix.hollow.core.index.HollowPrimaryKeyIndex;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;

/**
 * No async-test-lib. THREADS threads populate one cycle (the producer documents its write state as safe for that),
 * with a third of the records changed or removed from one cycle to the next. A consumer follows the deltas and every
 * record is compared with what was added.
 */
public final class Produce {
    static final int THREADS = Integer.getInteger("threads", 8);
    static final int RECORDS = Integer.getInteger("records", 4000);
    static final int CYCLES = Integer.getInteger("cycles", 40);

    public static void main(String[] args) throws Exception {
        for (String mode : args.length > 0 ? args : new String[] {"full", "incremental"}) {
            Path dir = Data.dir();
            ExecutorService pool = Executors.newFixedThreadPool(THREADS);
            boolean incremental = mode.equals("incremental");
            HollowProducer full = incremental ? null : Data.producer(dir);
            HollowProducer.Incremental inc = incremental ? Data.incremental(dir) : null;
            HollowConsumer consumer = Data.consumer(dir);
            Random random = new Random(7);
            Map<Integer, Long> model = new TreeMap<>();
            int badCycles = 0, failedCycles = 0;
            List<String> examples = new ArrayList<>();
            for (int cycle = 1; cycle <= CYCLES; cycle++) {
                Map<Integer, Long> changes = new LinkedHashMap<>(); // null value: removed
                for (int id = 0; id < RECORDS; id++) {
                    int roll = random.nextInt(10);
                    if (!model.containsKey(id)) {
                        if (cycle == 1 || roll < 3) changes.put(id, (long) cycle);
                    } else if (roll < 2) {
                        changes.put(id, (long) cycle);
                    } else if (roll < 3) {
                        changes.put(id, null);
                    }
                }
                changes.forEach((id, v) -> {
                    if (v == null) model.remove(id);
                    else model.put(id, v);
                });
                List<Map.Entry<Integer, Long>> work = new ArrayList<>((incremental ? changes : model).entrySet());
                long version;
                try {
                    if (incremental) {
                        version = inc.runIncrementalCycle(state -> split(pool, work.size(), i -> {
                            var e = work.get(i);
                            if (e.getValue() == null) state.delete(new Data.Movie(e.getKey(), 0));
                            else state.addOrModify(new Data.Movie(e.getKey(), e.getValue()));
                        }));
                    } else {
                        version = full.runCycle(state -> split(pool, work.size(), i -> state.add(new Data.Movie(work.get(i).getKey(), work.get(i).getValue()))));
                    }
                    consumer.triggerRefreshTo(version);
                } catch (Exception e) {
                    failedCycles++;
                    if (examples.size() < 3) examples.add("cycle " + cycle + " failed: " + e);
                    break;
                }
                var index = new HollowPrimaryKeyIndex(consumer.getStateEngine(), "Movie", "id");
                int wrong = 0;
                String first = null;
                for (var e : model.entrySet()) {
                    int ordinal = index.getMatchingOrdinal(e.getKey());
                    String bad = ordinal < 0 ? "id " + e.getKey() + " missing" : Data.check(consumer, ordinal, e.getKey());
                    if (bad == null) {
                        long v = new com.netflix.hollow.api.objects.generic.GenericHollowObject(consumer.getStateEngine(), "Movie", ordinal).getLong("version");
                        if (v != e.getValue()) bad = "id " + e.getKey() + " version " + v + " expected " + e.getValue();
                    }
                    if (bad != null) {
                        wrong++;
                        if (first == null) first = bad;
                    }
                }
                int count = consumer.getStateEngine().getTypeState("Movie").getPopulatedOrdinals().cardinality();
                if (wrong > 0 || count != model.size()) {
                    badCycles++;
                    if (examples.size() < 3) examples.add("cycle " + cycle + ": wrong=" + wrong + " count=" + count + "/" + model.size() + " " + first);
                }
            }
            pool.shutdown();
            System.out.println("RESULT " + mode + ": cycles=" + CYCLES + " wrong=" + badCycles + " failed=" + failedCycles + " records at end=" + model.size() + " " + examples);
        }
        System.exit(0);
    }

    interface Body {
        void run(int i) throws Exception;
    }

    static void split(ExecutorService pool, int n, Body body) throws Exception {
        List<Future<?>> fs = new ArrayList<>();
        for (int t = 0; t < THREADS; t++) {
            int me = t;
            fs.add(pool.submit(() -> {
                for (int i = me; i < n; i += THREADS) body.run(i);
                return null;
            }));
        }
        for (Future<?> f : fs) f.get(120, TimeUnit.SECONDS);
    }
}
