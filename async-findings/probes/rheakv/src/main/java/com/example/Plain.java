package com.example;

import static com.example.Cluster.bytes;
import static com.example.Cluster.string;

import com.alipay.sofa.jraft.rhea.client.RheaKVStore;
import com.alipay.sofa.jraft.rhea.storage.Sequence;
import com.alipay.sofa.jraft.rhea.util.concurrent.DistributedLock;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** No async-test-lib: the promises of RheaKV's operations under 8 threads sharing one client. */
public final class Plain {
    static final int THREADS = 8;

    public static void main(String[] args) throws Exception {
        try (Cluster c = Cluster.start()) {
            RheaKVStore kv = c.store();
            for (int run = 0; run < 3; run++) {
                System.out.println("RESULT run" + run + " " + cas(kv, "cas" + run));
                System.out.println("RESULT run" + run + " " + putIfAbsent(kv, "pia" + run));
                System.out.println("RESULT run" + run + " " + getAndPut(kv, "gap" + run));
                System.out.println("RESULT run" + run + " " + sequence(kv, "seq" + run));
                System.out.println("RESULT run" + run + " " + merge(kv, "mrg" + run));
                System.out.println("RESULT run" + run + " " + asyncReadAfterWrite(kv, "raw" + run));
                System.out.println("RESULT run" + run + " " + lock(kv, "lck" + run));
            }
        }
        System.exit(0);
    }

    static String cas(RheaKVStore kv, String key) throws Exception {
        kv.bPut(key, bytes("0"));
        AtomicInteger acked = new AtomicInteger();
        Map<String, Integer> errors = new ConcurrentSkipListMap<>();
        threads(errors, n -> {
            for (int i = 0; i < 50; ) {
                byte[] now = kv.bGet(key);
                if (kv.bCompareAndPut(key, now, bytes(Integer.toString(Integer.parseInt(string(now)) + 1)))) {
                    acked.incrementAndGet();
                    i++;
                }
            }
        });
        return "compareAndPut: acked=" + acked + " value=" + string(kv.bGet(key)) + " " + errors;
    }

    static String putIfAbsent(RheaKVStore kv, String prefix) throws Exception {
        AtomicIntegerArray winners = new AtomicIntegerArray(100);
        Map<String, Integer> errors = new ConcurrentSkipListMap<>();
        CyclicBarrier go = new CyclicBarrier(THREADS);
        threads(errors, n -> {
            for (int k = 0; k < 100; k++) {
                await(go);
                if (kv.bPutIfAbsent(prefix + k, bytes("t" + n)) == null) winners.incrementAndGet(k);
            }
        });
        int none = 0, many = 0;
        for (int k = 0; k < 100; k++) {
            if (winners.get(k) == 0) none++;
            if (winners.get(k) > 1) many++;
        }
        return "putIfAbsent: keys=100 noWinner=" + none + " severalWinners=" + many + " " + errors;
    }

    static String getAndPut(RheaKVStore kv, String key) throws Exception {
        List<String> previous = Collections.synchronizedList(new ArrayList<>());
        Map<String, Integer> errors = new ConcurrentSkipListMap<>();
        threads(errors, n -> {
            for (int i = 0; i < 50; i++) previous.add(String.valueOf(string(kv.bGetAndPut(key, bytes(n + ":" + i)))));
        });
        previous.add(string(kv.bGet(key)));
        return "getAndPut: values=" + previous.size() + " distinct=" + new HashSet<>(previous).size() + " (expected " + (THREADS * 50 + 1) + ") " + errors;
    }

    static String sequence(RheaKVStore kv, String key) throws Exception {
        ConcurrentLinkedQueue<long[]> ranges = new ConcurrentLinkedQueue<>();
        Map<String, Integer> errors = new ConcurrentSkipListMap<>();
        threads(errors, n -> {
            for (int i = 0; i < 100; i++) {
                int step = 1 + (i + n) % 5;
                Sequence s = kv.bGetSequence(key, step);
                ranges.add(new long[] {s.getStartValue(), s.getEndValue(), step});
            }
        });
        List<long[]> sorted = new ArrayList<>(ranges);
        sorted.sort(Comparator.comparingLong(r -> r[0]));
        long overlap = 0, gap = 0, wrongSize = 0, at = 0;
        for (long[] r : sorted) {
            if (r[0] < at) overlap++;
            if (r[0] > at) gap++;
            if (r[1] - r[0] != r[2]) wrongSize++;
            at = Math.max(at, r[1]);
        }
        return "getSequence: ranges=" + sorted.size() + " overlapping=" + overlap + " gaps=" + gap + " wrongSize=" + wrongSize + " " + errors;
    }

    static String merge(RheaKVStore kv, String key) throws Exception {
        Set<String> acked = ConcurrentHashMap.newKeySet();
        Map<String, Integer> errors = new ConcurrentSkipListMap<>();
        threads(errors, n -> {
            for (int i = 0; i < 50; i++) {
                if (kv.bMerge(key, n + ":" + i)) acked.add(n + ":" + i);
            }
        });
        List<String> parts = Arrays.asList(string(kv.bGet(key)).split(","));
        long missing = acked.stream().filter(a -> !parts.contains(a)).count();
        return "merge: acked=" + acked.size() + " stored=" + parts.size() + " ackedMissing=" + missing + " " + errors;
    }

    static String asyncReadAfterWrite(RheaKVStore kv, String prefix) throws Exception {
        AtomicInteger stale = new AtomicInteger(), reads = new AtomicInteger();
        Map<String, Integer> errors = new ConcurrentSkipListMap<>();
        threads(errors, n -> {
            String key = prefix + n;
            for (int i = 0; i < 100; i++) {
                kv.put(key, bytes("v" + i)).join();
                if (!("v" + i).equals(string(kv.get(key).join()))) stale.incrementAndGet();
                reads.incrementAndGet();
            }
        });
        return "put then get (async): reads=" + reads + " stale=" + stale + " " + errors;
    }

    static String lock(RheaKVStore kv, String key) throws Exception {
        AtomicInteger inside = new AtomicInteger(), overlaps = new AtomicInteger(), acquisitions = new AtomicInteger(), tokenRegressions = new AtomicInteger();
        AtomicLong lastToken = new AtomicLong();
        Map<String, Integer> errors = new ConcurrentSkipListMap<>();
        threads(errors, n -> {
            DistributedLock<byte[]> lock = kv.getDistributedLock(key, 10, TimeUnit.SECONDS);
            for (int i = 0; i < 30; ) {
                if (!lock.tryLock()) {
                    Thread.onSpinWait();
                    continue;
                }
                if (inside.incrementAndGet() != 1) overlaps.incrementAndGet();
                long token = lock.getFencingToken();
                if (token <= lastToken.getAndSet(token)) tokenRegressions.incrementAndGet();
                pause(1);
                inside.decrementAndGet();
                lock.unlock();
                acquisitions.incrementAndGet();
                i++;
            }
        });
        return "distributed lock: acquisitions=" + acquisitions + " overlaps=" + overlaps + " fencingTokenNotIncreasing=" + tokenRegressions + " " + errors;
    }

    interface Body {
        void run(int n) throws Exception;
    }

    static void threads(Map<String, Integer> errors, Body body) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(THREADS);
        List<Future<?>> fs = new ArrayList<>();
        CyclicBarrier start = new CyclicBarrier(THREADS);
        for (int i = 0; i < THREADS; i++) {
            int n = i;
            fs.add(pool.submit(() -> {
                try {
                    start.await();
                    body.run(n);
                } catch (Throwable e) {
                    errors.merge(brief(e), 1, Integer::sum);
                }
            }));
        }
        for (Future<?> f : fs) f.get(200, TimeUnit.SECONDS);
        pool.shutdown();
    }

    static void await(CyclicBarrier b) throws Exception {
        b.await(30, TimeUnit.SECONDS);
    }

    static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    static String brief(Throwable e) {
        String m = e.getClass().getSimpleName() + ": " + e.getMessage();
        return m.length() > 140 ? m.substring(0, 140) : m;
    }
}
