package com.example;

import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Derived state and shared server state: materialized views, symbols, and prepared queries under writers. */
public final class More {
    public static void main(String[] args) throws Exception {
        try (Db db = Db.start(); Connection admin = db.connect()) {
            for (int run = 0; run < 3; run++) {
                matview(db, admin, "m" + run, "", false);
                matview(db, admin, "md" + run, " dedup upsert keys(ts, k)", false);
                matview(db, admin, "ma" + run, "", true);
                symbols(db, admin, "s" + run);
                queries(db, admin, "q" + run);
            }
        }
    }

    /** Writers send out-of-order rows; once quiet, the view must equal the same aggregate over the base table. */
    static void matview(Db db, Connection admin, String t, String extra, boolean ddl) throws Exception {
        Db.exec(admin, "create table " + t + " (ts timestamp, k symbol, v long) timestamp(ts) partition by hour WAL" + extra);
        String query = "select ts, k, sum(v) s, count() n from " + t + " sample by 1m";
        Db.exec(admin, "create materialized view " + t + "_v as (" + query + ") partition by day");
        AtomicInteger acked = new AtomicInteger();
        AtomicInteger changes = new AtomicInteger();
        Map<String, Integer> errors = new ConcurrentSkipListMap<>();
        Runnable beside = !ddl ? null : () -> {
            try (Connection c = db.connect()) {
                Db.exec(c, "alter table " + t + " add column c" + changes.get() + " long");
                changes.incrementAndGet();
                Thread.sleep(25);
            } catch (Exception e) {
                errors.merge("ddl " + Plain.brief(e), 1, Integer::sum);
                Plain.sleep();
            }
        };
        List<Throwable> failures = Plain.run(8, w -> {
            Random random = new Random(w);
            try (Connection c = db.connect()) {
                for (int i = 0; i < 200; i++) {
                    long ts = 1_700_000_000_000_000L + random.nextInt(7200) * 1_000_000L;
                    try (Statement s = c.createStatement()) {
                        s.execute("insert into " + t + " (ts, k, v) values (" + ts + ", 'k" + random.nextInt(3) + "', " + (1 + random.nextInt(100)) + ")");
                        acked.incrementAndGet();
                    } catch (SQLException e) {
                        errors.merge(Plain.brief(e), 1, Integer::sum);
                    }
                }
            }
        }, beside);
        boolean base = Db.applied(admin, t);
        List<String> want = rows(admin, query + " order by ts, k");
        List<String> got = List.of();
        long deadline = System.nanoTime() + 60_000_000_000L;
        while (System.nanoTime() < deadline) {
            got = rows(admin, "select ts, k, s, n from " + t + "_v order by ts, k");
            if (got.equals(want)) break;
            Thread.sleep(200);
        }
        Set<String> diff = new HashSet<>(want);
        diff.removeAll(got);
        System.out.println(t + extra + " MATVIEW ddl=" + ddl + " changes=" + changes + " acked=" + acked + " baseRows=" + Db.one(admin, "select count() from " + t)
                + " buckets=" + want.size() + " viewBuckets=" + got.size() + " wrongBuckets=" + diff.size() + " " + status(admin, t + "_v")
                + " baseApplied=" + base + " " + errors + Plain.brief(failures));
    }

    static String status(Connection c, String view) throws SQLException {
        return "status=" + rows(c, "select view_status, invalidation_reason from materialized_views() where view_name = '" + view + "'");
    }

    static List<String> rows(Connection c, String sql) throws SQLException {
        List<String> out = new ArrayList<>();
        try (Statement s = c.createStatement(); ResultSet r = s.executeQuery(sql)) {
            int n = r.getMetaData().getColumnCount();
            while (r.next()) {
                StringBuilder b = new StringBuilder();
                for (int i = 1; i <= n; i++) b.append(r.getString(i)).append('|');
                out.add(b.toString());
            }
        }
        return out;
    }

    /** Every row carries a symbol derived from its numbers: concurrent new symbols must not cross over. */
    static void symbols(Db db, Connection admin, String t) throws Exception {
        Plain.create(admin, t, "WAL", "");
        AtomicInteger acked = new AtomicInteger();
        Map<String, Integer> errors = new ConcurrentSkipListMap<>();
        List<Throwable> failures = Plain.run(8, w -> {
            try (Connection c = db.connect();
                    PreparedStatement p = c.prepareStatement("insert into " + t + " (ts, w, i, s, extra) values (now(), ?, ?, ?, 1)")) {
                for (int i = 0; i < 300; i++) {
                    p.setInt(1, w);
                    p.setInt(2, i);
                    p.setString(3, "sym-" + (i % 2 == 0 ? w + "-" + i : "shared-" + i));
                    try {
                        p.execute();
                        acked.incrementAndGet();
                    } catch (SQLException e) {
                        errors.merge(Plain.brief(e), 1, Integer::sum);
                    }
                }
            }
        }, null);
        boolean ok = Db.applied(admin, t);
        long wrong = Db.one(admin, "select count() from " + t + " where s::string != case when i % 2 = 0 then concat('sym-', w, '-', i) else concat('sym-shared-', i) end");
        System.out.println(t + " SYMBOLS acked=" + acked + " rows=" + Db.one(admin, "select count() from " + t) + " wrongSymbol=" + wrong + " applied=" + ok + " " + errors + Plain.brief(failures));
    }

    /** Readers each ask for their own writer id while the table takes rows and new columns. */
    static void queries(Db db, Connection admin, String t) throws Exception {
        Plain.create(admin, t, "WAL", "");
        for (int w = 0; w < 8; w++) {
            Db.exec(admin, "insert into " + t + " (ts, w, i, s, extra) values (now(), " + w + ", 0, 'w" + w + "', 1)");
        }
        Db.applied(admin, t);
        AtomicInteger answers = new AtomicInteger();
        AtomicInteger foreign = new AtomicInteger();
        AtomicInteger backwards = new AtomicInteger();
        AtomicInteger changes = new AtomicInteger();
        Map<String, Integer> errors = new ConcurrentSkipListMap<>();
        Runnable beside = () -> {
            try (Connection c = db.connect()) {
                int n = changes.get();
                Db.exec(c, "alter table " + t + " add column c" + n + " long");
                Db.exec(c, "insert into " + t + " (ts, w, i, s, extra) values (now(), " + (n % 8) + ", " + (n + 1) + ", 'w" + (n % 8) + "', 1)");
                changes.incrementAndGet();
                Thread.sleep(10);
            } catch (Exception e) {
                errors.merge("ddl " + Plain.brief(e), 1, Integer::sum);
                Plain.sleep();
            }
        };
        List<Throwable> failures = Plain.run(8, w -> {
            try (Connection c = db.connect();
                    PreparedStatement p = c.prepareStatement("select w, s, count() n from " + t + " where w = ? and s = ?")) {
                long last = 0;
                for (int i = 0; i < 400; i++) {
                    p.setInt(1, w);
                    p.setString(2, "w" + w);
                    try (ResultSet r = p.executeQuery()) {
                        long n = 0;
                        while (r.next()) {
                            if (r.getInt(1) != w || !("w" + w).equals(r.getString(2))) foreign.incrementAndGet();
                            n = r.getLong(3);
                        }
                        if (n < last) backwards.incrementAndGet();
                        last = n;
                        answers.incrementAndGet();
                    } catch (SQLException e) {
                        errors.merge(Plain.brief(e), 1, Integer::sum);
                    }
                }
            }
        }, beside);
        System.out.println(t + " QUERIES answers=" + answers + " foreignRows=" + foreign + " countWentBackwards=" + backwards + " changes=" + changes + " " + errors + Plain.brief(failures));
    }
}
