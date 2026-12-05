package com.example;

import static com.example.Db.VF;
import static com.example.Db.iri;

import java.util.concurrent.*;
import org.eclipse.rdf4j.model.IRI;
import org.eclipse.rdf4j.repository.RepositoryConnection;
import org.eclipse.rdf4j.repository.sail.SailRepository;

/**
 * No async-test-lib and no concurrent use of the store: one thread bulk loads and commits, then another
 * thread removes one statement. How long until that removal commits?
 * argument "busy": the application also runs a few virtual threads of its own, unrelated to the store.
 */
public final class Hang {
    static final IRI P = iri("p"), O = iri("o");

    public static void main(String[] args) throws Exception {
        boolean busy = args.length > 0 && args[0].equals("busy");
        int rounds = Integer.getInteger("rounds", 3);
        long wait = Long.getLong("waitSeconds", 100);
        if (busy) {
            for (int i = 0; i < 64; i++) {
                Thread.ofVirtual().start(() -> {
                    while (true) {
                        try {
                            Thread.sleep(50);
                        } catch (InterruptedException e) {
                            return;
                        }
                    }
                });
            }
        }
        for (int round = 1; round <= rounds; round++) {
            SailRepository repo = Db.open(System.getProperty("store", "lmdb"), Db.dir());
            try (RepositoryConnection c = repo.getConnection()) {
                c.begin();
                for (int i = 0; i < 30_000; i++) c.add(iri("s" + i), P, O);
                c.commit();
            }
            long start = System.currentTimeMillis();
            FutureTask<Void> removal = new FutureTask<>(() -> {
                try (RepositoryConnection c = repo.getConnection()) {
                    c.remove(iri("s0"), P, O);
                }
                return null;
            });
            Thread t = new Thread(removal, "remover");
            t.setDaemon(true);
            t.start();
            try {
                removal.get(wait, TimeUnit.SECONDS);
                System.out.println("RESULT " + (busy ? "busy" : "idle") + " round " + round + ": one removal after a bulk load committed after " + (System.currentTimeMillis() - start) + " ms");
            } catch (TimeoutException e) {
                System.out.println("RESULT " + (busy ? "busy" : "idle") + " round " + round + ": one removal after a bulk load not committed after " + wait + " s");
                for (var s : t.getStackTrace()) {
                    if (s.getClassName().contains("lmdb")) System.out.println("  at " + s);
                }
                break;
            }
            repo.shutDown();
        }
        // a thread stuck in a native call keeps the store lock, so shutDown would hang as well
        Runtime.getRuntime().halt(0);
    }
}
