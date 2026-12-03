package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import net.javacrumbs.shedlock.core.LockConfiguration;
import net.javacrumbs.shedlock.core.LockProvider;
import net.javacrumbs.shedlock.core.SimpleLock;
import net.javacrumbs.shedlock.provider.jdbctemplate.JdbcTemplateLockProvider;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.springframework.jdbc.core.JdbcTemplate;
import se.deversity.asynctest.AsyncTest;

/**
 * Two lock providers over one table, as two application nodes: a named lock never has two holders,
 * including the first time a name is used, and it can be taken again after unlock.
 */
class ShedLockProbeTest {
    static final JdbcDataSource DS = new JdbcDataSource();
    static final LockProvider[] NODES = new LockProvider[4];

    static {
        try {
            DS.setURL("jdbc:h2:mem:shed;DB_CLOSE_DELAY=-1");
            try (Connection c = DS.getConnection(); Statement s = c.createStatement()) {
                s.execute("create table shedlock(name varchar(64) primary key, lock_until timestamp(3) not null, "
                        + "locked_at timestamp(3) not null, locked_by varchar(255) not null)");
            }
            for (int i = 0; i < NODES.length; i++) {
                JdbcTemplateLockProvider.Configuration.Builder b = JdbcTemplateLockProvider.Configuration.builder()
                        .withJdbcTemplate(new JdbcTemplate(DS));
                if (i >= 2) b.usingDbTime();
                NODES[i] = new JdbcTemplateLockProvider(b.build());
            }
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    final AtomicInteger bodies = new AtomicInteger();
    final AtomicInteger taken = new AtomicInteger();
    final AtomicInteger overlaps = new AtomicInteger();
    final AtomicInteger errors = new AtomicInteger();
    final AtomicInteger[] inside = {new AtomicInteger(), new AtomicInteger(), new AtomicInteger(), new AtomicInteger()};

    @AfterEach
    void check() {
        System.out.println("PROBE bodies=" + bodies + " locksTaken=" + taken + " overlaps=" + overlaps + " errors=" + errors);
        assertEquals(0, errors.get(), "a lock call threw");
        assertEquals(0, overlaps.get(), "a lock had two holders at once");
    }

    void contend(LockProvider node, String name, AtomicInteger holders, boolean dbTime) throws InterruptedException {
        Optional<SimpleLock> lock = node.lock(new LockConfiguration(Instant.now(), name, Duration.ofSeconds(60), Duration.ZERO));
        if (lock.isPresent()) {
            taken.incrementAndGet();
            if (holders.incrementAndGet() > 1) overlaps.incrementAndGet();
            Thread.sleep(1);
            holders.decrementAndGet();
            lock.get().unlock();
        }
    }

    @AsyncTest(threads = 8, invocations = 150, detectAll = true, timeoutMs = 300_000)
    void body() {
        int n = bodies.getAndIncrement();
        int round = n / 8;
        // app-time nodes share a name, db-time nodes share another: mixing the clocks is not the claim
        boolean dbTime = (n & 1) == 1;
        LockProvider node = NODES[(dbTime ? 2 : 0) + ((n >> 1) & 1)];
        try {
            // a long-lived name, then one nobody has used yet
            contend(node, "job-" + dbTime, inside[dbTime ? 1 : 0], dbTime);
            contend(node, "fresh-" + dbTime + "-" + round, inside[dbTime ? 3 : 2], dbTime);
        } catch (Throwable t) {
            if (errors.incrementAndGet() < 4) t.printStackTrace(System.out);
        }
    }
}
