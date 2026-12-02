package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.ibatis.session.SqlSession;
import org.junit.jupiter.api.AfterEach;
import se.deversity.asynctest.AsyncTest;

/** A shared SqlSessionFactory, cold on the first round: no session is ever handed another caller's rows. */
class MyBatisReadProbeTest {
    static final Db DB = new Db("reads");
    final AtomicInteger bodies = new AtomicInteger();
    final AtomicInteger wrong = new AtomicInteger();
    final AtomicInteger errors = new AtomicInteger();

    @AfterEach
    void check() {
        System.out.println("PROBE bodies=" + bodies + " wrong=" + wrong + " errors=" + errors);
        assertEquals(0, errors.get(), "a MyBatis call threw");
        assertEquals(0, wrong.get(), "a session got the wrong rows");
    }

    @AsyncTest(threads = 6, invocations = 100, detectAll = true, timeoutMs = 300_000)
    void body() {
        int n = bodies.incrementAndGet();
        int id = n % Db.ROWS;
        try (SqlSession s = DB.factory.openSession()) {
            Db.Users m = s.getMapper(Db.Users.class);
            Db.Row r = m.byId(id);
            if (r.id() != id || !r.name().equals("user-" + id)) wrong.incrementAndGet();
            int a = n % 30, b = a + 1 + n % 7;
            List<Db.Row> rows = m.in(List.of(a, b), false);
            if (rows.size() != 2 || rows.get(0).id() != a || rows.get(1).id() != b) wrong.incrementAndGet();
            s.commit();
        } catch (Throwable t) {
            if (errors.incrementAndGet() < 4) t.printStackTrace(System.out);
        }
    }
}
