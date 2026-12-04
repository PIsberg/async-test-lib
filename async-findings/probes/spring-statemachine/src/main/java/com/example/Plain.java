package com.example;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

/** N threads send events to one machine at once; every accepted event must have run its action exactly once. */
public final class Plain {
    public static void main(String[] args) throws Exception {
        int n = Integer.parseInt(args[0]), rounds = Integer.parseInt(args[1]);
        ExecutorService pool = Executors.newFixedThreadPool(n);
        int chargedTwice = 0, payAcceptedTwice = 0, lostNote = 0, shippedTwice = 0, overlapped = 0, acceptedNoAction = 0, stuck = 0;
        for (int i = 0; i < rounds; i++) {
            Orders.Order o = Orders.create();
            try {
                int pay = burst(pool, n, o, Orders.E.PAY);
                int note = burst(pool, n, o, Orders.E.NOTE);
                int ship = burst(pool, n, o, Orders.E.SHIP);
                if (o.charged.get() > 1) chargedTwice++;
                if (pay > 1) payAcceptedTwice++;
                if (o.noted.get() != n) lostNote++;
                if (o.shipped.get() > 1) shippedTwice++;
                if (o.overlaps.get() > 0) overlapped++;
                if (pay > o.charged.get() || note > o.noted.get() || ship > o.shipped.get()) acceptedNoAction++;
            } catch (TimeoutException e) {
                stuck++;
                pool.shutdownNow();
                pool = Executors.newFixedThreadPool(n);
            }
        }
        System.out.println("RESULT callers=" + n + " rounds=" + rounds + " chargedMoreThanOnce=" + chargedTwice
                + " payAcceptedMoreThanOnce=" + payAcceptedTwice + " notesNotRunOncePerSend=" + lostNote
                + " shippedMoreThanOnce=" + shippedTwice + " roundsWithOverlappingActions=" + overlapped
                + " acceptedWithoutActionWhenCallCompleted=" + acceptedNoAction + " stuck=" + stuck);
        System.exit(0);
    }

    static int burst(ExecutorService pool, int n, Orders.Order o, Orders.E e) throws Exception {
        CyclicBarrier gate = new CyclicBarrier(n);
        List<Future<Boolean>> f = new ArrayList<>();
        for (int t = 0; t < n; t++) {
            f.add(pool.submit(() -> { if (n > 1) gate.await(); return o.send(e); }));
        }
        int accepted = 0;
        for (var x : f) if (x.get(10, TimeUnit.SECONDS)) accepted++;
        return accepted;
    }
}
