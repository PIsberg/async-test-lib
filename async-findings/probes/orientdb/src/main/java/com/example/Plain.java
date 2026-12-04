package com.example;

import com.orientechnologies.orient.core.db.ODatabaseSession;
import com.orientechnologies.orient.core.db.ODatabaseType;
import com.orientechnologies.orient.core.record.*;
import com.orientechnologies.orient.core.id.ORID;
import com.orientechnologies.orient.core.sql.executor.OResultSet;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.logging.*;

/** No async-test-lib: invariants of an embedded OrientDB under threads that each use their own pooled session. */
public final class Plain {
    static final int THREADS = 8;

    public static void main(String[] args) throws Exception {
        Logger.getLogger("").setLevel(Level.SEVERE);
        Set<String> only = Set.of(args);
        for (ODatabaseType type : new ODatabaseType[] {ODatabaseType.PLOCAL, ODatabaseType.MEMORY}) {
            try (Db db = Db.start(type)) {
                for (int run = 0; run < 3; run++) {
                    for (Scenario s : scenarios()) {
                        if (!only.isEmpty() && !only.contains(s.name())) continue;
                        Tally t = new Tally();
                        String result;
                        try {
                            result = s.body().run(db, type.name() + run, t);
                        } catch (Throwable e) {
                            result = "SCENARIO FAILED " + brief(e);
                        }
                        System.out.println(type + " run" + run + " " + s.name() + ": " + result + " " + t);
                    }
                }
            }
        }
        System.exit(0);
    }

    record Scenario(String name, Body body) {}

    interface Body {
        String run(Db db, String suffix, Tally t) throws Exception;
    }

    static final class Tally {
        final AtomicInteger conflicts = new AtomicInteger();
        final Map<String, Integer> errors = new ConcurrentSkipListMap<>();

        void error(Throwable e) {
            errors.merge(brief(e), 1, Integer::sum);
        }

        public String toString() {
            return "conflicts=" + conflicts + (errors.isEmpty() ? "" : " errors=" + errors);
        }
    }

    static List<Scenario> scenarios() {
        return List.of(
                new Scenario("counterTx", (db, x, t) -> {
                    String c = "CounterTx" + x;
                    db.ddl("create class " + c, "insert into " + c + " set v = 0");
                    ORID rid = rid(db, "select from " + c);
                    AtomicInteger acked = new AtomicInteger();
                    threads(db, t, (s, n) -> {
                        for (int i = 0; i < 200; i++) {
                            t.conflicts.addAndGet(Db.retrying(s, () -> {
                                s.begin();
                                OElement e = s.reload(s.<OElement>load(rid), null, true);
                                e.setProperty("v", e.<Integer>getProperty("v") + 1);
                                e.save();
                                s.commit();
                            }));
                            acked.incrementAndGet();
                        }
                    });
                    return "acked=" + acked + " value=" + db.one("select v as n from " + c);
                }),
                new Scenario("counterSql", (db, x, t) -> {
                    String c = "CounterSql" + x;
                    db.ddl("create class " + c, "insert into " + c + " set v = 0");
                    AtomicInteger acked = new AtomicInteger();
                    threads(db, t, (s, n) -> {
                        for (int i = 0; i < 200; i++) {
                            t.conflicts.addAndGet(Db.retrying(s, () -> s.command("update " + c + " set v = v + 1").close()));
                            acked.incrementAndGet();
                        }
                    });
                    return "acked=" + acked + " value=" + db.one("select v as n from " + c);
                }),
                new Scenario("uniqueIndex", (db, x, t) -> {
                    String c = "Uniq" + x;
                    db.ddl("create class " + c, "create property " + c + ".k integer", "create index " + c + ".k UNIQUE");
                    AtomicInteger acked = new AtomicInteger();
                    AtomicInteger duplicate = new AtomicInteger();
                    CyclicBarrier go = new CyclicBarrier(THREADS);
                    threads(db, t, (s, n) -> {
                        for (int k = 0; k < 200; k++) {
                            int key = k;
                            await(go);
                            try {
                                t.conflicts.addAndGet(Db.retrying(s, () -> {
                                    s.begin();
                                    OElement e = s.newElement(c);
                                    e.setProperty("k", key);
                                    e.save();
                                    s.commit();
                                }));
                                acked.incrementAndGet();
                            } catch (com.orientechnologies.orient.core.storage.ORecordDuplicatedException e) {
                                duplicate.incrementAndGet();
                                if (s.getTransaction().isActive()) s.rollback();
                            }
                        }
                    });
                    return "keys=200 insertsAcked=" + acked + " refused=" + duplicate
                            + " records=" + db.one("select count(*) as n from " + c + " where v is null")
                            + " distinctKeys=" + db.one("select count(*) as n from (select distinct(k) from " + c + ")");
                }),
                new Scenario("upsert", (db, x, t) -> {
                    String c = "Ups" + x;
                    db.ddl("create class " + c, "create property " + c + ".k integer", "create property " + c + ".n integer", "create index " + c + ".k UNIQUE");
                    AtomicInteger acked = new AtomicInteger();
                    threads(db, t, (s, n) -> {
                        for (int i = 0; i < 200; i++) {
                            int key = i % 20;
                            try {
                                t.conflicts.addAndGet(Db.retrying(s, () -> s.command("update " + c + " set k = " + key + ", n = ifnull(n, 0) + 1 upsert where k = " + key).close()));
                                acked.incrementAndGet();
                            } catch (Exception e) {
                                t.error(e);
                            }
                        }
                    });
                    return "acked=" + acked + " sum=" + db.one("select sum(n) as n from " + c) + " records=" + db.one("select count(*) as n from " + c + " where n > -1") + "/20";
                }),
                new Scenario("hubEdges", (db, x, t) -> {
                    String v = "V" + x, edge = "E" + x;
                    db.ddl("create class " + v + " extends V", "create class " + edge + " extends E", "create vertex " + v + " set hub = true");
                    ORID hub = rid(db, "select from " + v + " where hub = true");
                    AtomicInteger acked = new AtomicInteger();
                    threads(db, t, (s, n) -> {
                        for (int i = 0; i < 100; i++) {
                            try {
                                t.conflicts.addAndGet(Db.retrying(s, () -> {
                                    s.begin();
                                    OVertex h = s.<OElement>load(hub).asVertex().get();
                                    s.reload(h.getRecord(), null, true);
                                    h = s.<OElement>load(hub).asVertex().get();
                                    OVertex other = s.newVertex(v);
                                    other.save();
                                    h.addEdge(other, edge).save();
                                    s.commit();
                                }));
                                acked.incrementAndGet();
                            } catch (Exception e) {
                                t.error(e);
                                if (s.getTransaction().isActive()) s.rollback();
                                s.getLocalCache().clear();
                            }
                        }
                    });
                    return "acked=" + acked + " edgeRecords=" + db.one("select count(*) as n from " + edge)
                            + " hubOut=" + db.one("select out('" + edge + "').size() as n from " + v + " where hub = true")
                            + " verticesWithIn=" + db.one("select count(*) as n from " + v + " where in('" + edge + "').size() = 1");
                }),
                new Scenario("deleteVsEdge", (db, x, t) -> {
                    String v = "DV" + x, edge = "DE" + x;
                    db.ddl("create class " + v + " extends V", "create class " + edge + " extends E");
                    int targets = 200;
                    for (int i = 0; i < targets; i++) db.ddl("create vertex " + v + " set k = " + i);
                    db.ddl("create vertex " + v + " set k = -1");
                    ORID hub = rid(db, "select from " + v + " where k = -1");
                    List<ORID> ids = new ArrayList<>();
                    for (int i = 0; i < targets; i++) ids.add(rid(db, "select from " + v + " where k = " + i));
                    CyclicBarrier go = new CyclicBarrier(2);
                    AtomicInteger linked = new AtomicInteger(), deleted = new AtomicInteger();
                    run(db, t, 2, (s, n) -> {
                        for (ORID id : ids) {
                            await(go);
                            try {
                                t.conflicts.addAndGet(Db.retrying(s, () -> {
                                    s.begin();
                                    s.getLocalCache().clear();
                                    OElement target = s.load(id);
                                    if (target == null) {
                                        s.rollback();
                                        return;
                                    }
                                    if (n == 0) {
                                        target.delete();
                                    } else {
                                        s.<OElement>load(hub).asVertex().get().addEdge(target.asVertex().get(), edge).save();
                                    }
                                    s.commit();
                                    (n == 0 ? deleted : linked).incrementAndGet();
                                }));
                            } catch (Exception e) {
                                t.error(e);
                                if (s.getTransaction().isActive()) s.rollback();
                                s.getLocalCache().clear();
                            }
                        }
                    });
                    long dangling = 0, edges = 0;
                    try (ODatabaseSession s = db.session(); OResultSet r = s.query("select from " + edge)) {
                        while (r.hasNext()) {
                            OEdge e = r.next().getElement().get().asEdge().get();
                            edges++;
                            if (!exists(s, e.getProperty("in")) || !exists(s, e.getProperty("out"))) dangling++;
                        }
                    }
                    return "deleted=" + deleted + " linked=" + linked + " edgeRecords=" + edges + " danglingEdges=" + dangling;
                }),
                new Scenario("transfer", (db, x, t) -> {
                    String c = "Acct" + x;
                    db.ddl("create class " + c);
                    for (int i = 0; i < 10; i++) db.ddl("insert into " + c + " set k = " + i + ", bal = 1000");
                    List<ORID> ids = new ArrayList<>();
                    for (int i = 0; i < 10; i++) ids.add(rid(db, "select from " + c + " where k = " + i));
                    AtomicInteger acked = new AtomicInteger();
                    threads(db, t, (s, n) -> {
                        Random random = new Random(n);
                        for (int i = 0; i < 150; i++) {
                            int a = random.nextInt(10), b = (a + 1 + random.nextInt(9)) % 10;
                            t.conflicts.addAndGet(Db.retrying(s, () -> {
                                s.begin();
                                s.getLocalCache().clear();
                                OElement from = s.load(ids.get(a)), to = s.load(ids.get(b));
                                from.setProperty("bal", from.<Integer>getProperty("bal") - 1);
                                to.setProperty("bal", to.<Integer>getProperty("bal") + 1);
                                from.save();
                                to.save();
                                s.commit();
                            }));
                            acked.incrementAndGet();
                        }
                    });
                    return "acked=" + acked + " total=" + db.one("select sum(bal) as n from " + c) + "/10000";
                }),
                new Scenario("sequences", (db, x, t) -> {
                    StringBuilder out = new StringBuilder();
                    for (String kind : new String[] {"ORDERED", "CACHED"}) {
                        String name = "seq" + kind + x;
                        db.ddl("create sequence " + name + " type " + kind);
                        Set<Long> got = ConcurrentHashMap.newKeySet();
                        AtomicInteger acked = new AtomicInteger();
                        threads(db, t, (s, n) -> {
                            for (int i = 0; i < 300; i++) {
                                try {
                                    got.add(s.getMetadata().getSequenceLibrary().getSequence(name).next());
                                    acked.incrementAndGet();
                                } catch (Exception e) {
                                    t.error(e);
                                }
                            }
                        });
                        out.append(kind).append(" values=").append(acked).append(" distinct=").append(got.size()).append("; ");
                    }
                    return out.toString();
                }),
                new Scenario("inserts", (db, x, t) -> {
                    String c = "Ins" + x;
                    db.ddl("create class " + c, "create property " + c + ".k string", "create index " + c + ".k NOTUNIQUE");
                    AtomicInteger acked = new AtomicInteger();
                    threads(db, t, (s, n) -> {
                        for (int i = 0; i < 500; i++) {
                            try {
                                OElement e = s.newElement(c);
                                e.setProperty("k", "k" + (i % 7));
                                Db.retrying(s, e::save);
                                acked.incrementAndGet();
                            } catch (Exception e) {
                                t.error(e);
                            }
                        }
                    });
                    long counted = db.one("select count(*) as n from " + c);
                    long scanned = db.one("select count(*) as n from " + c + " where nothing is null");
                    long indexed = 0;
                    for (int k = 0; k < 7; k++) indexed += db.one("select count(*) as n from " + c + " where k = 'k" + k + "'");
                    if (db.type == ODatabaseType.PLOCAL) db.reopen();
                    return "acked=" + acked + " count=" + counted + " scan=" + scanned + " byIndex=" + indexed + " afterReopen=" + db.one("select count(*) as n from " + c);
                }));
    }

    static boolean exists(ODatabaseSession s, Object link) {
        if (link == null) return false;
        ORID id = ((com.orientechnologies.orient.core.db.record.OIdentifiable) link).getIdentity();
        try {
            return s.load(id) != null;
        } catch (com.orientechnologies.orient.core.exception.ORecordNotFoundException e) {
            return false;
        }
    }

    static ORID rid(Db db, String query) {
        try (ODatabaseSession s = db.session(); OResultSet r = s.query(query)) {
            return r.next().getIdentity().get();
        }
    }

    interface Worker {
        void run(ODatabaseSession s, int n);
    }

    static void threads(Db db, Tally t, Worker w) throws Exception {
        run(db, t, THREADS, w);
    }

    static void run(Db db, Tally t, int count, Worker w) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(count);
        CyclicBarrier start = new CyclicBarrier(count);
        List<Future<?>> fs = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            int n = i;
            fs.add(pool.submit(() -> {
                try (ODatabaseSession s = db.session()) {
                    start.await();
                    w.run(s, n);
                } catch (Throwable e) {
                    t.errors.merge("thread died: " + brief(e), 1, Integer::sum);
                }
            }));
        }
        for (Future<?> f : fs) f.get(120, TimeUnit.SECONDS);
        pool.shutdown();
    }

    static void await(CyclicBarrier b) {
        try {
            b.await(20, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new IllegalStateException("barrier", e);
        }
    }

    static String brief(Throwable e) {
        String m = e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage()).replaceAll("[\\r\\n]+", " ").replaceAll("#[0-9]+:[0-9]+", "#R").replaceAll("[0-9]{2,}", "N");
        return m.length() > 160 ? m.substring(0, 160) : m;
    }
}
