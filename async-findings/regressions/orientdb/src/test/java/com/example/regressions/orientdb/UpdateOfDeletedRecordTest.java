package com.example.regressions.orientdb;

// caught-by #1915: SPEC RunOutcomes.assertAcknowledgedApplied

import com.orientechnologies.orient.core.db.ODatabaseSession;
import com.orientechnologies.orient.core.id.ORID;
import com.orientechnologies.orient.core.record.OElement;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.AsyncTestRunner;
import se.deversity.asynctest.RunOutcomes;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static com.example.regressions.orientdb.Runs.causeChain;
import static com.example.regressions.orientdb.Runs.config;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * OrientDB 3.2.58 (embedded, {@code orientdb-core}): a transaction that updates a record another
 * transaction deleted meanwhile commits without an error, its update is discarded and the rest of
 * it, here a log record, is stored (async-findings report 78, #1915). {@code
 * OAbstractPaginatedStorage.doUpdateRecord} returns version -1 for a record that is gone before it
 * checks the version, and the commit stores that and goes on.
 *
 * <p>Two workers per round, each with its own pooled session on one in-memory database, ordered by
 * rendezvous: both begin a transaction and load record k, the first deletes it and commits, the
 * second sets {@code v = 42}, inserts a {@code Log} record and commits. The invariant is
 * atomicity: a commit that returns has stored all of its writes, and a refused one none, which
 * {@link RunOutcomes#assertAcknowledgedApplied} checks with the update and the log record as the
 * transaction's two effects (#1938). The twin
 * is the control the report ran: the first transaction updates the record instead of deleting it,
 * which OrientDB's optimistic check refuses with {@code OConcurrentModificationException}, and no
 * log record is stored.
 */
class UpdateOfDeletedRecordTest {

    private static final int ROUNDS = 20;

    private static void run(boolean firstDeletes) throws Throwable {
        try (Orient db = new Orient(firstDeletes ? "deletes" : "updates")) {
            db.command("create class Doc", "create class Log");
            List<ORID> docs = new ArrayList<>();
            for (int k = 0; k < ROUNDS; k++) {
                db.command("insert into Doc set k = " + k + ", v = 0");
                docs.add(db.rid("select from Doc where k = " + k));
            }
            AtomicInteger bodies = new AtomicInteger();
            AsyncTestRunner.run(config(2, ROUNDS).build(), () -> {
                int body = bodies.getAndIncrement();
                int round = body / 2;
                boolean first = body % 2 == 0;
                ORID id = docs.get(round);
                boolean refused;
                try (ODatabaseSession s = db.session()) {
                    s.begin();
                    OElement doc = s.load(id);
                    AsyncTestContext.rendezvous(); // both transactions have loaded the record
                    if (first) {
                        if (firstDeletes) {
                            doc.delete();
                        } else {
                            doc.setProperty("v", 1);
                            doc.save();
                        }
                        s.commit();
                    }
                    AsyncTestContext.rendezvous(); // the first transaction is committed
                    if (first) {
                        return;
                    }
                    refused = Orient.refused(s, () -> {
                        doc.setProperty("v", 42);
                        doc.save();
                        OElement log = s.newElement("Log");
                        log.setProperty("about", round);
                        log.save();
                    });
                }
                long logs = db.count("select count(*) as n from Log where about = " + round);
                long updated = db.count("select count(*) as n from Doc where k = " + round + " and v = 42");
                RunOutcomes outcomes = new RunOutcomes();
                RunOutcomes.Ack told = refused ? RunOutcomes.Ack.FAILED : RunOutcomes.Ack.ACKED;
                outcomes.recordAck("update of k=" + round, told);
                outcomes.recordAck("log of round " + round, told);
                List<String> found = new ArrayList<>();
                if (updated > 0) {
                    found.add("update of k=" + round);
                }
                for (long i = 0; i < logs; i++) {
                    found.add("log of round " + round);
                }
                try {
                    outcomes.assertAcknowledgedApplied(found);
                } catch (AssertionError e) {
                    throw new AssertionError("a " + (refused ? "refused" : "committed") + " transaction in round "
                            + round + ": " + e.getMessage(), e);
                }
                if (!firstDeletes && !refused) {
                    throw new AssertionError("the twin's second update of record k=" + round
                            + " was not refused in round " + round);
                }
            });
        }
    }

    @Test
    void anUpdateOfARecordAnotherTransactionDeletedCommitsAndIsDiscarded() {
        Throwable thrown = assertThrows(Throwable.class, () -> run(true));
        String chain = causeChain(thrown);
        assertTrue(chain.contains("a committed transaction in round ")
                && chain.contains("1 of 2 acknowledged effects are missing: update of k="), chain);
    }

    @Test
    void anUpdateOfARecordAnotherTransactionUpdatedIsRefusedWhole() throws Throwable {
        run(false);
    }
}
