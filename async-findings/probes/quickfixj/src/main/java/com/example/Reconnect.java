package com.example;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import quickfix.Session;

/**
 * Sender threads send orders from the client without a pause longer than -Dpause microseconds, while the connection is
 * dropped every -Devery milliseconds and logs on again. Messages sent while disconnected are stored and must be resent.
 * After the senders stop, every order must have arrived at the server.
 * -Dstore=memory|file|cachedfile -Dsenders=4 -Dseconds=30 -Dhold=false (true: the senders stop while the connection is down
 * and the resend runs, the control)
 */
public final class Reconnect {
    public static void main(String[] args) throws Exception {
        String store = System.getProperty("store", "memory");
        int senders = Integer.getInteger("senders", 4), every = Integer.getInteger("every", 1500), pause = Integer.getInteger("pause", 100);
        boolean hold = Boolean.getBoolean("hold");
        try (var fix = new Fix(store)) {
            var stop = new AtomicBoolean();
            var sent = ConcurrentHashMap.<String>newKeySet();
            var gate = new java.util.concurrent.locks.ReentrantReadWriteLock(true);
            var threads = new ArrayList<Thread>();
            for (int t = 0; t < senders; t++) {
                int me = t;
                var thread = new Thread(() -> {
                    for (int n = 0; !stop.get(); n++) {
                        gate.readLock().lock();
                        try {
                            String id = me + "-" + n;
                            fix.session(fix.clientId).send(Fix.order(id));
                            sent.add(id);
                        } finally {
                            gate.readLock().unlock();
                        }
                        for (long next = System.nanoTime() + pause * 1000L; System.nanoTime() < next; ) Thread.onSpinWait();
                    }
                });
                threads.add(thread);
                thread.start();
            }
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(Integer.getInteger("seconds", 30));
            int drops = 0;
            if (Boolean.getBoolean("trace")) {
                var trace = new Thread(() -> {
                    long t0 = System.nanoTime();
                    while (!stop.get()) {
                        System.out.println("RESULT t=" + (System.nanoTime() - t0) / 1_000_000 + " sent=" + sent.size() + " received=" + fix.server.received.size()
                                + " nextSender=" + fix.session(fix.clientId).getExpectedSenderNum() + " serverExpects=" + fix.session(fix.serverId).getExpectedTargetNum()
                                + " resent=" + fix.client.resends + " on=" + fix.loggedOn());
                        try {
                            Thread.sleep(250);
                        } catch (InterruptedException e) {
                            return;
                        }
                    }
                });
                trace.setDaemon(true);
                trace.start();
            }
            while (System.nanoTime() < end) {
                Thread.sleep(every);
                if (!fix.loggedOn()) continue;
                if (hold) gate.writeLock().lock();
                try {
                    if (hold) Thread.sleep(300); // let what is in flight arrive
                    fix.session(fix.serverId).disconnect("probe", false);
                    drops++;
                    if (hold) {
                        // some orders into the store while disconnected
                        for (int k = 0; k < 500; k++) {
                            String id = "held" + drops + "-" + k;
                            fix.session(fix.clientId).send(Fix.order(id));
                            sent.add(id);
                        }
                    }
                    fix.awaitLogon(30);
                    if (hold) Thread.sleep(1500);
                } finally {
                    if (hold) gate.writeLock().unlock();
                }
            }
            stop.set(true);
            for (var t : threads) t.join();
            fix.awaitLogon(30);
            // one more order, so a gap at the end of the stream is noticed
            fix.session(fix.clientId).send(Fix.order("last"));
            sent.add("last");
            var missing = Fix.missing(sent, fix.server, 8);
            long twice = fix.server.received.values().stream().filter(c -> c > 1).count();
            System.out.println("RESULT store=" + store + " senders=" + senders + " hold=" + hold + " drops=" + drops + " logons=" + fix.server.logons
                    + " sent=" + sent.size() + " received=" + fix.server.received.size() + " resent=" + fix.client.resends
                    + " NEVER ARRIVED=" + missing.size() + " delivered twice=" + twice);
            System.out.println("RESULT   missing: " + missing.stream().limit(8).toList() + " client next sender " + fix.session(fix.clientId).getExpectedSenderNum()
                    + ", server expects " + fix.session(fix.serverId).getExpectedTargetNum() + ", errors logged " + fix.errors.size());
            fix.errors.stream().map(e -> e.length() > 220 ? e.substring(0, 220) : e).filter(e -> !e.contains("Disconnecting")).limit(6)
                    .forEach(e -> System.out.println("RESULT   " + e));
        }
        System.exit(0);
    }
}
