package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.activemq.artemis.api.core.QueueConfiguration;
import org.apache.activemq.artemis.api.core.RoutingType;
import org.apache.activemq.artemis.api.core.SimpleString;
import org.apache.activemq.artemis.api.core.TransportConfiguration;
import org.apache.activemq.artemis.api.core.client.ActiveMQClient;
import org.apache.activemq.artemis.api.core.client.ClientConsumer;
import org.apache.activemq.artemis.api.core.client.ClientMessage;
import org.apache.activemq.artemis.api.core.client.ClientProducer;
import org.apache.activemq.artemis.api.core.client.ClientSession;
import org.apache.activemq.artemis.api.core.client.ClientSessionFactory;
import org.apache.activemq.artemis.api.core.client.ServerLocator;
import org.apache.activemq.artemis.core.config.impl.ConfigurationImpl;
import org.apache.activemq.artemis.core.remoting.impl.invm.InVMAcceptorFactory;
import org.apache.activemq.artemis.core.remoting.impl.invm.InVMConnectorFactory;
import org.apache.activemq.artemis.core.server.embedded.EmbeddedActiveMQ;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.io.TempDir;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.DetectorType;

/**
 * Every body sends five messages in one transaction, then takes up to five from the same queue in
 * another, rolling the first attempt back every third time. Nothing may be lost or committed twice.
 */
class ArtemisCompetingProbeTest {
    static final SimpleString QUEUE = SimpleString.of("work");
    static EmbeddedActiveMQ broker;
    static ServerLocator locator;
    static ClientSessionFactory factory;
    static final AtomicInteger bodies = new AtomicInteger(), seq = new AtomicInteger(), rollbacks = new AtomicInteger();
    static final Map<Integer, Integer> sent = new ConcurrentHashMap<>(), consumed = new ConcurrentHashMap<>();
    static final Map<String, Integer> failures = new ConcurrentHashMap<>();

    @TempDir
    static Path dir;

    @BeforeAll
    static void start() throws Exception {
        ConfigurationImpl config = new ConfigurationImpl();
        config.setSecurityEnabled(false);
        // the default blocks producers once the disk is 90% full, and this machine's disk may be
        config.setMaxDiskUsage(-1);
        config.setPersistenceEnabled(true);
        config.setJournalDirectory(dir.resolve("journal").toString());
        config.setBindingsDirectory(dir.resolve("bindings").toString());
        config.setPagingDirectory(dir.resolve("paging").toString());
        config.setLargeMessagesDirectory(dir.resolve("large").toString());
        config.addAcceptorConfiguration(new TransportConfiguration(InVMAcceptorFactory.class.getName()));
        config.addQueueConfiguration(QueueConfiguration.of(QUEUE).setAddress(QUEUE).setRoutingType(RoutingType.ANYCAST));
        broker = new EmbeddedActiveMQ().setConfiguration(config);
        broker.start();
        locator = ActiveMQClient.createServerLocatorWithoutHA(new TransportConfiguration(InVMConnectorFactory.class.getName()));
        locator.setBlockOnDurableSend(true);
        locator.setBlockOnAcknowledge(true);
        locator.setConsumerWindowSize(0);
        factory = locator.createSessionFactory();
    }

    @AsyncTest(threads = 8, invocations = 25, detectAll = true, timeoutMs = 120000, excludes = DetectorType.SEMAPHORE)
    void sendAndTake() {
        int n = bodies.incrementAndGet();
        try {
            try (ClientSession session = factory.createSession(false, false)) {
                ClientProducer producer = session.createProducer(QUEUE);
                int[] ids = new int[5];
                for (int i = 0; i < 5; i++) {
                    ids[i] = seq.incrementAndGet();
                    producer.send(session.createMessage(true).putIntProperty("n", ids[i]));
                }
                session.commit();
                for (int id : ids) sent.put(id, 1);
            }
            try (ClientSession session = factory.createSession(false, false)) {
                session.start();
                ClientConsumer consumer = session.createConsumer(QUEUE);
                if (n % 3 == 0) {
                    ClientMessage m = consumer.receive(200);
                    if (m != null) m.individualAcknowledge();
                    session.rollback();
                    rollbacks.incrementAndGet();
                }
                int[] got = new int[5];
                int count = 0;
                while (count < 5) {
                    ClientMessage m = consumer.receive(200);
                    if (m == null) break;
                    m.individualAcknowledge();
                    got[count++] = m.getIntProperty("n");
                }
                session.commit();
                for (int i = 0; i < count; i++) consumed.merge(got[i], 1, Integer::sum);
            }
        } catch (Exception e) {
            failures.merge(e.getClass().getSimpleName() + ": " + e.getMessage(), 1, Integer::sum);
        }
    }

    @AfterAll
    static void verify() throws Exception {
        int drained = 0;
        try (ClientSession session = factory.createSession(true, true)) {
            session.start();
            ClientConsumer consumer = session.createConsumer(QUEUE);
            for (ClientMessage m = consumer.receive(2000); m != null; m = consumer.receive(2000)) {
                m.acknowledge();
                consumed.merge(m.getIntProperty("n"), 1, Integer::sum);
                drained++;
            }
        }
        factory.close();
        locator.close();
        broker.stop();
        long lost = sent.keySet().stream().filter(k -> !consumed.containsKey(k)).count();
        long twice = consumed.values().stream().filter(v -> v > 1).count();
        System.out.println("PROBE competing bodies=" + bodies + " sent=" + sent.size() + " consumed=" + consumed.size() + " leftForDrain=" + drained
                + " rollbacks=" + rollbacks + " lost=" + lost + " committedTwice=" + twice + " failures=" + failures);
        assertEquals(0, lost, "lost messages");
        assertEquals(0, twice, "messages committed by two consumers");
    }
}
