package com.example;

import static com.example.Db.iri;

import java.util.concurrent.*;
import org.eclipse.rdf4j.model.IRI;
import org.eclipse.rdf4j.repository.RepositoryConnection;
import org.eclipse.rdf4j.repository.sail.SailRepository;

/**
 * No async-test-lib and nothing concurrent: two committed removals on LmdbStore, strictly one after another.
 * Step 1 removes one statement whose three terms are all still used elsewhere. Step 2 removes many statements.
 * "same" runs both steps on one thread, "two" on two threads.
 */
public final class Hang2 {
    static final IRI P = iri("p"), O = iri("o"), A = iri("a"), OTHER = iri("other");

    public static void main(String[] args) throws Exception {
        int many = Integer.getInteger("many", 30_000);
        for (String mode : args.length > 0 ? args : new String[] {"same", "two"}) {
            SailRepository repo = Db.open(System.getProperty("store", "lmdb"), Db.dir());
            ExecutorService first = Executors.newSingleThreadExecutor(r -> daemon(r, "first"));
            ExecutorService second = mode.equals("same") ? first : Executors.newSingleThreadExecutor(r -> daemon(r, "second"));
            // loaded on the first thread, in small commits so no single step depends on the load
            first.submit(() -> {
                try (RepositoryConnection c = repo.getConnection()) {
                    c.begin();
                    c.add(A, P, O);
                    c.add(A, P, OTHER);
                    c.add(OTHER, P, O);
                    for (int i = 0; i < many; i++) c.add(iri("s" + i), P, O);
                    c.commit();
                }
            }).get(100, TimeUnit.SECONDS);
            Thread.sleep(Long.getLong("settle", 40_000));
            String outcome;
            Thread[] running = new Thread[1];
            try {
                first.submit(() -> {
                    try (RepositoryConnection c = repo.getConnection()) {
                        c.remove(A, P, O);
                    }
                }).get(100, TimeUnit.SECONDS);
                long t = System.currentTimeMillis();
                second.submit(() -> {
                    running[0] = Thread.currentThread();
                    try (RepositoryConnection c = repo.getConnection()) {
                        c.begin();
                        for (int i = 0; i < many; i++) c.remove(iri("s" + i), P, O);
                        c.commit();
                    }
                }).get(100, TimeUnit.SECONDS);
                try (RepositoryConnection c = repo.getConnection()) {
                    outcome = "committed after " + (System.currentTimeMillis() - t) + " ms, " + c.size() + " statements left";
                }
            } catch (TimeoutException e) {
                outcome = "no commit after 100 s";
                if (running[0] != null) {
                    for (var s : running[0].getStackTrace()) {
                        if (s.getClassName().contains("lmdb")) System.out.println("  at " + s);
                    }
                }
            }
            System.out.println("RESULT " + (mode.equals("same") ? "one thread" : "two threads") + " (" + many + " removals in step 2): " + outcome);
        }
        // a thread stuck in a native call keeps the store lock, so shutDown would hang as well
        Runtime.getRuntime().halt(0);
    }

    static Thread daemon(Runnable r, String name) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        return t;
    }
}
