package com.example;

import static com.example.Db.VF;
import static com.example.Db.iri;

import java.io.File;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.eclipse.rdf4j.common.transaction.IsolationLevel;
import org.eclipse.rdf4j.common.transaction.IsolationLevels;
import org.eclipse.rdf4j.model.*;
import org.eclipse.rdf4j.repository.RepositoryConnection;
import org.eclipse.rdf4j.repository.sail.SailRepository;

/**
 * No async-test-lib: SERIALIZABLE read-then-write transactions. A commit that returns must count exactly once;
 * a transaction that throws is run again. Each way of reading is its own scenario.
 * Arguments: stores. -Donly=regex picks scenarios, -Dvirtual=true uses virtual threads.
 */
public final class Serial {
    static final int THREADS = Integer.getInteger("threads", 8);
    static final int OPS = Integer.getInteger("ops", 50);
    static final IRI COUNTER = iri("counter"), VALUE = iri("value");

    public static void main(String[] args) throws Exception {
        for (String store : args.length > 0 ? args : Db.STORES) {
            for (IsolationLevel level : new IsolationLevel[] {IsolationLevels.SERIALIZABLE}) {
                report(store + " getStatements", () -> counter(store, level, "get"));
                report(store + " sparqlSelect", () -> counter(store, level, "select"));
                report(store + " sparqlUpdate", () -> counter(store, level, "update"));
                report(store + " uniqueByHasStatement", () -> unique(store, level, "has"));
                report(store + " uniqueByAsk", () -> unique(store, level, "ask"));
                report(store + " uniqueByInsertWhereNotExists", () -> unique(store, level, "notexists"));
                report(store + " uniqueBySize", () -> unique(store, level, "size"));
                report(store + " uniqueByCountQuery", () -> unique(store, level, "count"));
            }
        }
        System.exit(0);
    }

    static void report(String name, Callable<String> s) {
        if (!name.matches(".*" + System.getProperty("only", "") + ".*")) return;
        long t = System.currentTimeMillis();
        try {
            System.out.println("RESULT " + name + ": " + s.call() + " " + (System.currentTimeMillis() - t) + "ms");
        } catch (Throwable e) {
            System.out.println("RESULT " + name + ": FAILED " + brief(e));
            e.printStackTrace();
        }
    }

    interface Tx {
        void run(RepositoryConnection c) throws Exception;
    }

    /** Runs the transaction until a commit returns; counts what threw. */
    static void commit(SailRepository repo, IsolationLevel level, Tx tx, AtomicInteger threw, Map<String, AtomicInteger> reasons) throws Exception {
        for (int attempt = 0; attempt < 10_000; attempt++) {
            try (RepositoryConnection c = repo.getConnection()) {
                c.begin(level);
                try {
                    tx.run(c);
                    c.commit();
                    return;
                } catch (Exception e) {
                    if (c.isActive()) c.rollback();
                    threw.incrementAndGet();
                    reasons.computeIfAbsent(brief(e).replaceAll("[0-9]+", "N"), k -> new AtomicInteger()).incrementAndGet();
                }
            }
            Thread.sleep(ThreadLocalRandom.current().nextInt(3));
        }
        throw new IllegalStateException("never committed");
    }

    static void parallel(Callable<Void> body) throws Exception {
        ExecutorService pool = Boolean.getBoolean("virtual") ? Executors.newVirtualThreadPerTaskExecutor() : Executors.newFixedThreadPool(THREADS);
        List<Future<Void>> fs = new ArrayList<>();
        for (int i = 0; i < THREADS; i++) fs.add(pool.submit(body));
        for (Future<Void> f : fs) f.get(300, TimeUnit.SECONDS);
        pool.shutdown();
    }

    static List<Long> values(RepositoryConnection c) {
        return values(c, COUNTER);
    }

    static List<Long> values(RepositoryConnection c, IRI subject) {
        List<Long> out = new ArrayList<>();
        try (var r = c.getStatements(subject, VALUE, null)) {
            r.forEach(s -> out.add(((Literal) s.getObject()).longValue()));
        }
        return out;
    }

    static String counter(String store, IsolationLevel level, String how) throws Exception {
        File dir = Db.dir();
        SailRepository repo = Db.open(store, dir);
        try (RepositoryConnection c = repo.getConnection()) {
            c.add(COUNTER, VALUE, VF.createLiteral(0L));
        }
        AtomicInteger threw = new AtomicInteger();
        Map<String, AtomicInteger> reasons = new ConcurrentHashMap<>();
        parallel(() -> {
            for (int i = 0; i < OPS; i++) {
                commit(repo, level, c -> {
                    if (how.equals("update")) {
                        c.prepareUpdate("DELETE { <urn:x:counter> <urn:x:value> ?v } INSERT { <urn:x:counter> <urn:x:value> ?n } WHERE { <urn:x:counter> <urn:x:value> ?v BIND(?v + 1 AS ?n) }").execute();
                        return;
                    }
                    long v;
                    if (how.equals("get")) {
                        v = values(c).get(0);
                    } else {
                        try (var r = c.prepareTupleQuery("SELECT ?v WHERE { <urn:x:counter> <urn:x:value> ?v }").evaluate()) {
                            v = ((Literal) r.next().getValue("v")).longValue();
                        }
                    }
                    c.remove(COUNTER, VALUE, VF.createLiteral(v));
                    c.add(COUNTER, VALUE, VF.createLiteral(v + 1));
                }, threw, reasons);
            }
            return null;
        });
        String out;
        try (RepositoryConnection c = repo.getConnection()) {
            List<Long> v = values(c);
            out = "commits=" + THREADS * OPS + " final values=" + (v.size() > 5 ? v.size() + " values, max " + Collections.max(v) : v.toString()) + " threw=" + threw + " " + reasons;
        }
        repo.shutDown();
        if (!store.equals("memory")) {
            try {
                SailRepository again = Db.open(store, dir);
                try (RepositoryConnection c = again.getConnection()) {
                    List<Long> v = values(c);
                    out += " after reopen=" + (v.size() > 5 ? v.size() + " values, max " + Collections.max(v) : v.toString());
                }
                again.shutDown();
            } catch (Exception e) {
                out += " reopen FAILED (" + e.getMessage().replaceAll(".*SailException: ", "") + ")";
            }
        }
        return out;
    }

    /** Each round all threads try to claim the same new subject: add an owner only when it has none. */
    static String unique(String store, IsolationLevel level, String how) throws Exception {
        SailRepository repo = Db.open(store, Db.dir());
        AtomicInteger threw = new AtomicInteger(), turn = new AtomicInteger();
        Map<String, AtomicInteger> reasons = new ConcurrentHashMap<>();
        CyclicBarrier together = new CyclicBarrier(THREADS);
        IRI owner = iri("owner");
        parallel(() -> {
            int me = turn.getAndIncrement();
            for (int i = 0; i < OPS; i++) {
                IRI s = iri("name" + i);
                IRI ctx = iri("ctx" + i);
                together.await(60, TimeUnit.SECONDS);
                commit(repo, level, c -> {
                    switch (how) {
                        case "has" -> {
                            if (!c.hasStatement(s, owner, null, true)) c.add(s, owner, VF.createLiteral(me));
                        }
                        case "ask" -> {
                            if (!c.prepareBooleanQuery("ASK { <" + s + "> <" + owner + "> ?o }").evaluate()) c.add(s, owner, VF.createLiteral(me));
                        }
                        case "notexists" -> c.prepareUpdate("INSERT { <" + s + "> <" + owner + "> " + me + " } WHERE { FILTER NOT EXISTS { <" + s + "> <" + owner + "> ?o } }").execute();
                        case "size" -> {
                            if (c.size(ctx) == 0) c.add(s, owner, VF.createLiteral(me), ctx);
                        }
                        default -> {
                            long n;
                            try (var r = c.prepareTupleQuery("SELECT (COUNT(*) AS ?n) WHERE { <" + s + "> <" + owner + "> ?o }").evaluate()) {
                                n = ((Literal) r.next().getValue("n")).longValue();
                            }
                            if (n == 0) c.add(s, owner, VF.createLiteral(me));
                        }
                    }
                }, threw, reasons);
            }
            return null;
        });
        int doubled = 0, none = 0, most = 0;
        try (RepositoryConnection c = repo.getConnection()) {
            for (int i = 0; i < OPS; i++) {
                int n = 0;
                try (var r = c.getStatements(iri("name" + i), owner, null)) {
                    while (r.hasNext()) {
                        r.next();
                        n++;
                    }
                }
                if (n > 1) doubled++;
                if (n == 0) none++;
                most = Math.max(most, n);
            }
        }
        repo.shutDown();
        return "names=" + OPS + " with more than one owner=" + doubled + " (most " + most + ") with none=" + none + " threw=" + threw + " " + reasons;
    }

    static String brief(Throwable e) {
        Throwable root = e;
        while (root.getCause() != null && root.getCause() != root) root = root.getCause();
        String m = e.getClass().getSimpleName() + ": " + e.getMessage() + (root == e ? "" : " / " + root.getClass().getSimpleName() + ": " + root.getMessage());
        m = m.replaceAll("\\s+", " ");
        return m.length() > 160 ? m.substring(0, 160) : m;
    }
}
