package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.arjuna.ats.arjuna.common.arjPropertyManager;
import jakarta.transaction.RollbackException;
import jakarta.transaction.Status;
import jakarta.transaction.Transaction;
import jakarta.transaction.TransactionManager;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import javax.transaction.xa.XAResource;
import javax.transaction.xa.Xid;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/**
 * Commits racing the transaction reaper: each transaction has a 1 s timeout and enlists its two
 * resources and commits around that instant. Both resources always reach the same outcome, that
 * outcome matches what commit() told the caller, and no enlisted resource is left unresolved.
 */
class NarayanaTimeoutProbeTest {
    static TransactionManager tm;

    static final class Resource implements XAResource {
        final AtomicInteger started = new AtomicInteger();
        final AtomicInteger committed = new AtomicInteger();
        final AtomicInteger rolledBack = new AtomicInteger();

        public void start(Xid xid, int flags) { started.incrementAndGet(); }
        public void end(Xid xid, int flags) { }
        public int prepare(Xid xid) { return XA_OK; }
        public void commit(Xid xid, boolean onePhase) { committed.incrementAndGet(); }
        public void rollback(Xid xid) { rolledBack.incrementAndGet(); }
        public void forget(Xid xid) { }
        public Xid[] recover(int flag) { return new Xid[0]; }
        public boolean isSameRM(XAResource other) { return other == this; }
        public int getTransactionTimeout() { return 0; }
        public boolean setTransactionTimeout(int seconds) { return true; }
    }

    record Run(Resource a, Resource b, String told) { }

    @BeforeAll
    static void start() throws Exception {
        arjPropertyManager.getObjectStoreEnvironmentBean().setObjectStoreDir("target/tx-objects");
        tm = com.arjuna.ats.jta.TransactionManager.transactionManager();
    }

    final List<Run> runs = new CopyOnWriteArrayList<>();
    final Map<String, AtomicInteger> unexpected = new ConcurrentHashMap<>();

    @AfterEach
    void check() throws Exception {
        Thread.sleep(3000);
        int committed = 0, rolled = 0, mixed = 0, lied = 0, unresolved = 0;
        for (Run r : runs) {
            boolean ac = r.a.committed.get() > 0, bc = r.b.committed.get() > 0;
            if (r.a.started.get() > 0 && r.a.committed.get() + r.a.rolledBack.get() == 0) unresolved++;
            if (r.b.started.get() > 0 && r.b.committed.get() + r.b.rolledBack.get() == 0) unresolved++;
            boolean both = r.a.started.get() > 0 && r.b.started.get() > 0;
            if (both && ac != bc) mixed++;
            if ((ac && r.a.rolledBack.get() > 0) || (bc && r.b.rolledBack.get() > 0)) mixed++;
            if (r.told.equals("committed")) {
                committed++;
                if (!ac || !bc) lied++;
            } else {
                rolled++;
                if (ac || bc) lied++;
            }
        }
        System.out.println("PROBE bodies=" + runs.size() + " committed=" + committed + " rolledBack=" + rolled + " mixed=" + mixed
                + " outcomeContradictsCommit=" + lied + " unresolvedBranches=" + unresolved + " unexpected=" + unexpected);
        assertEquals(0, mixed, "two resources of one transaction ended differently");
        assertEquals(0, lied, "commit() said one thing and a resource did another");
        assertEquals(0, unresolved, "a started branch was neither committed nor rolled back");
    }

    @AsyncTest(threads = 8, invocations = 60, detectAll = true, timeoutMs = 600_000)
    void body() throws Exception {
        Resource a = new Resource(), b = new Resource();
        String told = "committed";
        tm.setTransactionTimeout(1);
        tm.begin();
        try {
            Transaction tx = tm.getTransaction();
            tx.enlistResource(a);
            Thread.sleep(970 + ThreadLocalRandom.current().nextInt(60));
            tx.enlistResource(b);
            if (ThreadLocalRandom.current().nextBoolean()) Thread.sleep(ThreadLocalRandom.current().nextInt(20));
            tm.commit();
        } catch (RollbackException | IllegalStateException e) {
            told = e.getClass().getSimpleName();
        } catch (Exception e) {
            told = e.getClass().getSimpleName();
            unexpected.computeIfAbsent(told + ": " + e.getMessage().replaceAll("[0-9a-f:_-]{8,}", "#"), k -> new AtomicInteger()).incrementAndGet();
        } finally {
            if (tm.getStatus() != Status.STATUS_NO_TRANSACTION) tm.rollback();
        }
        runs.add(new Run(a, b, told));
    }
}
