package com.example.corpus;

import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKMatcher;
import com.nimbusds.jose.jwk.JWKSelector;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.gen.OctetSequenceKeyGenerator;
import com.nimbusds.jose.jwk.source.JWKSetCacheRefreshEvaluator;
import com.nimbusds.jose.jwk.source.JWKSetSource;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.jwk.source.JWKSourceBuilder;
import com.nimbusds.jose.proc.SecurityContext;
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
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTestConfig;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.AsyncTestRunner;
import se.deversity.asynctest.OperationHistory;
import se.deversity.asynctest.SequentialSpec;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Two third-party defects that no detector reports, because every access is legal and only the
 * order of whole operations is wrong, written as {@link OperationHistory} checks (#1718). Each
 * stands beside the same library, used without the cache that goes wrong, which must stay silent.
 *
 * <ul>
 *   <li><strong>MyBatis</strong> (async-findings report 44): a session that read a row before
 *       another session's write, and commits after it, puts the old row into the second-level
 *       cache. Every later session then reads it.</li>
 *   <li><strong>nimbus-jose-jwt</strong> (report 43): a lookup that waits behind a fetch which began
 *       before a key was published takes that fetch as its own, and misses the key. This may be by
 *       design; what is pinned is that the check sees it.</li>
 * </ul>
 *
 * <p>The bad timing is forced, so the result is the same on any machine.
 */
class LinearizabilityLibraryDefectTest {

    private static final int WAIT_SECONDS = 20;

    private static AsyncFindings run(Runnable body) throws Throwable {
        return AsyncTestRunner.run(AsyncTestConfig.builder().threads(2).invocations(1)
                .useVirtualThreads(false).timeoutMs(120_000).licenseMockMode(true).build(), body::run);
    }

    /** The finding must be the verdict, not a size bound or an undecided search. */
    private static void assertNotLinearizable(AsyncFindings findings) {
        findings.assertReported("Linearizability");
        assertTrue(findings.violationsFrom("Linearizability").stream()
                        .anyMatch(v -> v.message().contains("is not linearizable")),
                findings.violationsFrom("Linearizability").toString());
    }

    // --- MyBatis: the second-level cache

    /** What both mappers do. */
    public interface Accounts {
        int balance();

        int bump();
    }

    /** The mapper with the second-level cache on. */
    @CacheNamespace
    public interface CachedAccounts extends Accounts {
        @Override
        @Select("select balance from accounts where id = 1")
        int balance();

        @Override
        @Update("update accounts set balance = balance + 1 where id = 1")
        int bump();
    }

    /** The same mapper without it. */
    public interface UncachedAccounts extends Accounts {
        @Override
        @Select("select balance from accounts where id = 1")
        int balance();

        @Override
        @Update("update accounts set balance = balance + 1 where id = 1")
        int bump();
    }

    /** One account with balance 0, in an in-memory database of its own. */
    private static final class Bank {
        private static final AtomicInteger DATABASES = new AtomicInteger();

        private final Class<? extends Accounts> mapper;
        private final SqlSessionFactory factory;

        Bank(Class<? extends Accounts> mapper) {
            this.mapper = mapper;
            JdbcDataSource source = new JdbcDataSource();
            source.setURL("jdbc:h2:mem:bank" + DATABASES.incrementAndGet() + ";DB_CLOSE_DELAY=-1");
            try (Connection c = source.getConnection(); Statement s = c.createStatement()) {
                s.execute("create table accounts(id int primary key, balance int)");
                s.execute("insert into accounts values(1, 0)");
            } catch (SQLException e) {
                throw new IllegalStateException(e);
            }
            Configuration configuration =
                    new Configuration(new Environment("corpus", new JdbcTransactionFactory(), source));
            configuration.addMapper(mapper);
            factory = new SqlSessionFactoryBuilder().build(configuration);
        }

        /** Reads in a session of its own, doing {@code beforeCommit} between the read and the commit. */
        int read(Runnable beforeCommit) {
            try (SqlSession session = factory.openSession()) {
                int balance = session.getMapper(mapper).balance();
                beforeCommit.run();
                session.commit();
                return balance;
            }
        }

        void bump() {
            try (SqlSession session = factory.openSession()) {
                session.getMapper(mapper).bump();
                session.commit();
            }
        }
    }

    private static final SequentialSpec<int[]> ACCOUNT = SequentialSpec.of(() -> new int[1], int[]::clone,
            (state, op, arg) -> {
                if (op.equals("bump")) {
                    state[0]++;
                    return null;
                }
                return state[0];
            });

    /** One worker reads, the other bumps before that reader commits, and then both read again. */
    private static AsyncFindings readAcrossAWrite(Class<? extends Accounts> mapper) throws Throwable {
        OperationHistory<Bank> history = OperationHistory.of(() -> new Bank(mapper)).verifiedAgainst(ACCOUNT);
        AtomicInteger roles = new AtomicInteger();
        return run(() -> {
            Bank bank = history.subject();
            if (roles.getAndIncrement() == 0) {
                history.call("read", null, () -> bank.read(() -> {
                    AsyncTestContext.rendezvous(); // the row is read
                    AsyncTestContext.rendezvous(); // the write is committed
                }));
            } else {
                AsyncTestContext.rendezvous();
                history.run("bump", null, bank::bump);
                AsyncTestContext.rendezvous();
            }
            AsyncTestContext.rendezvous();
            history.call("read", null, () -> bank.read(() -> { }));
        });
    }

    @Test
    void mybatisSecondLevelCacheIsNotLinearizable() throws Throwable {
        assertNotLinearizable(readAcrossAWrite(CachedAccounts.class));
    }

    @Test
    void mybatisWithoutTheCacheIsLinearizable() throws Throwable {
        readAcrossAWrite(UncachedAccounts.class).assertNotReported("Linearizability");
    }

    // --- nimbus-jose-jwt: the caching key source

    private static final int PUBLISHED_AT_START = 0;
    private static final int NEW_KEY = 1;
    private static final int UNKNOWN_KEY = 2;

    /** A key set that holds its second fetch, the snapshot already taken, until {@link #release}. */
    private static final class KeyServer {
        private final List<JWK> published = new CopyOnWriteArrayList<>();
        private final AtomicInteger fetches = new AtomicInteger();
        private final CountDownLatch snapshotTaken = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private final JWKSource<SecurityContext> source;

        KeyServer(boolean cached) {
            publish(PUBLISHED_AT_START);
            JWKSetSource<SecurityContext> server = new JWKSetSource<>() {
                @Override
                public JWKSet getJWKSet(JWKSetCacheRefreshEvaluator evaluator, long now, SecurityContext context) {
                    int fetch = fetches.incrementAndGet();
                    JWKSet snapshot = new JWKSet(new ArrayList<>(published));
                    if (fetch == 2) {
                        snapshotTaken.countDown();
                        await(release);
                    }
                    return snapshot;
                }

                @Override
                public void close() {
                    // nothing to close
                }
            };
            JWKSourceBuilder<SecurityContext> builder =
                    JWKSourceBuilder.create(server).refreshAheadCache(false).rateLimited(false);
            source = (cached ? builder.cache(600_000, 60_000) : builder.cache(false)).build();
            lookup(PUBLISHED_AT_START); // fetch 1
        }

        void publish(int key) {
            try {
                published.add(new OctetSequenceKeyGenerator(256).keyID("k" + key).generate());
            } catch (com.nimbusds.jose.JOSEException e) {
                throw new IllegalStateException(e);
            }
        }

        boolean lookup(int key) {
            try {
                return !source.get(new JWKSelector(new JWKMatcher.Builder().keyID("k" + key).build()), null).isEmpty();
            } catch (com.nimbusds.jose.KeySourceException e) {
                throw new IllegalStateException(e);
            }
        }

        /** Releases the held fetch once {@code lookup} waits inside nimbus, or has returned. */
        void releaseOnceWaiting(Thread lookup, CountDownLatch returned) {
            Thread releaser = new Thread(() -> {
                long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS / 2);
                while (returned.getCount() > 0 && System.nanoTime() < end && !waitsInNimbus(lookup)) {
                    Thread.onSpinWait();
                }
                release.countDown();
            });
            releaser.setDaemon(true);
            releaser.start();
        }

        private static boolean waitsInNimbus(Thread thread) {
            Thread.State state = thread.getState();
            if (state != Thread.State.WAITING && state != Thread.State.TIMED_WAITING) {
                return false;
            }
            for (StackTraceElement frame : thread.getStackTrace()) {
                if (frame.getClassName().startsWith("com.nimbusds.")) {
                    return true;
                }
            }
            return false;
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(WAIT_SECONDS, TimeUnit.SECONDS)) {
                throw new IllegalStateException("the other worker never arrived");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static final SequentialSpec<boolean[]> ONE_KEY = SequentialSpec.of(() -> new boolean[1], boolean[]::clone,
            (state, op, key) -> {
                if (op.equals("publish")) {
                    state[0] = true;
                    return null;
                }
                return state[0];
            });

    /** A key is published, and then looked up, while a fetch that began before it is still running. */
    private static AsyncFindings lookupBehindAnOlderFetch(boolean cached) throws Throwable {
        OperationHistory<KeyServer> history =
                OperationHistory.of(() -> new KeyServer(cached)).verifiedAgainst(ONE_KEY, (op, key) -> key);
        AtomicInteger roles = new AtomicInteger();
        return run(() -> {
            KeyServer keys = history.subject();
            if (roles.getAndIncrement() == 0) {
                history.call("lookup", UNKNOWN_KEY, () -> keys.lookup(UNKNOWN_KEY)); // the held fetch
                return;
            }
            await(keys.snapshotTaken);
            history.run("publish", NEW_KEY, () -> keys.publish(NEW_KEY));
            CountDownLatch returned = new CountDownLatch(1);
            keys.releaseOnceWaiting(Thread.currentThread(), returned);
            try {
                history.call("lookup", NEW_KEY, () -> keys.lookup(NEW_KEY));
            } finally {
                returned.countDown();
            }
        });
    }

    @Test
    void nimbusCachedKeysAreNotLinearizable() throws Throwable {
        assertNotLinearizable(lookupBehindAnOlderFetch(true));
    }

    @Test
    void nimbusWithoutTheCacheIsLinearizable() throws Throwable {
        lookupBehindAnOlderFetch(false).assertNotReported("Linearizability");
    }
}
