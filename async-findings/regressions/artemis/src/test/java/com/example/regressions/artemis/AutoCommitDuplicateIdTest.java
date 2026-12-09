package com.example.regressions.artemis;

// caught-by #1894: INVARIANT

import org.apache.activemq.artemis.api.core.client.ClientMessage;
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
 * Apache ActiveMQ Artemis 2.57.0 (embedded broker, in-VM core client, persistent journal): blocking
 * auto-commit sends of one duplicate-detection id ({@code _AMQ_DUPL_ID}) made at the same time are
 * routed more than once, so the queue delivers the id up to once per sender (async-findings report
 * 56, #1894; the report measured 55 to 59 messages for 50 ids with 8 senders each, and ARTEMIS-6366
 * covers only the transacted case). {@code PostOfficeImpl.checkNotBridgeDuplicateID} calls
 * {@code cache.contains(id)} and then, separately, {@code cache.addToCache(...)}; two sends between
 * those two calls both pass. A duplicate that is caught is dropped silently and its send returns
 * normally, so a sender cannot tell either way.
 *
 * <p>Eight workers per round, at most 50 rounds, each round on a queue and an id of its own. Each
 * worker prepares its session, producer and message, a rendezvous lines them up, and all send at
 * once. The invariant: the round's queue delivers the id exactly once. On the machine this was
 * written on, 159 of 200 rounds broke it with 8 senders and 119 of 200 with 2, so the first round or
 * two fail. The twin is the same workload with the sends under one lock: all 8 sends return and the
 * queue delivers one message, in all 50 rounds.
 *
 * <p>The broker runs with {@code max-disk-usage} set to -1 ({@link Broker}): by default Artemis
 * blocks producers once the disk is more than 90 percent full.
 */
class AutoCommitDuplicateIdTest {

    private static final int THREADS = 8;
    private static final int ROUNDS = 50;
    private static final Pattern DUPLICATED = Pattern.compile("duplicate id job-\\d+ was delivered [2-8] times");

    private static Broker broker;

    @BeforeAll
    static void start() throws Exception {
        broker = Broker.start("autocommit");
    }

    @AfterAll
    static void stop() throws Exception {
        broker.close();
    }

    private static void run(boolean oneAtATime) throws Throwable {
        AtomicInteger bodies = new AtomicInteger();
        AtomicInteger checked = new AtomicInteger();
        ReentrantLock lock = new ReentrantLock();
        AtomicInteger[] sent = new AtomicInteger[ROUNDS];
        for (int r = 0; r < ROUNDS; r++) {
            sent[r] = new AtomicInteger();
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
            try (ClientSession session = broker.factory.createSession(true, true)) {
                ClientProducer producer = session.createProducer(queue);
                ClientMessage message = Broker.job(session, id);
                AsyncTestContext.rendezvous(); // the queue exists and every sender is ready
                if (oneAtATime) {
                    lock.lock();
                    try {
                        producer.send(message);
                    } finally {
                        lock.unlock();
                    }
                } else {
                    producer.send(message);
                }
                sent[round].incrementAndGet();
            }
            AsyncTestContext.rendezvous(); // every blocking send has returned
            if (checker) {
                int delivered = broker.drainAndDelete(queue);
                if (delivered != 1) {
                    throw new AssertionError("duplicate id " + id + " was delivered " + delivered + " times after "
                            + sent[round] + " sends returned");
                }
                if (sent[round].get() != THREADS) {
                    throw new AssertionError("expected " + THREADS + " sends of " + id + " to return, got " + sent[round]);
                }
                checked.incrementAndGet();
            }
        });
        assertEquals(ROUNDS, checked.get(), "rounds whose queue was checked");
    }

    @Test
    void autoCommitSendsWithOneDuplicateIdAtOnceAreDeliveredMoreThanOnce() {
        Throwable thrown = assertThrows(Throwable.class, () -> run(false));
        String chain = causeChain(thrown);
        assertTrue(DUPLICATED.matcher(chain).find(), chain);
    }

    @Test
    void sendsOneAtATimeDeliverTheIdOnce() throws Throwable {
        run(true);
    }
}
