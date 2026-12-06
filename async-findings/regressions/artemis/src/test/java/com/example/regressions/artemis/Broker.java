package com.example.regressions.artemis;

import org.apache.activemq.artemis.api.core.ActiveMQException;
import org.apache.activemq.artemis.api.core.Message;
import org.apache.activemq.artemis.api.core.QueueConfiguration;
import org.apache.activemq.artemis.api.core.RoutingType;
import org.apache.activemq.artemis.api.core.SimpleString;
import org.apache.activemq.artemis.api.core.TransportConfiguration;
import org.apache.activemq.artemis.api.core.client.ActiveMQClient;
import org.apache.activemq.artemis.api.core.client.ClientConsumer;
import org.apache.activemq.artemis.api.core.client.ClientMessage;
import org.apache.activemq.artemis.api.core.client.ClientSession;
import org.apache.activemq.artemis.api.core.client.ClientSessionFactory;
import org.apache.activemq.artemis.api.core.client.ServerLocator;
import org.apache.activemq.artemis.core.config.impl.ConfigurationImpl;
import org.apache.activemq.artemis.core.remoting.impl.invm.InVMAcceptorFactory;
import org.apache.activemq.artemis.core.remoting.impl.invm.InVMConnectorFactory;
import org.apache.activemq.artemis.core.server.JournalType;
import org.apache.activemq.artemis.core.server.embedded.EmbeddedActiveMQ;

import java.nio.file.Path;

/**
 * An embedded Artemis broker with a persistent NIO journal under {@code target/artemis/}, reached
 * through the in-VM connector, so no socket is opened. The journal sits under {@code target/} rather
 * than a JUnit temporary directory because the broker can keep its files open after a failed run,
 * and Windows then refuses to delete them.
 *
 * <p>{@code max-disk-usage} is set to -1: by default Artemis stops granting producer credits once
 * the disk is more than 90 percent full, which blocks every send until the round times out and
 * says nothing about duplicate detection. Artemis has no telemetry or update check to turn off.
 */
final class Broker implements AutoCloseable {

    /** The message property each test reads back to tell its jobs apart. */
    static final String JOB = "job";

    private final EmbeddedActiveMQ embedded;
    private final ServerLocator locator;
    final ClientSessionFactory factory;

    private Broker(EmbeddedActiveMQ embedded, ServerLocator locator, ClientSessionFactory factory) {
        this.embedded = embedded;
        this.locator = locator;
        this.factory = factory;
    }

    static Broker start(String name) throws Exception {
        Path dir = Path.of("target", "artemis", name + "-" + System.nanoTime());
        ConfigurationImpl config = new ConfigurationImpl();
        config.setSecurityEnabled(false);
        config.setMaxDiskUsage(-1);
        config.setPersistenceEnabled(true);
        config.setJournalType(JournalType.NIO);
        config.setJournalDirectory(dir.resolve("journal").toString());
        config.setBindingsDirectory(dir.resolve("bindings").toString());
        config.setPagingDirectory(dir.resolve("paging").toString());
        config.setLargeMessagesDirectory(dir.resolve("large").toString());
        config.addAcceptorConfiguration(new TransportConfiguration(InVMAcceptorFactory.class.getName()));
        EmbeddedActiveMQ embedded = new EmbeddedActiveMQ().setConfiguration(config);
        embedded.start();
        ServerLocator locator = ActiveMQClient.createServerLocatorWithoutHA(
                new TransportConfiguration(InVMConnectorFactory.class.getName()));
        locator.setBlockOnDurableSend(true);
        return new Broker(embedded, locator, locator.createSessionFactory());
    }

    /** A durable message carrying {@code id} as its duplicate-detection id. */
    static ClientMessage job(ClientSession session, String id) {
        ClientMessage message = session.createMessage(true);
        message.putStringProperty(Message.HDR_DUPLICATE_DETECTION_ID, SimpleString.of(id));
        message.putStringProperty(JOB, id);
        return message;
    }

    /** A durable anycast queue of its own address, so each round starts with an empty queue. */
    void createQueue(String queue) throws ActiveMQException {
        try (ClientSession session = factory.createSession(true, true)) {
            session.createQueue(QueueConfiguration.of(queue).setRoutingType(RoutingType.ANYCAST).setDurable(true));
        }
    }

    /** Consumes every message on {@code queue}, deletes it, and returns how many it held. */
    int drainAndDelete(String queue) throws ActiveMQException {
        int delivered = 0;
        try (ClientSession session = factory.createSession(true, true)) {
            session.start();
            try (ClientConsumer consumer = session.createConsumer(queue)) {
                // receiveImmediate asks the broker, so null means the queue holds nothing more.
                for (ClientMessage m = consumer.receiveImmediate(); m != null; m = consumer.receiveImmediate()) {
                    m.acknowledge();
                    delivered++;
                }
            }
            session.deleteQueue(queue);
        }
        return delivered;
    }

    @Override
    public void close() throws Exception {
        factory.close();
        locator.close();
        embedded.stop();
    }
}
