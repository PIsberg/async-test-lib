package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.ibatis.annotations.CacheNamespace;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;

/**
 * One row behind a mapper with the second-level cache on. In every round three sessions read the balance and do a
 * little work before they commit, and three add one to it and commit. After the round, a new session must read what
 * the database holds (reads and writes are spread over a few milliseconds so that some reads miss the cache
 * between two writers' commits). MyBatis 3.6.0 puts a reader's buffered row into the cache when the reader commits, even if a
 * writer committed (and cleared the cache) after the read, so the cache keeps a balance the database no longer has.
 * Focused form of MyBatisCacheProbeTest, which saw this in 1 of 3 runs.
 */
class StaleCacheProbeTest {
    @CacheNamespace
    public interface Accounts {
        @Select("select balance from accounts where id = 1")
        int balance();

        @Update("update accounts set balance = balance + 1 where id = 1")
        int add();
    }

    static final int THREADS = 6;
    static JdbcDataSource ds;
    static SqlSessionFactory factory;
    static final AtomicInteger bodies = new AtomicInteger(), rounds = new AtomicInteger(), staleRounds = new AtomicInteger();

    @BeforeAll
    static void start() throws Exception {
        ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:stalecache;DB_CLOSE_DELAY=-1");
        try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
            s.execute("create table accounts(id int primary key, balance int)");
            s.execute("insert into accounts values(1, 0)");
        }
        Configuration cfg = new Configuration(new Environment("t", new JdbcTransactionFactory(), ds));
        cfg.addMapper(Accounts.class);
        factory = new SqlSessionFactoryBuilder().build(cfg);
    }

    @AsyncTest(threads = THREADS, invocations = 100, timeoutMs = 300_000)
    void readOrWriteThenCompareTheCache() throws Exception {
        int n = bodies.getAndIncrement();
        try (SqlSession s = factory.openSession()) {
            Accounts accounts = s.getMapper(Accounts.class);
            Thread.sleep(java.util.concurrent.ThreadLocalRandom.current().nextInt(6));   // spread reads and writes over the round
            if (n % 2 == 0) {
                accounts.balance();
                Thread.sleep(20);             // the reader does some work before its transaction ends
            } else {
                accounts.add();
            }
            s.commit();
        }
        AsyncTestContext.rendezvous();        // every session of this round has committed
        if (n % THREADS == 0) {
            int cached;
            try (SqlSession s = factory.openSession()) {
                cached = s.getMapper(Accounts.class).balance();
            }
            rounds.incrementAndGet();
            if (cached != database()) {
                staleRounds.incrementAndGet();
            }
        }
    }

    static int database() throws Exception {
        try (Connection c = ds.getConnection(); Statement s = c.createStatement();
             ResultSet r = s.executeQuery("select balance from accounts where id = 1")) {
            r.next();
            return r.getInt(1);
        }
    }

    @AfterAll
    static void theCacheNeverKeptAnOldBalance() {
        System.out.println("RESULT rounds=" + rounds + " roundsEndingWithAnOldBalanceCached=" + staleRounds);
        assertEquals(0, staleRounds.get(), "rounds after which a new session read a balance the database no longer held");
    }
}
