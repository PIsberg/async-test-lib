package com.example.regressions.artemis;

// caught-by #1894: INVARIANT

import org.apache.activemq.artemis.api.core.ActiveMQDuplicateIdException;
import org.apache.activemq.artemis.api.core.ActiveMQException;
import org.apache.activemq.artemis.api.core.client.ClientProducer;
import org.apache.activemq.artemis.api.core.client.ClientSession;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.AsyncTestRunner;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;

import static com.example.regressions.artemis.Runs.causeChain;
import static com.example.regressions.artemis.Runs.config;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Apache ActiveMQ Artemis 2.57.0 (embedded broker, in-VM core client, persistent journal): eight
 * transacted sessions that each send a message with the same duplicate-detection id
 * ({@code _AMQ_DUPL_ID}) before any of them commits all commit, and the queue then delivers the
 * message once per session (async-findings report 56, #1894; upstream ARTEMIS-6366, open).
 * {@code PostOfficeImpl.checkNotBridgeDuplicateID} asks {@code cache.contains(id)} at send and, in
 * a client transaction, adds the id only after the commit is stored; nothing checks it again at
 * commit, so no session sees the others' id.
 *
 * <p>Eight workers per round, 10 rounds, each round on a queue and an id of its own. Every worker
 * sends in its own transacted session; a rendezvous lines the sends up before the commits. The
 * invariant: the round's queue delivers the id exactly once. The twin is the same workload with
 * each session's send and commit under one lock, so every send after the first sees the id: one
 * commit returns, the other seven throw the documented {@link ActiveMQDuplicateIdException}, and
 * the queue delivers one message, in all 10 rounds.
 *
 * <p>The broker runs with {@code max-disk-usage} set to -1 ({@link Broker}): by default Artemis
 * blocks producers once the disk is more than 90 percent full.
 */
class TransactedDuplicateIdTest {

    private static final int THREADS = 8;
    private static final int ROUNDS = 10;
    private static final Pattern DUPLICATED = Pattern.compile("duplicate id job-\\d+ was delivered [2-8] times");

    private static Broker broker;

    @BeforeAll
    static void start() throws Exception {
        broker = Broker.start("transacted");
    }

    @AfterAll
    static void stop() throws Exception {
        broker.close();
    }

    private static void run(boolean oneAtATime) throws Throwable {
        AtomicInteger bodies = new AtomicInteger();
        AtomicInteger checked = new AtomicInteger();
        ReentrantLock lock = new ReentrantLock();
        AtomicInteger[] commits = new AtomicInteger[ROUNDS];
        AtomicInteger[] refusals = new AtomicInteger[ROUNDS];
        for (int r = 0; r < ROUNDS; r++) {
            commits[r] = new AtomicInteger();
            refusals[r] = new AtomicInteger();
        }
        AsyncTestRunner.run(config(THREADS, ROUNDS).build(), () -> {
            int body = bodies.getAndIncrement();
            int round = body / THREADS;
            boolean checker = body % THREADS == 0;
            String queue = "jobs-" + round;
            String id = "job-" + round;
            if (checker) {
                broker.createQueue(queue);
            }
            AsyncTestContext.rendezvous(); // the round's queue exists
            try (ClientSession session = broker.factory.createSession(false, false)) {
                ClientProducer producer = session.createProducer(queue);
                if (oneAtATime) {
                    lock.lock();
                    try {
                        producer.send(Broker.job(session, id));
                        commit(session, commits[round], refusals[round]);
                    } finally {
                        lock.unlock();
                    }
                    AsyncTestContext.rendezvous();
                } else {
                    producer.send(Broker.job(session, id));
                    AsyncTestContext.rendezvous(); // every session has sent, none has committed
                    commit(session, commits[round], refusals[round]);
                }
            }
            AsyncTestContext.rendezvous(); // every commit has returned or thrown
            if (checker) {
                int delivered = broker.drainAndDelete(queue);
                if (delivered != 1) {
                    throw new AssertionError("duplicate id " + id + " was delivered " + delivered + " times, and "
                            + commits[round] + " of " + THREADS + " commits returned");
                }
                if (commits[round].get() != 1 || refusals[round].get() != THREADS - 1) {
                    throw new AssertionError("expected 1 commit and " + (THREADS - 1) + " duplicate refusals for " + id
                            + ", got " + commits[round] + " and " + refusals[round]);
                }
                checked.incrementAndGet();
            }
        });
        assertEquals(ROUNDS, checked.get(), "rounds whose queue was checked");
    }

    private static void commit(ClientSession session, AtomicInteger commits, AtomicInteger refusals)
            throws ActiveMQException {
        try {
            session.commit();
            commits.incrementAndGet();
        } catch (ActiveMQDuplicateIdException refused) {
            refusals.incrementAndGet();
        }
    }

    @Test
    void transactedSendsWithOneDuplicateIdAreAllCommittedAndDelivered() {
        Throwable thrown = assertThrows(Throwable.class, () -> run(false));
        String chain = causeChain(thrown);
        assertTrue(DUPLICATED.matcher(chain).find(), chain);
    }

    @Test
    void sendAndCommitOneSessionAtATimeDeliversTheIdOnce() throws Throwable {
        run(true);
    }
}
