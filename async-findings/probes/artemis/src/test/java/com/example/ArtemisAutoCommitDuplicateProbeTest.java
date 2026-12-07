package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.activemq.artemis.api.core.Message;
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
 * Eight threads send a message with the same duplicate-detection id on auto-commit sessions (no client
 * transaction). The broker must keep exactly one. Then everything is drained: each id must be found once.
 */
class ArtemisAutoCommitDuplicateProbeTest {
    static final int THREADS = 8;
    static final SimpleString QUEUE = SimpleString.of("jobs");
    static EmbeddedActiveMQ broker;
    static ServerLocator locator;
    static ClientSessionFactory factory;
    static final AtomicInteger bodies = new AtomicInteger(), seq = new AtomicInteger();
    static final AtomicInteger committed = new AtomicInteger(), refused = new AtomicInteger();
    static final Map<String, Integer> failures = new ConcurrentHashMap<>();

    @TempDir
    static Path dir;

    @BeforeAll
    static void start() throws Exception {
        ConfigurationImpl config = new ConfigurationImpl();
        config.setSecurityEnabled(false);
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
        factory = locator.createSessionFactory();
    }

    @AsyncTest(threads = THREADS, invocations = 50, detectAll = true, timeoutMs = 120000, excludes = DetectorType.SEMAPHORE)
    void sameDuplicateId() {
        String id = "job-" + (seq.getAndIncrement() / THREADS);
        try (ClientSession session = factory.createSession(true, true)) {
            ClientProducer producer = session.createProducer(QUEUE);
            ClientMessage message = session.createMessage(true);
            message.putStringProperty(Message.HDR_DUPLICATE_DETECTION_ID, SimpleString.of(id));
            message.putStringProperty("job", id);
            producer.send(message);
            committed.incrementAndGet();
        } catch (Exception e) {
            if (String.valueOf(e.getMessage()).toLowerCase().contains("duplicate")) {
                refused.incrementAndGet();
            } else {
                failures.merge(e.getClass().getSimpleName() + ": " + e.getMessage(), 1, Integer::sum);
            }
        }
        bodies.incrementAndGet();
    }

    @AfterAll
    static void verify() throws Exception {
        Map<String, Integer> found = new HashMap<>();
        try (ClientSession session = factory.createSession(true, true)) {
            session.start();
            ClientConsumer consumer = session.createConsumer(QUEUE);
            for (ClientMessage m = consumer.receive(2000); m != null; m = consumer.receive(2000)) {
                m.acknowledge();
                found.merge(m.getStringProperty("job"), 1, Integer::sum);
            }
        }
        factory.close();
        locator.close();
        broker.stop();
        long ids = seq.get() / THREADS;
        long doubled = found.values().stream().filter(v -> v > 1).count();
        System.out.println("PROBE duplicate bodies=" + bodies + " ids=" + ids + " commitsOk=" + committed + " refused=" + refused
                + " delivered=" + found.values().stream().mapToInt(Integer::intValue).sum() + " distinct=" + found.size() + " idsDeliveredTwice=" + doubled + " failures=" + failures);
        assertEquals(ids, found.size(), "distinct jobs delivered");
        assertEquals(0, doubled, "jobs delivered twice");
    }
}
