package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.Serializable;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.shiro.session.Session;
import org.apache.shiro.session.mgt.SimpleSession;
import org.apache.shiro.session.mgt.eis.MemorySessionDAO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/** Invariants for Shiro's MemorySessionDAO: ids unique; a created session reads back; active = created - deleted. */
class ShiroMemorySessionDaoProbeTest {
    private MemorySessionDAO dao;
    private final Set<Serializable> ids = ConcurrentHashMap.newKeySet();
    private final AtomicInteger created = new AtomicInteger();
    private final AtomicInteger deleted = new AtomicInteger();
    private final AtomicInteger dupIds = new AtomicInteger();
    private final AtomicInteger unreadable = new AtomicInteger();
    private final AtomicInteger errors = new AtomicInteger();

    @BeforeEach
    void setUp() {
        dao = new MemorySessionDAO();
    }

    @AfterEach
    void tearDown() {
        assertEquals(0, errors.get(), "calls that threw");
        assertEquals(0, dupIds.get(), "duplicate session ids");
        assertEquals(0, unreadable.get(), "created sessions that did not read back");
        assertEquals(created.get() - deleted.get(), dao.getActiveSessions().size(), "active sessions vs created - deleted");
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true, timeoutMs = 300_000)
    void createReadDelete() {
        try {
            SimpleSession s = new SimpleSession();
            Serializable id = dao.create(s);
            created.incrementAndGet();
            if (!ids.add(id)) dupIds.incrementAndGet();
            Session back = dao.readSession(id);
            if (back != s) unreadable.incrementAndGet();
            if (ThreadLocalRandom.current().nextBoolean()) {
                dao.delete(s);
                deleted.incrementAndGet();
            }
        } catch (RuntimeException e) {
            errors.incrementAndGet();
            e.printStackTrace();
        }
    }
}
