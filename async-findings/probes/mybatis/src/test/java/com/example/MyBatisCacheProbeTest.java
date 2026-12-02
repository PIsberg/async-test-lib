package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.ibatis.session.SqlSession;
import org.junit.jupiter.api.AfterEach;
import se.deversity.asynctest.AsyncTest;

/**
 * Readers and writers over the second-level cache: once every session has committed and closed, a
 * fresh session reads the version the database holds.
 */
class MyBatisCacheProbeTest {
    static final Db DB = new Db("cache");
    static final int HOT = 4;
    final AtomicInteger bodies = new AtomicInteger();
    final AtomicInteger errors = new AtomicInteger();

    @AfterEach
    void check() {
        List<String> stale = new ArrayList<>();
        try (SqlSession s = DB.factory.openSession()) {
            for (int id = 0; id < HOT; id++) {
                int cached = s.getMapper(Db.Users.class).byId(id).version();
                int real = DB.committedVersion(id);
                if (cached != real) stale.add("id " + id + " cached " + cached + " database " + real);
            }
        }
        System.out.println("PROBE bodies=" + bodies + " errors=" + errors + " stale=" + stale);
        assertEquals(0, errors.get(), "a MyBatis call threw");
        assertEquals(List.of(), stale, "the cache kept a version the database no longer holds");
    }

    @AsyncTest(threads = 6, invocations = 100, detectAll = true, timeoutMs = 300_000)
    void body() {
        int n = bodies.incrementAndGet();
        int id = n % HOT;
        try (SqlSession s = DB.factory.openSession()) {
            Db.Users m = s.getMapper(Db.Users.class);
            if (n % 3 == 0) m.bump(id);
            else {
                m.byId(id);
                Thread.yield();
            }
            s.commit();
        } catch (Throwable t) {
            if (errors.incrementAndGet() < 4) t.printStackTrace(System.out);
        }
    }
}
