package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.atomikos.icatch.jta.UserTransactionManager;
import com.atomikos.jdbc.AtomikosDataSourceBean;
import jakarta.transaction.RollbackException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.HashSet;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/**
 * Each transaction writes one row into each of two XA databases and commits between 0.9 and 2.5
 * seconds after it began, around the moment its one-second timeout is enforced. A commit that returned must leave the row in both; a transaction that
 * was reported rolled back must leave it in neither.
 */
class AtomikosTimeoutProbeTest {
    static UserTransactionManager tm;
    static AtomikosDataSourceBean left, right;
    static final AtomicInteger bodies = new AtomicInteger();
    static final Set<Integer> reportedCommitted = ConcurrentHashMap.newKeySet(), reportedFailed = ConcurrentHashMap.newKeySet();
    static final Map<String, Integer> failures = new ConcurrentHashMap<>();
    static final java.util.Queue<Long> okAt = new java.util.concurrent.ConcurrentLinkedQueue<>(), failedAt = new java.util.concurrent.ConcurrentLinkedQueue<>();

    @BeforeAll
    static void start() throws Exception {
        Path dir = Files.createTempDirectory("atomikos");
        System.setProperty("com.atomikos.icatch.log_base_dir", dir.toString());
        System.setProperty("com.atomikos.icatch.registered", "true");
        System.setProperty("com.atomikos.icatch.default_jta_timeout", "30000");
        tm = new UserTransactionManager();
        tm.init();
        left = source("left", dir);
        right = source("right", dir);
    }

    static AtomikosDataSourceBean source(String name, Path dir) throws Exception {
        AtomikosDataSourceBean bean = new AtomikosDataSourceBean();
        bean.setUniqueResourceName(name);
        bean.setXaDataSourceClassName("org.h2.jdbcx.JdbcDataSource");
        Properties p = new Properties();
        p.setProperty("URL", "jdbc:h2:file:" + dir.resolve(name).toString().replace('\\', '/') + ";LOCK_TIMEOUT=10000");
        bean.setXaProperties(p);
        bean.setPoolSize(10);
        bean.init();
        try (Connection c = bean.getConnection(); Statement s = c.createStatement()) {
            s.execute("create table if not exists entry(id int primary key)");
        }
        return bean;
    }

    @AsyncTest(threads = 8, invocations = 40, detectAll = true, timeoutMs = 300000)
    void commitAsTheTimeoutFires() {
        int id = bodies.incrementAndGet();
        try {
            tm.setTransactionTimeout(1);
            tm.begin();
            long begun = System.nanoTime();
            long deadline = begun + 1_000_000_000L;
            try {
                try (Connection c = left.getConnection(); Statement s = c.createStatement()) {
                    s.execute("insert into entry values (" + id + ")");
                }
                try (Connection c = right.getConnection(); Statement s = c.createStatement()) {
                    s.execute("insert into entry values (" + id + ")");
                }
                long wait = (deadline - System.nanoTime()) / 1_000_000 + ThreadLocalRandom.current().nextInt(-100, 1501);
                if (wait > 0) Thread.sleep(wait);
                long at = (System.nanoTime() - begun) / 1_000_000;
                tm.commit();
                reportedCommitted.add(id);
                okAt.add(at);
            } catch (Exception e) {
                reportedFailed.add(id);
                failedAt.add((System.nanoTime() - begun) / 1_000_000);
                if (!(e instanceof RollbackException)) {
                    failures.merge(e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage()).replaceAll("\\d+", "N"), 1, Integer::sum);
                }
                if (tm.getTransaction() != null) tm.rollback();
            }
        } catch (Exception e) {
            failures.merge("outer " + e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage()).replaceAll("\\d+", "N"), 1, Integer::sum);
        }
    }

    static Set<Integer> rows(AtomikosDataSourceBean bean) throws Exception {
        Set<Integer> ids = new HashSet<>();
        try (Connection c = bean.getConnection(); Statement s = c.createStatement(); ResultSet r = s.executeQuery("select id from entry")) {
            while (r.next()) ids.add(r.getInt(1));
        }
        return ids;
    }

    @AfterAll
    static void verify() throws Exception {
        Thread.sleep(5000);
        tm.setTransactionTimeout(30);
        tm.begin();
        Set<Integer> l = rows(left), r = rows(right);
        tm.commit();
        long onlyOne = java.util.stream.IntStream.rangeClosed(1, bodies.get()).filter(i -> l.contains(i) != r.contains(i)).count();
        long lost = reportedCommitted.stream().filter(i -> !l.contains(i) || !r.contains(i)).count();
        long kept = reportedFailed.stream().filter(i -> l.contains(i) || r.contains(i)).count();
        System.out.println("PROBE atomikos bodies=" + bodies + " commitReturned=" + reportedCommitted.size() + " reportedFailed=" + reportedFailed.size()
                + " rowsLeft=" + l.size() + " rowsRight=" + r.size() + " inOnlyOneDatabase=" + onlyOne + " committedButMissing=" + lost
                + " failedButKept=" + kept + " latestCommitAskedAtMs=" + okAt.stream().mapToLong(Long::longValue).max().orElse(-1) + " earliestFailureAtMs=" + failedAt.stream().mapToLong(Long::longValue).min().orElse(-1) + " failures=" + failures);
        left.close();
        right.close();
        tm.close();
        assertEquals(0, onlyOne, "half a transaction");
        assertEquals(0, lost, "commit returned but the row is missing");
        assertEquals(0, kept, "reported failed but the row is there");
    }
}
