package com.example.regressions.qpid;

import jakarta.jms.Connection;
import jakarta.jms.DeliveryMode;
import jakarta.jms.JMSException;
import jakarta.jms.MessageConsumer;
import jakarta.jms.MessageProducer;
import jakarta.jms.Session;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.AsyncTestRunner;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

import static com.example.regressions.qpid.Runs.causeChain;
import static com.example.regressions.qpid.Runs.config;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Apache Qpid Broker-J 10.1.1 with qpid-jms 2.11.0: a transacted {@code commit()} returns although the
 * broker rejected a message in the transaction, and that message is lost while the rest of the
 * transaction is delivered (async-findings report 87, #1929; one trigger is QPIDJMS-349, open since
 * 2017). {@code StandardReceivingLinkEndpoint.receiveDelivery} answers a message it cannot accept with
 * a {@code Rejected} outcome but marks the transaction rollback-only only for a pre-settled delivery
 * or an exception, and qpid-jms by default sends transacted messages unsettled without waiting for the
 * outcome, so the later discharge is accepted.
 *
 * <p>8 workers per round, each on its own connection, post a transfer in one transaction: a debit
 * to an unbounded queue and a credit to a queue that holds 4 messages and rejects the rest
 * ({@code overflowPolicy} {@code REJECT}). After a rendezvous one worker drains both queues. The
 * invariant is that a transaction is all or nothing: the debits and the credits delivered both equal
 * the number of commits that returned. On the buggy versions, with the client's default options, all
 * 8 commits return and 8 debits arrive with 4 credits. The twin is the same workload with
 * {@code jms.forceSyncSend=true}, under which the rejected {@code send()} throws a
 * {@code JMSException} and the application rolls back: each round must deliver as many debits and
 * credits as commits returned, about 4 (the queue sometimes takes a fifth credit before it starts
 * rejecting, seen once on a CI runner), and refuse the rest.
 */
class RejectedInTransactionTest {

    private static final int THREADS = 8;
    private static final int CAPACITY = 4;
    private static final String QUEUES = "{'name':'debits','type':'standard'},"
            + "{'name':'credits','type':'standard','overflowPolicy':'REJECT','maximumQueueDepthMessages':" + CAPACITY + "}";

    /** Commits that returned and transactions refused, summed over every round of a run. */
    private record Totals(long committed, long refused) { }

    /**
     * @param refusedAtSend whether a refusal must come from the credit send, as the twin's
     *     synchronous sends promise; any other {@code JMSException} then fails the run
     */
    private static Totals run(String clientOptions, int rounds, boolean refusedAtSend) throws Throwable {
        AtomicInteger bodies = new AtomicInteger();
        Map<Integer, AtomicInteger> committedInRound = new ConcurrentHashMap<>();
        LongAdder committed = new LongAdder();
        LongAdder refused = new LongAdder();
        BlockingQueue<Connection> connections = new LinkedBlockingQueue<>();
        try (EmbeddedBroker broker = new EmbeddedBroker(QUEUES)) {
            for (int i = 0; i < THREADS; i++) {
                connections.add(broker.connect(clientOptions));
            }
            try {
                AsyncTestRunner.run(config(THREADS, rounds).build(), () -> {
                    int body = bodies.getAndIncrement();
                    int round = body / THREADS;
                    Connection c = connections.take();
                    try {
                        Session s = c.createSession(true, Session.SESSION_TRANSACTED);
                        MessageProducer p = s.createProducer(null);
                        p.setDeliveryMode(DeliveryMode.NON_PERSISTENT);
                        int sent = 0;
                        try {
                            p.send(s.createQueue("debits"), s.createTextMessage("t" + body));
                            sent = 1;
                            p.send(s.createQueue("credits"), s.createTextMessage("t" + body));
                            sent = 2;
                            s.commit();
                            committed.increment();
                            committedInRound.computeIfAbsent(round, r -> new AtomicInteger()).incrementAndGet();
                        } catch (JMSException rejected) {
                            if (refusedAtSend && sent != 1) {
                                throw rejected; // not the rejected credit: a session or commit failure
                            }
                            refused.increment();
                            s.rollback();
                        }
                        s.close();
                        AsyncTestContext.rendezvous(); // every transaction of the round has committed or rolled back
                        if (body % THREADS == 0) {
                            int returned = committedInRound.getOrDefault(round, new AtomicInteger()).get();
                            int debits = drain(c, "debits", returned);
                            int credits = drain(c, "credits", returned);
                            if (debits != returned || credits != returned) {
                                throw new AssertionError(returned + " commits returned, but " + debits
                                        + " debits and " + credits + " credits were delivered in round " + round);
                            }
                        }
                    } finally {
                        connections.add(c);
                    }
                });
            } finally {
                for (Connection c : connections) {
                    c.close();
                }
            }
        }
        return new Totals(committed.sum(), refused.sum());
    }

    /**
     * Receives what {@code queue} holds: up to {@code expected} messages, waiting up to 5 s for each,
     * then one more short wait for any message beyond it.
     */
    private static int drain(Connection c, String queue, int expected) throws JMSException {
        Session s = c.createSession(false, Session.AUTO_ACKNOWLEDGE);
        try {
            MessageConsumer in = s.createConsumer(s.createQueue(queue));
            List<Object> got = new ArrayList<>();
            while (got.size() < expected) {
                Object m = in.receive(5_000);
                if (m == null) {
                    break;
                }
                got.add(m);
            }
            for (Object m = in.receive(200); m != null; m = in.receive(200)) {
                got.add(m);
            }
            return got.size();
        } finally {
            s.close();
        }
    }

    @Test
    void aCommitThatReturnsDeliversTheDebitWithoutTheRejectedCredit() {
        Throwable thrown = assertThrows(Throwable.class, () -> run("", 10, false));
        // every commit returned and every debit arrived, yet credits are missing: usually CAPACITY of
        // them, but the queue can take one more before it starts rejecting (5 seen on a CI runner)
        String chain = causeChain(thrown);
        assertTrue(chain.matches("(?s).*" + THREADS + " commits returned, but " + THREADS + " debits and [0-"
                + (THREADS - 1) + "] credits were delivered.*"), chain);
    }

    @Test
    void withSynchronousSendsTheRejectedTransactionIsRolledBackWhole() throws Throwable {
        int rounds = 10;
        Totals totals = run("jms.forceSyncSend=true", rounds, true);
        // the queue takes CAPACITY credits, sometimes one more before it starts rejecting
        assertEquals(rounds * THREADS, totals.committed() + totals.refused(), "every transfer committed or was refused");
        assertTrue(totals.committed() >= rounds * CAPACITY && totals.refused() >= rounds, totals.toString());
    }
}
