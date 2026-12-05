package com.example;

import org.janusgraph.core.JanusGraph;
import org.janusgraph.core.JanusGraphTransaction;

/** No async-test-lib. One thread is interrupted while it reads or writes; can the graph still be used afterwards? */
public final class Interrupt {
    public static void main(String[] args) throws Exception {
        for (String backend : args.length > 0 ? args : new String[] {"berkeleyje", "inmemory"}) {
            for (boolean writes : new boolean[] {false, true}) {
                JanusGraph g = Graphs.open(backend);
                int tries = 0;
                String after = "ok";
                try {
                    for (; tries < 50 && after.equals("ok"); tries++) {
                        Thread t = new Thread(() -> {
                            try {
                                for (int i = 0; !Thread.currentThread().isInterrupted(); i++) {
                                    JanusGraphTransaction tx = g.newTransaction();
                                    try {
                                        if (writes) tx.addVertex("value", i);
                                        else tx.traversal().V().has("name", "none" + i).hasNext();
                                        tx.commit();
                                    } finally {
                                        if (tx.isOpen()) tx.rollback();
                                    }
                                }
                            } catch (Throwable ignored) {
                                // the interrupted work is allowed to fail
                            }
                        });
                        t.start();
                        Thread.sleep(20 + tries % 7);
                        t.interrupt();
                        t.join(30_000);
                        try {
                            JanusGraphTransaction tx = g.newTransaction();
                            tx.addVertex("name", "after" + tries);
                            tx.commit();
                        } catch (Throwable e) {
                            Throwable c = e;
                            while (c.getCause() != null) c = c.getCause();
                            after = c.getClass().getName() + ": " + String.valueOf(c.getMessage()).replace('\n', ' ');
                        }
                    }
                    if (!after.equals("ok")) {
                        int failed = 0;
                        Throwable last = null;
                        Thread.sleep(5000);
                        for (int i = 0; i < 20; i++) {
                            JanusGraphTransaction tx = null;
                            try {
                                tx = g.newTransaction();
                                tx.addVertex("name", "later" + i);
                                tx.commit();
                            } catch (Throwable e) {
                                failed++;
                                last = e;
                                if (tx != null && tx.isOpen()) tx.rollback();
                            }
                        }
                        System.out.println("RESULT 5 s later, 20 more transactions: failed=" + failed);
                        if (last != null) last.printStackTrace(System.out);
                    }
                } finally {
                    System.out.println("RESULT " + backend + (writes ? " interruptedWriter" : " interruptedReader") + ": after " + tries
                            + " interrupts, a new transaction on another thread: " + after.substring(0, Math.min(after.length(), 300)));
                    String dir = g.configuration().getString("storage.directory");
                    try {
                        g.close();
                        System.out.println("RESULT close returned");
                    } catch (Throwable e) {
                        System.out.println("RESULT close threw " + e);
                    }
                    if (dir != null) {
                        try (JanusGraph again = org.janusgraph.core.JanusGraphFactory.build().set("storage.backend", backend).set("storage.directory", dir).open()) {
                            var tx = again.newTransaction();
                            long n = tx.traversal().V().count().next();
                            tx.addVertex("name", "reopened");
                            tx.commit();
                            System.out.println("RESULT reopened in the same JVM: vertices=" + n + ", a new commit works");
                        } catch (Throwable e) {
                            Throwable root = e;
                            while (root.getCause() != null) root = root.getCause();
                            System.out.println("RESULT reopen in the same JVM failed: " + String.valueOf(root).replace('\n', ' '));
                            System.out.println("RESULT dir " + dir);
                        }
                    }
                }
            }
        }
        System.exit(0);
    }
}
