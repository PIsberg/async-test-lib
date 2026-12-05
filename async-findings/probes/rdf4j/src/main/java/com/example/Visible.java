package com.example;

import static com.example.Db.VF;
import static com.example.Db.iri;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.eclipse.rdf4j.common.transaction.IsolationLevel;
import org.eclipse.rdf4j.common.transaction.IsolationLevels;
import org.eclipse.rdf4j.model.*;
import org.eclipse.rdf4j.repository.RepositoryConnection;
import org.eclipse.rdf4j.repository.sail.SailRepository;

/** No async-test-lib: one writer replaces a single value, each time in one transaction. What do readers see? */
public final class Visible {
    static final IRI S = iri("counter"), P = iri("value");

    public static void main(String[] args) throws Exception {
        for (String store : args.length > 0 ? args : new String[] {"memory", "native"}) {
            twoConnections(store);
            for (IsolationLevel level : new IsolationLevel[] {null, IsolationLevels.READ_COMMITTED, IsolationLevels.SNAPSHOT_READ, IsolationLevels.SNAPSHOT, IsolationLevels.SERIALIZABLE}) {
                readers(store, level, IsolationLevels.SNAPSHOT_READ);
            }
        }
        System.exit(0);
    }

    /** Single threaded: both transactions find no owner, both add one, both commit. */
    static void twoConnections(String store) throws Exception {
        SailRepository repo = Db.open(store, Db.dir());
        IRI s = iri("name"), p = iri("owner");
        String outcome;
        try (RepositoryConnection a = repo.getConnection(); RepositoryConnection b = repo.getConnection()) {
            a.begin(IsolationLevels.SERIALIZABLE);
            b.begin(IsolationLevels.SERIALIZABLE);
            boolean sawA = a.hasStatement(s, p, null, true), sawB = b.hasStatement(s, p, null, true);
            if (!sawA) a.add(s, p, VF.createLiteral("a"));
            if (!sawB) b.add(s, p, VF.createLiteral("b"));
            a.commit();
            try {
                b.commit();
                outcome = "both committed";
            } catch (Exception e) {
                outcome = "second rejected";
                b.rollback();
            }
        }
        try (RepositoryConnection c = repo.getConnection(); var r = c.getStatements(s, p, null)) {
            System.out.println("RESULT " + store + " twoConnections serializable: " + outcome + ", owners=" + r.stream().count());
        }
        repo.shutDown();
    }

    static void readers(String store, IsolationLevel readLevel, IsolationLevel writeLevel) throws Exception {
        SailRepository repo = Db.open(store, Db.dir());
        try (RepositoryConnection c = repo.getConnection()) {
            c.add(S, P, VF.createLiteral(0L));
        }
        AtomicBoolean stop = new AtomicBoolean();
        AtomicLong reads = new AtomicLong(), writes = new AtomicLong(), none = new AtomicLong(), two = new AtomicLong(), threw = new AtomicLong();
        Map<String, AtomicInteger> reasons = new ConcurrentHashMap<>();
        ExecutorService pool = Executors.newFixedThreadPool(5);
        List<Future<?>> fs = new ArrayList<>();
        fs.add(pool.submit(() -> {
            try (RepositoryConnection c = repo.getConnection()) {
                for (long v = 0; !stop.get(); v++) {
                    c.begin(writeLevel);
                    c.remove(S, P, VF.createLiteral(v));
                    c.add(S, P, VF.createLiteral(v + 1));
                    c.commit();
                    writes.incrementAndGet();
                }
            }
            return null;
        }));
        for (int i = 0; i < 4; i++) {
            fs.add(pool.submit(() -> {
                try (RepositoryConnection c = repo.getConnection()) {
                    while (!stop.get()) {
                        try {
                            if (readLevel != null) c.begin(readLevel);
                            long n;
                            try (var r = c.getStatements(S, P, null)) {
                                n = r.stream().count();
                            }
                            if (readLevel != null) c.commit();
                            reads.incrementAndGet();
                            if (n == 0) none.incrementAndGet();
                            if (n > 1) two.incrementAndGet();
                        } catch (Exception e) {
                            if (c.isActive()) c.rollback();
                            threw.incrementAndGet();
                            reasons.computeIfAbsent(Serial.brief(e).replaceAll("[0-9]+", "N"), k -> new AtomicInteger()).incrementAndGet();
                        }
                    }
                }
                return null;
            }));
        }
        Thread.sleep(Long.getLong("millis", 4000));
        stop.set(true);
        for (Future<?> f : fs) f.get(60, TimeUnit.SECONDS);
        pool.shutdown();
        repo.shutDown();
        System.out.println("RESULT " + store + " readers " + (readLevel == null ? "no transaction" : readLevel) + ": writes=" + writes + " reads=" + reads + " saw no value=" + none + " saw two or more=" + two + " threw=" + threw + " " + reasons);
    }
}
