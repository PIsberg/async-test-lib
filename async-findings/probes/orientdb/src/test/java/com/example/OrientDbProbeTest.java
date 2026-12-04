package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.orientechnologies.orient.core.db.ODatabaseSession;
import com.orientechnologies.orient.core.db.ODatabaseType;
import com.orientechnologies.orient.core.db.record.OIdentifiable;
import com.orientechnologies.orient.core.id.ORID;
import com.orientechnologies.orient.core.record.OEdge;
import com.orientechnologies.orient.core.record.OElement;
import com.orientechnologies.orient.core.sql.executor.OResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import se.deversity.asynctest.AsyncTest;

/** Eight threads, each with its own pooled session, against one embedded plocal database. */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class OrientDbProbeTest {
    static final int TARGETS = 200;
    static Db db;
    static ORID hub, counter;
    static final List<ORID> targets = new ArrayList<>();
    static final AtomicInteger tickets = new AtomicInteger();
    static final AtomicInteger increments = new AtomicInteger();

    @BeforeAll
    static void start() throws Exception {
        Logger.getLogger("").setLevel(Level.SEVERE);
        db = Db.start(ODatabaseType.PLOCAL);
        db.ddl("create class IV extends V", "create class IE extends E", "create class Counter",
                "insert into Counter set v = 0", "create vertex IV set k = -1");
        for (int i = 0; i < TARGETS; i++) db.ddl("create vertex IV set k = " + i);
        hub = Plain.rid(db, "select from IV where k = -1");
        counter = Plain.rid(db, "select from Counter");
        for (int i = 0; i < TARGETS; i++) targets.add(Plain.rid(db, "select from IV where k = " + i));
    }

    @AfterAll
    static void stop() {
        db.close();
    }

    /** Control: read, add one, commit, retry on conflict. */
    @Order(1)
    @AsyncTest(threads = 8, invocations = 25, timeoutMs = 600_000)
    void counterIncrements() {
        try (ODatabaseSession s = db.session()) {
            Db.retrying(s, () -> {
                s.begin();
                s.getLocalCache().clear();
                OElement e = s.load(counter);
                e.setProperty("v", e.<Integer>getProperty("v") + 1);
                e.save();
                s.commit();
            });
            increments.incrementAndGet();
        }
    }

    @Order(2)
    @Test
    void everyIncrementIsThere() {
        assertEquals(increments.get(), db.one("select v as n from Counter"));
    }

    /** Of every pair of executions, one deletes a vertex while the other links the hub to it. */
    @Order(3)
    @AsyncTest(threads = 8, invocations = 50, timeoutMs = 600_000)
    void deleteWhileLinking() {
        int ticket = tickets.getAndIncrement();
        ORID id = targets.get(ticket / 2);
        try (ODatabaseSession s = db.session()) {
            Db.retrying(s, () -> {
                s.begin();
                s.getLocalCache().clear();
                OElement target = s.load(id);
                if (target == null) {
                    s.rollback();
                } else if (ticket % 2 == 0) {
                    target.delete();
                    s.commit();
                } else {
                    s.<OElement>load(hub).asVertex().get().addEdge(target.asVertex().get(), "IE").save();
                    s.commit();
                }
            });
        }
    }

    @Order(4)
    @Test
    void noEdgePointsAtADeletedVertex() {
        long edges = 0, dangling = 0;
        try (ODatabaseSession s = db.session(); OResultSet r = s.query("select from IE")) {
            while (r.hasNext()) {
                OEdge e = r.next().getElement().get().asEdge().get();
                edges++;
                OIdentifiable in = e.getProperty("in");
                if (!Plain.exists(s, in)) dangling++;
            }
        }
        System.out.println("edges=" + edges + " dangling=" + dangling + " targetsLeft=" + db.one("select count(*) as n from IV where k >= 0"));
        assertEquals(0, dangling, "edges to deleted vertices out of " + edges);
    }
}
