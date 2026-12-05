package com.example;

import com.netflix.hollow.api.consumer.HollowConsumer;
import com.netflix.hollow.api.consumer.fs.HollowFilesystemBlobRetriever;
import com.netflix.hollow.api.consumer.longevity.HollowVersionHold;
import com.netflix.hollow.api.objects.generic.GenericHollowObject;
import com.netflix.hollow.api.producer.HollowProducer;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/**
 * No async-test-lib. Held longevity mode (new in 7.17.0): "a hold keeps a version readable, exactly, until it is
 * closed". READERS threads hold random recent versions and read every record of them, while another thread moves the
 * consumer back and forth between versions. -Dreshard=true -Dswing=true changes the shard count between versions.
 * -Ddirect=false turns direct lookup off.
 */
public final class Holds {
    static final int READERS = Integer.getInteger("readers", 6);
    static final int VERSIONS = Integer.getInteger("versions", 30);
    static final int SECONDS = Integer.getInteger("seconds", 60);

    public static void main(String[] args) throws Exception {
        for (int seed = 1; seed <= Integer.getInteger("seeds", 2); seed++) {
            run(seed);
        }
        System.exit(0);
    }

    static void run(int seed) throws Exception {
        Path dir = Data.dir();
        HollowProducer producer = Data.producer(dir);
        Random random = new Random(seed);
        List<Long> versions = new ArrayList<>();
        Map<Long, Map<Integer, Long>> models = new ConcurrentHashMap<>();
        Map<Integer, Long> model = new TreeMap<>();
        for (int c = 1; c <= VERSIONS; c++) {
            Map<Integer, Long> next = new TreeMap<>(model);
            int size = Boolean.getBoolean("swing") && (c / 3) % 2 == 1 ? 6000 : 800;
            next.keySet().removeIf(id -> id >= size || random.nextInt(8) == 0);
            for (int id = 0; id < size; id++) {
                if (!next.containsKey(id) || random.nextInt(6) == 0) next.put(id, (long) c);
            }
            model = next;
            long v = producer.runCycle(state -> next.forEach((id, ver) -> state.add(new Data.Movie(id, ver))));
            versions.add(v);
            models.put(v, next);
        }
        boolean direct = Boolean.parseBoolean(System.getProperty("direct", "true"));
        HollowConsumer consumer = HollowConsumer.withBlobRetriever(new HollowFilesystemBlobRetriever(dir))
                .withObjectLongevity(HollowConsumer.ObjectLongevity.held(new HollowConsumer.HeldVersionsConfig() {
                    @Override
                    public boolean enableDirectLookup() {
                        return direct;
                    }
                }))
                .build();
        consumer.triggerRefreshTo(versions.get(0));
        long end = System.nanoTime() + SECONDS * 1_000_000_000L;
        LongAdder holds = new LongAdder(), records = new LongAdder(), wrong = new LongAdder(), threw = new LongAdder(), refreshes = new LongAdder(), refreshFailed = new LongAdder(), holdRefused = new LongAdder();
        Set<String> examples = ConcurrentHashMap.newKeySet();
        List<Thread> threads = new ArrayList<>();
        for (int r = 0; r < READERS; r++) {
            threads.add(new Thread(() -> {
                var local = ThreadLocalRandom.current();
                while (System.nanoTime() < end) {
                    long v = versions.get(local.nextInt(VERSIONS));
                    HollowVersionHold hold;
                    try {
                        hold = consumer.holdVersion(v);
                    } catch (Throwable e) {
                        holdRefused.increment();
                        if (examples.size() < 4) examples.add("hold: " + e);
                        continue;
                    }
                    try (hold) {
                        holds.increment();
                        Map<Integer, Long> expected = models.get(v);
                        for (int pass = 0; pass < 3; pass++) {
                            var access = hold.getDataAccess();
                            BitSet ordinals = hold.getPopulatedOrdinals("Movie");
                            Set<Integer> seen = new HashSet<>();
                            for (int o = ordinals.nextSetBit(0); o >= 0; o = ordinals.nextSetBit(o + 1)) {
                                GenericHollowObject m = new GenericHollowObject(access, "Movie", o);
                                int id = m.getInt("id");
                                long version = m.getLong("version");
                                Long want = expected.get(id);
                                String bad = want == null ? "id " + id + " is not in the held version" : want != version ? "id " + id + " version " + version + " held version has " + want : Data.check(access, o, id);
                                records.increment();
                                seen.add(id);
                                if (bad != null) {
                                    wrong.increment();
                                    if (examples.size() < 8) examples.add(bad);
                                    break;
                                }
                            }
                            if (wrong.sum() == 0 && seen.size() != expected.size()) {
                                wrong.increment();
                                if (examples.size() < 8) examples.add("held version has " + expected.size() + " records, read " + seen.size());
                            }
                        }
                    } catch (Throwable e) {
                        threw.increment();
                        if (examples.size() < 12) examples.add(e + " at " + (e.getStackTrace().length > 0 ? e.getStackTrace()[0] : "?"));
                    }
                }
            }));
        }
        threads.add(new Thread(() -> {
            var local = ThreadLocalRandom.current();
            while (System.nanoTime() < end) {
                try {
                    consumer.triggerRefreshTo(versions.get(local.nextInt(VERSIONS)));
                    refreshes.increment();
                } catch (Throwable e) {
                    refreshFailed.increment();
                    if (examples.size() < 6) examples.add("refresh: " + e);
                }
                try {
                    Thread.sleep(2);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }));
        threads.forEach(Thread::start);
        for (Thread t : threads) t.join();
        System.out.println("RESULT seed=" + seed + " direct=" + direct + " reshard=" + Boolean.getBoolean("reshard") + ": holds=" + holds + " records read=" + records
                + " wrong=" + wrong + " reads threw=" + threw + " hold refused=" + holdRefused + " refreshes=" + refreshes + " refresh failed=" + refreshFailed);
        examples.forEach(e -> System.out.println("RESULT   " + (e.length() > 260 ? e.substring(0, 260) : e)));
    }
}
