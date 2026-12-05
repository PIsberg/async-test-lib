package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import jakarta.jms.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import se.deversity.asynctest.AsyncTest;

/**
 * Qpid Broker-J through async-test-lib, embedded, memory store, qpid-jms default options. First: 8 threads send and
 * consume committed and rolled back transactions on one queue. Second: each transaction posts one message to an
 * unbounded queue and one to a queue that holds 50 and rejects the rest; a commit that returns must have posted both.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class QpidProbeTest {
    static final int THREADS = 8;
    static final int ROUNDS = 50;

    static Broker broker;
    static final BlockingQueue<Connection> connections = new LinkedBlockingQueue<>();
    static final AtomicInteger ids = new AtomicInteger();
    static final Set<String> committed = ConcurrentHashMap.newKeySet();
    static final Set<String> consumed = ConcurrentHashMap.newKeySet();
    static final LongAdder twice = new LongAdder(), commitsReturned = new LongAdder(), commitsThrew = new LongAdder();

    @BeforeAll
    static void open() throws Exception {
        broker = new Broker("{'name':'work','type':'standard'},{'name':'debits','type':'standard'},"
                + "{'name':'credits','type':'standard','overflowPolicy':'REJECT','maximumQueueDepthMessages':50}");
        for (int i = 0; i < THREADS; i++) connections.add(broker.connect());
    }

    @AfterAll
    static void close() throws Exception {
        for (Connection c : connections) c.close();
        broker.close();
    }

    @Order(1)
    @AsyncTest(threads = THREADS, invocations = ROUNDS, timeoutMs = 120_000)
    void sendAndConsumeInTransactions() throws Exception {
        Connection c = connections.take();
        try {
            Session s = c.createSession(true, Session.SESSION_TRANSACTED);
            jakarta.jms.Queue q = s.createQueue("work");
            MessageProducer p = s.createProducer(q);
            p.setDeliveryMode(DeliveryMode.NON_PERSISTENT);
            int id = ids.incrementAndGet();
            p.send(s.createTextMessage("m" + id));
            if (id % 5 == 0) {
                s.rollback();
            } else {
                s.commit();
                committed.add("m" + id);
            }
            MessageConsumer in = s.createConsumer(q);
            var got = (TextMessage) in.receive(200);
            if (got != null) {
                s.commit();
                if (!consumed.add(got.getText())) twice.increment();
            }
            s.close();
        } finally {
            connections.add(c);
        }
    }

    @Order(2)
    @Test
    void everyCommittedMessageOnce() throws Exception {
        for (String left : drain("work")) {
            if (!consumed.add(left)) twice.increment();
        }
        System.out.println("RESULT work queue: committed=" + committed.size() + " consumed=" + consumed.size() + " twice=" + twice);
        assertEquals(committed, consumed);
        assertEquals(0, twice.sum());
    }

    @Order(3)
    @AsyncTest(threads = THREADS, invocations = ROUNDS, timeoutMs = 120_000)
    void transferPostsBothOrNeither() throws Exception {
        Connection c = connections.take();
        try {
            Session s = c.createSession(true, Session.SESSION_TRANSACTED);
            MessageProducer p = s.createProducer(null);
            p.setDeliveryMode(DeliveryMode.NON_PERSISTENT);
            int id = ids.incrementAndGet();
            try {
                p.send(s.createQueue("debits"), s.createTextMessage("t" + id));
                p.send(s.createQueue("credits"), s.createTextMessage("t" + id));
                s.commit();
                commitsReturned.increment();
            } catch (JMSException refused) {
                commitsThrew.increment();
                s.rollback();
            }
            s.close();
        } finally {
            connections.add(c);
        }
    }

    @Order(4)
    @Test
    void debitsEqualCredits() throws Exception {
        Set<String> debits = new HashSet<>(drain("debits"));
        Set<String> credits = new HashSet<>(drain("credits"));
        System.out.println("RESULT transfers: commit returned=" + commitsReturned + " threw=" + commitsThrew + " debits=" + debits.size() + " credits=" + credits.size());
        assertEquals(debits, credits);
    }

    static List<String> drain(String queue) throws Exception {
        Connection c = connections.take();
        try {
            Session s = c.createSession(false, Session.AUTO_ACKNOWLEDGE);
            MessageConsumer in = s.createConsumer(s.createQueue(queue));
            List<String> got = new ArrayList<>();
            for (var m = in.receive(1000); m != null; m = in.receive(1000)) got.add(((TextMessage) m).getText());
            s.close();
            return got;
        } finally {
            connections.add(c);
        }
    }
}
