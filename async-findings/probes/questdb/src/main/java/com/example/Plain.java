package com.example;

import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Plain QuestDB, no async-test-lib: is every row the server acknowledged there afterwards? */
public final class Plain {
    static final int WRITERS = 8;
    static final int PER = 150;

    public static void main(String[] args) throws Exception {
        try (Db db = Db.start(); Connection admin = db.connect()) {
            for (int run = 0; run < 3; run++) {
                inserts(db, admin, "w" + run, "WAL", null);
                inserts(db, admin, "n" + run, "BYPASS WAL", null);
                dedup(db, admin, "d" + run, null);
                inserts(db, admin, "a" + run, "WAL", "add");
                inserts(db, admin, "t" + run, "WAL", "type");
                inserts(db, admin, "x" + run, "WAL", "drop");
                dedup(db, admin, "e" + run, "add");
                counter(db, admin, "c" + run);
                pairs(db, admin, "p" + run);
                inserts(db, admin, "r" + run, "WAL", "rename");
            }
        }
    }

    static void create(Connection admin, String t, String wal, String extra) throws SQLException {
        Db.exec(admin, "create table " + t + " (ts timestamp, w int, i int, s symbol, extra int) timestamp(ts) partition by hour " + wal + extra);
    }

    static List<Throwable> run(int threads, ThrowingInt body, Runnable beside) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        AtomicBoolean stop = new AtomicBoolean();
        CountDownLatch go = new CountDownLatch(1);
        List<Throwable> failures = new CopyOnWriteArrayList<>();
        List<Future<?>> fs = new ArrayList<>();
        for (int w = 0; w < threads; w++) {
            int me = w;
            fs.add(pool.submit(() -> {
                try {
                    go.await();
                    body.run(me);
                } catch (Throwable e) {
                    failures.add(e);
                }
            }));
        }
        Thread side = beside == null ? null : new Thread(() -> {
            while (!stop.get()) beside.run();
        });
        go.countDown();
        if (side != null) side.start();
        for (Future<?> f : fs) f.get(240, TimeUnit.SECONDS);
        stop.set(true);
        if (side != null) side.join();
        pool.shutdown();
        return failures;
    }

    interface ThrowingInt {
        void run(int w) throws Exception;
    }

    /** Rows acknowledged against rows found, optionally with schema changes running beside the writers. */
    static void inserts(Db db, Connection admin, String t, String wal, String ddl) throws Exception {
        create(admin, t, wal, "");
        Set<Long> acked = ConcurrentHashMap.newKeySet();
        Map<String, Integer> errors = new ConcurrentSkipListMap<>();
        AtomicReference<String> name = new AtomicReference<>(t);
        AtomicInteger changes = new AtomicInteger();
        Runnable beside = ddl == null ? null : () -> {
            try (Connection c = db.connect()) {
                int n = changes.get();
                switch (ddl) {
                    case "add" -> Db.exec(c, "alter table " + t + " add column c" + n + " long");
                    case "type" -> Db.exec(c, "alter table " + t + " alter column extra type " + (n % 2 == 0 ? "long" : "int"));
                    case "drop" -> {
                        Db.exec(c, "alter table " + t + " add column d long");
                        Db.exec(c, "alter table " + t + " drop column d");
                    }
                    case "rename" -> {
                        String next = n % 2 == 0 ? t + "_moved" : t;
                        Db.exec(c, "rename table " + name.get() + " to " + next);
                        name.set(next);
                    }
                    default -> throw new IllegalStateException(ddl);
                }
                changes.incrementAndGet();
                Thread.sleep(20);
            } catch (Exception e) {
                errors.merge("ddl " + brief(e), 1, Integer::sum);
                sleep();
            }
        };
        List<Throwable> failures = run(WRITERS, w -> {
            try (Connection c = db.connect()) {
                for (int i = 0; i < PER; i++) {
                    try (Statement s = c.createStatement()) {
                        s.execute("insert into " + name.get() + " (ts, w, i, s, extra) values (now(), " + w + ", " + i + ", 's" + (i % 37) + "', 1)");
                        acked.add(w * 100000L + i);
                    } catch (SQLException e) {
                        errors.merge(brief(e), 1, Integer::sum);
                    }
                }
            }
        }, beside);
        String end = name.get();
        boolean ok = !wal.equals("WAL") || Db.applied(admin, end);
        report(admin, t + " " + wal + " ddl=" + ddl + " changes=" + changes, end, acked, ok, errors, failures);
    }

    /** Several writers send the same keys to a deduplicating table: one row per key must remain. */
    static void dedup(Db db, Connection admin, String t, String ddl) throws Exception {
        create(admin, t, "WAL", " dedup upsert keys(ts, i)");
        Set<Integer> acked = ConcurrentHashMap.newKeySet();
        Map<String, Integer> errors = new ConcurrentSkipListMap<>();
        AtomicInteger changes = new AtomicInteger();
        Runnable beside = ddl == null ? null : () -> {
            try (Connection c = db.connect()) {
                Db.exec(c, "alter table " + t + " add column c" + changes.get() + " long");
                changes.incrementAndGet();
                Thread.sleep(20);
            } catch (Exception e) {
                errors.merge("ddl " + brief(e), 1, Integer::sum);
                sleep();
            }
        };
        List<Throwable> failures = run(WRITERS, w -> {
            try (Connection c = db.connect()) {
                for (int i = 0; i < PER; i++) {
                    try (Statement s = c.createStatement()) {
                        s.execute("insert into " + t + " (ts, w, i, s, extra) values (" + (1_700_000_000_000_000L + i) + ", " + w + ", " + i + ", 'k', 1)");
                        acked.add(i);
                    } catch (SQLException e) {
                        errors.merge(brief(e), 1, Integer::sum);
                    }
                }
            }
        }, beside);
        boolean ok = Db.applied(admin, t);
        System.out.println(t + " DEDUP ddl=" + ddl + " changes=" + changes + " keysAcked=" + acked.size() + " rows=" + Db.one(admin, "select count() from " + t)
                + " distinctKeys=" + Db.one(admin, "select count_distinct(i) from " + t) + " applied=" + ok + " " + errors + brief(failures));
    }

    /** update v = v + 1 from many connections. */
    static void counter(Db db, Connection admin, String t) throws Exception {
        Db.exec(admin, "create table " + t + " (ts timestamp, v long) timestamp(ts) partition by day WAL");
        Db.exec(admin, "insert into " + t + " values (1700000000000000, 0)");
        Db.applied(admin, t);
        AtomicInteger acked = new AtomicInteger();
        Map<String, Integer> errors = new ConcurrentSkipListMap<>();
        List<Throwable> failures = run(WRITERS, w -> {
            try (Connection c = db.connect()) {
                for (int i = 0; i < 50; i++) {
                    try (Statement s = c.createStatement()) {
                        s.execute("update " + t + " set v = v + 1");
                        acked.incrementAndGet();
                    } catch (SQLException e) {
                        errors.merge(brief(e), 1, Integer::sum);
                    }
                }
            }
        }, null);
        boolean ok = Db.applied(admin, t);
        System.out.println(t + " COUNTER acked=" + acked + " value=" + Db.one(admin, "select v from " + t) + " applied=" + ok + " " + errors + brief(failures));
    }

    /** Two rows per transaction: a reader must never see an odd count, and none may be missing. */
    static void pairs(Db db, Connection admin, String t) throws Exception {
        create(admin, t, "WAL", "");
        AtomicInteger committed = new AtomicInteger();
        AtomicInteger odd = new AtomicInteger();
        AtomicInteger reads = new AtomicInteger();
        Map<String, Integer> errors = new ConcurrentSkipListMap<>();
        Runnable reader = () -> {
            try (Connection c = db.connect()) {
                if (Db.one(c, "select count() from " + t) % 2 != 0) odd.incrementAndGet();
                reads.incrementAndGet();
            } catch (Exception e) {
                errors.merge("read " + brief(e), 1, Integer::sum);
                sleep();
            }
        };
        List<Throwable> failures = run(WRITERS, w -> {
            try (Connection c = db.connect()) {
                c.setAutoCommit(false);
                for (int i = 0; i < 100; i++) {
                    try (Statement s = c.createStatement()) {
                        for (int k = 0; k < 2; k++) {
                            s.execute("insert into " + t + " (ts, w, i, s, extra) values (now(), " + w + ", " + i + ", 'p', " + k + ")");
                        }
                        c.commit();
                        committed.incrementAndGet();
                    } catch (SQLException e) {
                        errors.merge(brief(e), 1, Integer::sum);
                        c.rollback();
                    }
                }
            }
        }, reader);
        boolean ok = Db.applied(admin, t);
        System.out.println(t + " PAIRS committed=" + committed + " rows=" + Db.one(admin, "select count() from " + t) + " reads=" + reads + " oddReads=" + odd
                + " applied=" + ok + " " + errors + brief(failures));
    }

    static void report(Connection admin, String label, String t, Set<Long> acked, boolean applied,
            Map<String, Integer> errors, List<Throwable> failures) throws SQLException {
        Set<Long> found = new HashSet<>();
        long rows = 0;
        try (Statement s = admin.createStatement(); ResultSet r = s.executeQuery("select w, i from " + t)) {
            while (r.next()) {
                rows++;
                found.add(r.getInt(1) * 100000L + r.getInt(2));
            }
        }
        long missing = acked.stream().filter(k -> !found.contains(k)).count();
        long unacked = found.stream().filter(k -> !acked.contains(k)).count();
        System.out.println(label + " acked=" + acked.size() + " rows=" + rows + " ackedButMissing=" + missing + " foundButNotAcked=" + unacked
                + " duplicated=" + (rows - found.size()) + " applied=" + applied + " " + errors + brief(failures));
    }

    static String brief(Throwable e) {
        String m = String.valueOf(e.getMessage()).replaceAll("\\s+", " ").replaceAll("\\d{3,}", "N");
        return m.length() > 110 ? m.substring(0, 110) : m;
    }

    static String brief(List<Throwable> f) {
        return f.isEmpty() ? "" : " THREADS FAILED " + f.size() + ": " + brief(f.get(0));
    }

    static void sleep() {
        try {
            Thread.sleep(20);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
