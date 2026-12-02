import java.sql.*;
import java.util.*;
import java.util.concurrent.*;

/** Agent-free: the DerbyProbeTest workload on 6 plain threads, then touch every row and shut the database down from main under a watchdog. */
public class DerbyLeakMain {
    static final String URL = "jdbc:derby:memory:plain";
    public static void main(String[] a) throws Exception {
        int threads = 6, each = 30;
        try (Connection c = DriverManager.getConnection(URL + ";create=true"); Statement s = c.createStatement()) {
            s.execute("create table t(id int generated always as identity primary key, n int, v varchar(40))");
        }
        CountDownLatch go = new CountDownLatch(1);
        List<Thread> ts = new ArrayList<>();
        int[] errors = new int[1];
        for (int t = 0; t < threads; t++) {
            final int base = t * each;
            Thread th = new Thread(() -> {
                try { go.await(); } catch (InterruptedException e) { return; }
                for (int i = 0; i < each; i++) {
                    int n = base + i + 1;
                    try (Connection c = DriverManager.getConnection(URL)) {
                        try (PreparedStatement p = c.prepareStatement("insert into t(n, v) values(?, ?)")) { p.setInt(1, n); p.setString(2, "v" + n); p.executeUpdate(); }
                        try (PreparedStatement p = c.prepareStatement("select v from t where n = ?")) { p.setInt(1, n); ResultSet r = p.executeQuery(); r.next(); }
                    } catch (Throwable e) { synchronized (errors) { errors[0]++; } }
                }
            });
            th.start();
            ts.add(th);
        }
        go.countDown();
        for (Thread th : ts) th.join();
        Thread watchdog = new Thread(() -> { try { Thread.sleep(60_000); } catch (InterruptedException e) { return; } System.out.println("HANG: main did not finish within 60 s"); System.exit(2); });
        watchdog.setDaemon(true);
        watchdog.start();
        long t0 = System.nanoTime();
        try (Connection c = DriverManager.getConnection(URL); Statement s = c.createStatement()) {
            ResultSet r = s.executeQuery("select count(*) from t");
            r.next();
            int rows = r.getInt(1);
            s.executeUpdate("update t set v = v || 'x'");
            s.execute("create index ix on t(n)");
            s.executeUpdate("delete from t where mod(n, 2) = 0");
            r = s.executeQuery("select count(*) from t");
            r.next();
            System.out.println("rows=" + rows + " afterDelete=" + r.getInt(1) + " workerErrors=" + errors[0]);
        }
        try { DriverManager.getConnection(URL + ";shutdown=true"); } catch (SQLException e) { System.out.println("shutdown: " + e.getSQLState()); }
        System.out.println("main finished in " + (System.nanoTime() - t0) / 1_000_000 + " ms, no hang");
    }
}
