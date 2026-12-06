package com.example;

import java.util.concurrent.atomic.*;
import org.neo4j.graphdb.Transaction;
import org.neo4j.kernel.availability.*;
import org.neo4j.kernel.internal.GraphDatabaseAPI;

/** Interrupt handling in the availability guard: an interrupted wait for an unavailable database. */
public class Interrupts {
    public static void main(String[] a) throws Exception {
        Db.start();
        try {
            var guard = ((GraphDatabaseAPI) Db.db).getDependencyResolver().resolveDependency(DatabaseAvailabilityGuard.class);
            var req = new AvailabilityRequirement("probe: database held unavailable");
            guard.require(req);
            for (String how : new String[] {"isAvailable(5000)", "await(5000)", "beginTx"}) {
                var flagAfter = new AtomicBoolean(); var outcome = new AtomicReference<String>(); var took = new AtomicLong();
                var t = new Thread(() -> {
                    long t0 = System.nanoTime();
                    try {
                        if (how.startsWith("isAvailable")) outcome.set("returned " + guard.isAvailable(5000));
                        else if (how.startsWith("await")) { guard.await(5000); outcome.set("returned"); }
                        else { try (Transaction tx = Db.db.beginTx()) { outcome.set("began tx"); } }
                    } catch (Throwable e) { outcome.set(e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage()).split("\\n")[0]); }
                    took.set((System.nanoTime() - t0) / 1_000_000);
                    flagAfter.set(Thread.currentThread().isInterrupted());
                });
                t.start(); Thread.sleep(300); t.interrupt(); t.join(20000);
                System.out.println(how + ": interrupted at 300 ms; thread ended after " + took + " ms; outcome=" + outcome + "; interrupt flag still set after=" + flagAfter);
            }
            guard.fulfill(req);
        } finally { Db.stop(); }
    }
}
