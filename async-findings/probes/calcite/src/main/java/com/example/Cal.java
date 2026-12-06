package com.example;

import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.apache.calcite.adapter.java.ReflectiveSchema;
import org.apache.calcite.jdbc.CalciteConnection;

/** Agent-free scenarios over Calcite's JDBC driver and an in-memory reflective schema. */
public class Cal {
    public static class Emp { public final int id; public final String name; public final int dept; public Emp(int i, String n, int d) { id = i; name = n; dept = d; } }
    public static class Hr { public final Emp[] emps; public Hr(int n) { emps = new Emp[n]; for (int i = 0; i < n; i++) emps[i] = new Emp(i, "e" + i, i % 10); } }

    public static Connection open(Hr hr) throws Exception {
        Properties p = new Properties(); p.setProperty("lex", "JAVA");
        Connection c = DriverManager.getConnection("jdbc:calcite:", p);
        c.unwrap(CalciteConnection.class).getRootSchema().add("hr", new ReflectiveSchema(hr));
        return c;
    }

    /** Each thread has its own connection over one shared Hr instance; query results are checked. */
    public static void perThread(int threads, int per) throws Exception {
        Hr hr = new Hr(1000); AtomicLong ok = new AtomicLong(), wrong = new AtomicLong(), failed = new AtomicLong();
        var ex = Executors.newFixedThreadPool(threads); var fs = new ArrayList<Future<?>>();
        for (int t = 0; t < threads; t++) fs.add(ex.submit(() -> {
            try (Connection c = open(hr)) {
                for (int i = 0; i < per; i++) {
                    int d = ThreadLocalRandom.current().nextInt(10);
                    try (PreparedStatement ps = c.prepareStatement("select count(*) as n, sum(id) as s from hr.emps where dept = ?")) {
                        ps.setInt(1, d); try (ResultSet rs = ps.executeQuery()) { rs.next(); long n = rs.getLong(1), s = rs.getLong(2);
                            long en = 100, es = 0; for (int k = d; k < 1000; k += 10) es += k;
                            if (n == en && s == es) ok.incrementAndGet(); else wrong.incrementAndGet(); }
                    } catch (Throwable e) { failed.incrementAndGet(); if (failed.get() < 3) e.printStackTrace(); }
                }
            } catch (Exception e) { e.printStackTrace(); }
        }));
        for (var f : fs) f.get(); ex.shutdown();
        System.out.println("perThread right=" + ok + " wrong=" + wrong + " failed=" + failed);
    }

    /** One shared connection, one statement per thread, no schema change. */
    public static void sharedConnection(int threads, int per) throws Exception {
        Hr hr = new Hr(1000); AtomicLong ok = new AtomicLong(), wrong = new AtomicLong(), failed = new AtomicLong();
        try (Connection c = open(hr)) {
            var ex = Executors.newFixedThreadPool(threads); var fs = new ArrayList<Future<?>>();
            for (int t = 0; t < threads; t++) fs.add(ex.submit(() -> {
                for (int i = 0; i < per; i++) {
                    int d = ThreadLocalRandom.current().nextInt(10);
                    try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("select count(*) from hr.emps where dept = " + d)) {
                        rs.next(); if (rs.getLong(1) == 100) ok.incrementAndGet(); else wrong.incrementAndGet();
                    } catch (Throwable e) { failed.incrementAndGet(); if (failed.get() < 3) e.printStackTrace(); }
                }
            }));
            for (var f : fs) f.get(); ex.shutdown();
        }
        System.out.println("sharedConnection right=" + ok + " wrong=" + wrong + " failed=" + failed);
    }

    /** Cancel a running query from another thread; then the connection must still work and nothing hangs. */
    public static void cancel(int rounds) throws Exception {
        Hr hr = new Hr(1000); int cancelled = 0, completed = 0, other = 0, hung = 0;
        try (Connection c = open(hr)) {
            var ex = Executors.newCachedThreadPool();
            for (int r = 0; r < rounds; r++) {
                Statement st = c.createStatement();
                var fut = ex.submit(() -> { try (ResultSet rs = st.executeQuery("select count(*) from hr.emps a, hr.emps b, hr.emps cc where a.dept = b.dept")) { rs.next(); return "done"; } catch (SQLException e) { return "sql:" + e.getMessage(); } });
                Thread.sleep(ThreadLocalRandom.current().nextInt(1, 40)); st.cancel();
                try { String res = fut.get(20, TimeUnit.SECONDS); if (res.startsWith("done")) completed++; else if (res.contains("cancel")) cancelled++; else { other++; if (other < 3) System.out.println(res); } }
                catch (TimeoutException e) { hung++; fut.cancel(true); }
                try (Statement s2 = c.createStatement(); ResultSet rs = s2.executeQuery("select count(*) from hr.emps")) { rs.next(); if (rs.getInt(1) != 1000) System.out.println("WRONG after cancel"); }
            }
            ex.shutdownNow();
        }
        System.out.println("cancel cancelled=" + cancelled + " completed=" + completed + " other=" + other + " hung=" + hung);
    }

    /** One shared connection (statements created under a lock to avoid the id race); a writer adds and removes tables in the root schema while readers query. */
    public static void schemaChange(int threads, int per) throws Exception {
        Hr hr = new Hr(1000); AtomicLong ok = new AtomicLong(), wrong = new AtomicLong(), failed = new AtomicLong();
        Object lock = new Object(); AtomicBoolean stop = new AtomicBoolean();
        try (Connection c = open(hr)) {
            var root = c.unwrap(CalciteConnection.class).getRootSchema();
            var ex = Executors.newFixedThreadPool(threads + 1); var fs = new ArrayList<Future<?>>();
            var w = ex.submit(() -> { int i = 0; while (!stop.get()) { String n = "t" + (i++ % 5); root.add(n, new ReflectiveSchema(new Hr(10))); org.apache.calcite.jdbc.CalciteSchema.from(root).removeSubSchema(n); } });
            for (int t = 0; t < threads; t++) fs.add(ex.submit(() -> {
                for (int i = 0; i < per; i++) {
                    int d = ThreadLocalRandom.current().nextInt(10);
                    try { Statement st; synchronized (lock) { st = c.createStatement(); }
                        try (st; ResultSet rs = st.executeQuery("select count(*) from hr.emps where dept = " + d)) { rs.next(); if (rs.getLong(1) == 100) ok.incrementAndGet(); else wrong.incrementAndGet(); }
                    } catch (Throwable e) { failed.incrementAndGet(); if (failed.get() < 3) e.printStackTrace(); }
                }
            }));
            for (var f : fs) f.get(); stop.set(true); w.get(); ex.shutdown();
        }
        System.out.println("schemaChange right=" + ok + " wrong=" + wrong + " failed=" + failed);
    }

    /** Close the connection from another thread while queries run: no hang, errors are SQLExceptions. */
    public static void closeDuring(int rounds) throws Exception {
        int hung = 0, sql = 0, done = 0, other = 0; var ex = Executors.newCachedThreadPool();
        for (int r = 0; r < rounds; r++) {
            Connection c = open(new Hr(1000)); Statement st = c.createStatement();
            var fut = ex.submit(() -> { try (ResultSet rs = st.executeQuery("select count(*) from hr.emps a, hr.emps b where a.dept = b.dept")) { rs.next(); return "done"; } catch (SQLException e) { return "sql"; } catch (Throwable e) { return "other:" + e; } });
            Thread.sleep(ThreadLocalRandom.current().nextInt(1, 60)); try { c.close(); } catch (Throwable e) { System.out.println("close threw " + e); }
            try { String res = fut.get(30, TimeUnit.SECONDS); if (res.equals("done")) done++; else if (res.equals("sql")) sql++; else { other++; System.out.println(res); } } catch (TimeoutException e) { hung++; fut.cancel(true); }
        }
        System.out.println("closeDuring done=" + done + " sql=" + sql + " other=" + other + " hung=" + hung); ex.shutdownNow();
    }

    public static void main(String[] a) throws Exception {
        String s = a.length > 0 ? a[0] : "all";
        int th = Integer.getInteger("threads", 8), per = Integer.getInteger("per", 200);
        if (s.equals("all") || s.equals("per")) perThread(th, per);
        if (s.equals("all") || s.equals("shared")) sharedConnection(th, per);
        if (s.equals("all") || s.equals("cancel")) cancel(Integer.getInteger("rounds", 30));
        if (s.equals("all") || s.equals("schema")) schemaChange(th, per);
        if (s.equals("all") || s.equals("close")) closeDuring(Integer.getInteger("rounds", 30));
        System.exit(0);
    }
}
