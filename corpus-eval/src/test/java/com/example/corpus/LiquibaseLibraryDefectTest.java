package com.example.corpus;

// caught-by #1892: INVARIANT the lock row after update() returns

import liquibase.Liquibase;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

import static com.example.corpus.LibraryDefectRuns.causeChain;
import static com.example.corpus.LibraryDefectRuns.config;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Liquibase 5.0.4: threads of one JVM running {@code update()} at once, each on a database of its
 * own, can return normally and leave that database's changelog lock held, so the next update
 * waits for a lock nobody holds (async-findings report 52, #1892; upstream liquibase#7956, fixed
 * by #7957 after 5.0.4).
 *
 * <p>No detector names it; the invariant does: once {@code update()} has returned, its database's
 * lock row must read unlocked. The twin runs the same updates one at a time under a lock.
 */
class LiquibaseLibraryDefectTest {

    static {
        // Liquibase 5 fetches an analytics config and sends usage events unless told not to;
        // a test has no business phoning home, and CI's egress policy blocks the host anyway.
        System.setProperty("liquibase.analytics.enabled", "false");
    }

    private static final AtomicInteger DATABASES = new AtomicInteger();

    private static String newDatabase() {
        return "jdbc:h2:mem:liquibase" + DATABASES.incrementAndGet() + ";DB_CLOSE_DELAY=-1";
    }

    private static void update(String url) throws Exception {
        try (Connection c = DriverManager.getConnection(url, "sa", "");
                Liquibase liquibase = new Liquibase("asyncfindings/liquibase/changelog.sql", new ClassLoaderResourceAccessor(),
                        DatabaseFactory.getInstance().findCorrectDatabaseImplementation(new JdbcConnection(c)))) {
            liquibase.update("");
        }
    }

    /** Reads the lock row, then drops the database so a run does not keep hundreds in memory. */
    private static boolean lockedAndDrop(String url) throws Exception {
        try (Connection c = DriverManager.getConnection(url, "sa", ""); Statement s = c.createStatement()) {
            boolean locked;
            try (ResultSet r = s.executeQuery("select locked from databasechangeloglock")) {
                r.next();
                locked = r.getBoolean(1);
            }
            s.execute("shutdown");
            return locked;
        }
    }

    private static void run(boolean serialized) throws Throwable {
        String warmUp = newDatabase();
        update(warmUp); // as in the report's repro: the first-use initialisation is not the race
        lockedAndDrop(warmUp);
        Lock lock = new ReentrantLock();
        LibraryDefectRuns.run(config(6, serialized ? 5 : 20).build(), () -> {
            String url = newDatabase();
            if (serialized) {
                lock.lock();
            }
            try {
                update(url);
            } finally {
                if (serialized) {
                    lock.unlock();
                }
            }
            assertFalse(lockedAndDrop(url), "update() returned with its changelog lock still held");
        });
    }

    @Test
    @Tag("async-finding-1892")
    void concurrentUpdatesLeaveLocksHeld() {
        Throwable thrown = assertThrows(Throwable.class, () -> run(false));
        assertTrue(causeChain(thrown).contains("changelog lock still held"), causeChain(thrown));
    }

    @Test
    void oneUpdateAtATimeReleasesEveryLock() throws Throwable {
        run(true);
    }
}
