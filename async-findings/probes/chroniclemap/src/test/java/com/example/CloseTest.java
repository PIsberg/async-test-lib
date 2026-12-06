package com.example;

import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import net.openhft.chronicle.map.ChronicleMap;
import org.junit.jupiter.api.*;

/** close() while eight threads put, get and compute: only a ChronicleHashClosedException is acceptable, never a crash or a wrong value. */
class CloseTest {
    @Test
    void closeUnderLoad() throws Exception {
        for (int round = 0; round < 20; round++) {
            var m = ChronicleMap.of(Long.class, Long.class).entries(10_000).create();
            for (long k = 0; k < 1000; k++) m.put(k, k * 3);
            var stop = new AtomicBoolean();
            var bad = new ConcurrentLinkedQueue<String>();
            var closedEx = new AtomicInteger(); var ok = new AtomicLong();
            var pool = Executors.newFixedThreadPool(8);
            var fs = new java.util.ArrayList<Future<?>>();
            for (int t = 0; t < 8; t++) fs.add(pool.submit(() -> {
                var r = ThreadLocalRandom.current();
                while (!stop.get()) {
                    long k = r.nextInt(1000);
                    try {
                        switch (r.nextInt(3)) {
                            case 0 -> { Long v = m.get(k); if (v != null && v != k * 3) bad.add("wrong " + k + "=" + v); }
                            case 1 -> m.put(k, k * 3);
                            default -> m.compute(k, (kk, v) -> kk * 3);
                        }
                        ok.incrementAndGet();
                    } catch (net.openhft.chronicle.hash.ChronicleHashClosedException e) { closedEx.incrementAndGet(); stop.set(true);
                    } catch (Throwable e) { bad.add(e.toString()); stop.set(true); }
                }
            }));
            Thread.sleep(150);
            m.close();
            stop.set(true);
            for (var f : fs) f.get(30, TimeUnit.SECONDS);
            pool.shutdown();
            System.out.println("RESULT close round=" + round + " ok=" + ok + " closedEx=" + closedEx + " bad=" + bad);
            Assertions.assertTrue(bad.isEmpty(), bad.toString());
        }
    }
}
