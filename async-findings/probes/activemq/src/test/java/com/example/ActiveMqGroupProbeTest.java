package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import jakarta.jms.Connection;
import jakarta.jms.DeliveryMode;
import jakarta.jms.Message;
import jakarta.jms.MessageConsumer;
import jakarta.jms.MessageProducer;
import jakarta.jms.Queue;
import jakarta.jms.Session;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.activemq.ActiveMQConnectionFactory;
import org.apache.activemq.broker.BrokerService;
import org.apache.activemq.store.kahadb.KahaDBPersistenceAdapter;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/**
 * ActiveMQ Classic with a KahaDB store. Every body sends five persistent messages in a transaction,
 * then takes up to five in another, rolling a first attempt back every third time. The broker is
 * restarted from its store before the final drain. Nothing may be lost or committed twice.
 */
class ActiveMqGroupProbeTest {
    static Path dir;
    static BrokerService broker;
    static Connection connection;
    static final AtomicInteger bodies = new AtomicInteger(), seq = new AtomicInteger(), rollbacks = new AtomicInteger();
    static final Map<Integer, Integer> sent = new ConcurrentHashMap<>(), consumed = new ConcurrentHashMap<>();
    static final Map<String, Integer> failures = new ConcurrentHashMap<>();

    static void startBroker(String name) throws Exception {
        broker = new BrokerService();
        broker.setBrokerName(name);
        broker.setUseJmx(false);
        KahaDBPersistenceAdapter store = new KahaDBPersistenceAdapter();
        store.setDirectory(dir.toFile());
        broker.setPersistenceAdapter(store);
        broker.start();
        broker.waitUntilStarted();
        ActiveMQConnectionFactory factory = new ActiveMQConnectionFactory(URI.create("vm://" + name + "?create=false"));
        factory.getPrefetchPolicy().setQueuePrefetch(1);
        connection = factory.createConnection();
        connection.start();
    }

    @BeforeAll
    static void start() throws Exception {
        dir = Files.createTempDirectory("kahadb");
        startBroker("probe1");
    }

    @AsyncTest(threads = 8, invocations = 25, detectAll = true, timeoutMs = 400000,
            excludes = se.deversity.asynctest.DetectorType.ATOMICITY_VIOLATIONS)
    void sendAndTake() {
        int n = bodies.incrementAndGet();
        try {
            try (Session session = connection.createSession(true, Session.SESSION_TRANSACTED)) {
                MessageProducer producer = session.createProducer(session.createQueue("work"));
                producer.setDeliveryMode(DeliveryMode.PERSISTENT);
                int[] ids = new int[5];
                for (int i = 0; i < 5; i++) {
                    ids[i] = seq.incrementAndGet();
                    Message m = session.createMessage();
                    m.setIntProperty("n", ids[i]);
                    producer.send(m);
                }
                session.commit();
                for (int id : ids) sent.put(id, 1);
            }
            try (Session session = connection.createSession(true, Session.SESSION_TRANSACTED)) {
                Queue queue = session.createQueue("work");
                try (MessageConsumer consumer = session.createConsumer(queue)) {
                    if (n % 3 == 0) {
                        consumer.receive(200);
                        session.rollback();
                        rollbacks.incrementAndGet();
                    }
                    int[] got = new int[4];
                    int count = 0;
                    while (count < 4) {
                        Message m = consumer.receive(200);
                        if (m == null) break;
                        got[count++] = m.getIntProperty("n");
                    }
                    session.commit();
                    for (int i = 0; i < count; i++) consumed.merge(got[i], 1, Integer::sum);
                }
            }
        } catch (Exception e) {
            failures.merge(e.getClass().getSimpleName() + ": " + e.getMessage(), 1, Integer::sum);
        }
    }

    @AfterAll
    static void verify() throws Exception {
        connection.close();
        broker.stop();
        broker.waitUntilStopped();
        startBroker("probe2");
        int drained = 0;
        try (Session session = connection.createSession(false, Session.AUTO_ACKNOWLEDGE);
             MessageConsumer consumer = session.createConsumer(session.createQueue("work"))) {
            for (Message m = consumer.receive(3000); m != null; m = consumer.receive(3000)) {
                consumed.merge(m.getIntProperty("n"), 1, Integer::sum);
                drained++;
            }
        }
        connection.close();
        broker.stop();
        long lost = sent.keySet().stream().filter(k -> !consumed.containsKey(k)).count();
        long twice = consumed.values().stream().filter(v -> v > 1).count();
        System.out.println("PROBE activemq bodies=" + bodies + " sent=" + sent.size() + " consumed=" + consumed.size() + " drainedAfterRestart=" + drained
                + " rollbacks=" + rollbacks + " lost=" + lost + " committedTwice=" + twice + " failures=" + failures);
        assertEquals(0, lost, "lost messages");
        assertEquals(0, twice, "messages committed twice");
    }
}
