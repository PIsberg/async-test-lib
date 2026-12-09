package com.example.regressions.orientdb;

// caught-by #1915: INVARIANT

import com.orientechnologies.orient.core.db.ODatabaseSession;
import com.orientechnologies.orient.core.db.record.OIdentifiable;
import com.orientechnologies.orient.core.id.ORID;
import com.orientechnologies.orient.core.record.OEdge;
import com.orientechnologies.orient.core.record.OElement;
import com.orientechnologies.orient.core.record.OVertex;
import com.orientechnologies.orient.core.sql.executor.OResultSet;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.AsyncTestRunner;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static com.example.regressions.orientdb.Runs.causeChain;
import static com.example.regressions.orientdb.Runs.config;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * OrientDB 3.2.58 (embedded, {@code orientdb-core}): adding an edge updates both of its vertices,
 * so when another transaction deletes the target vertex and commits first, the edge's commit is
 * still accepted and the graph keeps an edge whose {@code in} vertex does not exist (async-findings
 * report 78, #1915; the probe saw 122 to 161 such edges per run). The cause is the same unchecked
 * update of a deleted record as in {@link UpdateOfDeletedRecordTest}.
 *
 * <p>Two workers per round, each with its own pooled session on one in-memory database, ordered by
 * rendezvous: both begin a transaction, the linker loads a hub and a target vertex and the deleter
 * loads the target, then one of them adds its change and commits, then the other. The invariant is
 * that every committed edge has both of its vertices. The test commits the delete first. The twin
 * commits the edge first, the order OrientDB gets right: the delete is then refused with {@code
 * OConcurrentModificationException} and the edge keeps its target.
 */
class EdgeToDeletedVertexTest {

    private static final int ROUNDS = 20;

    private static void run(boolean deleteFirst) throws Throwable {
        try (Orient db = new Orient(deleteFirst ? "deletefirst" : "edgefirst")) {
            db.command("create class IV extends V", "create class IE extends E");
            List<ORID> hubs = new ArrayList<>();
            List<ORID> targets = new ArrayList<>();
            for (int k = 0; k < ROUNDS; k++) {
                db.command("create vertex IV set k = 'hub" + k + "'", "create vertex IV set k = 'target" + k + "'");
                hubs.add(db.rid("select from IV where k = 'hub" + k + "'"));
                targets.add(db.rid("select from IV where k = 'target" + k + "'"));
            }
            AtomicInteger bodies = new AtomicInteger();
            AsyncTestRunner.run(config(2, ROUNDS).build(), () -> {
                int body = bodies.getAndIncrement();
                int round = body / 2;
                boolean linker = body % 2 == 0;
                boolean mineFirst = linker != deleteFirst;
                try (ODatabaseSession s = db.session()) {
                    s.begin();
                    OElement target = s.load(targets.get(round));
                    OVertex hub = linker ? s.<OElement>load(hubs.get(round)).asVertex().orElseThrow() : null;
                    Runnable change = linker
                            ? () -> hub.addEdge(target.asVertex().orElseThrow(), "IE").save()
                            : target::delete;
                    AsyncTestContext.rendezvous(); // both transactions have loaded the target
                    if (mineFirst) {
                        Orient.refused(s, change);
                    }
                    AsyncTestContext.rendezvous(); // the first change is committed or refused
                    if (!mineFirst) {
                        Orient.refused(s, change);
                    }
                    AsyncTestContext.rendezvous(); // both are done
                }
                if (linker) {
                    checkEdges(db, hubs.get(round), round, deleteFirst);
                }
            });
        }
    }

    private static void checkEdges(Orient db, ORID hub, int round, boolean deleteFirst) {
        int edges = 0;
        try (ODatabaseSession s = db.session(); OResultSet r = s.query("select from IE where out = ?", hub)) {
            while (r.hasNext()) {
                OEdge e = r.next().getElement().orElseThrow().asEdge().orElseThrow();
                edges++;
                OIdentifiable in = e.getProperty("in");
                if (in == null || s.load(in.getIdentity()) == null) {
                    throw new AssertionError("a committed edge points at a deleted vertex in round " + round);
                }
            }
        }
        if (!deleteFirst && edges != 1) {
            throw new AssertionError("the twin's edge was not committed in round " + round);
        }
    }

    @Test
    void anEdgeToAVertexAnotherTransactionDeletedCommitsAndDangles() {
        Throwable thrown = assertThrows(Throwable.class, () -> run(true));
        assertTrue(causeChain(thrown).contains("a committed edge points at a deleted vertex"), causeChain(thrown));
    }

    @Test
    void aDeleteOfAVertexAnotherTransactionLinkedIsRefusedAndEveryEdgeKeepsItsTarget() throws Throwable {
        run(false);
    }
}
