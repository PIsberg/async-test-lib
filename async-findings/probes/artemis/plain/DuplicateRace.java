import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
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
import org.apache.activemq.artemis.core.server.embedded.EmbeddedActiveMQ;

/**
 * Artemis only. N sessions send a message with the same duplicate-detection id, then commit.
 * Mode "together": every session has sent before the first one commits (a latch).
 * Mode "oneByOne": each session sends and commits before the next sends (control).
 * Mode "race": the sessions send and commit with no coordination beyond a common start.
 * Mode "nontx": auto-commit sends at the same time.
 * Mode "nontx-oneByOne": auto-commit sends one after another (control).
 */
public class DuplicateRace {
    static final SimpleString QUEUE = SimpleString.of("jobs");
    static final int N = 8, IDS = 50;

    public static void main(String[] args) throws Exception {
        String mode = args[0];
        Path dir = Files.createTempDirectory("artemis");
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
        EmbeddedActiveMQ broker = new EmbeddedActiveMQ().setConfiguration(config);
        broker.start();
        ServerLocator locator = ActiveMQClient.createServerLocatorWithoutHA(new TransportConfiguration(InVMConnectorFactory.class.getName()));
        locator.setBlockOnDurableSend(true);
        ClientSessionFactory factory = locator.createSessionFactory();
        AtomicInteger ok = new AtomicInteger(), failed = new AtomicInteger();
        String[] firstError = new String[1];
        for (int k = 0; k < IDS; k++) {
            String id = "job-" + k;
            if (mode.endsWith("oneByOne")) {
                for (int t = 0; t < N; t++) send(factory, id, null, null, mode.startsWith("nontx"), ok, failed, firstError);
            } else {
                CountDownLatch start = new CountDownLatch(1);
                CountDownLatch sent = new CountDownLatch(N);
                Thread[] ts = new Thread[N];
                for (int t = 0; t < N; t++) {
                    ts[t] = new Thread(() -> send(factory, id, start, mode.equals("together") ? sent : null, mode.equals("nontx"), ok, failed, firstError));
                    ts[t].start();
                }
                start.countDown();
                for (Thread t : ts) t.join(30_000);
            }
        }
        int delivered = 0;
        java.util.Map<String, Integer> found = new java.util.HashMap<>();
        try (ClientSession session = factory.createSession(true, true)) {
            session.start();
            ClientConsumer consumer = session.createConsumer(QUEUE);
            for (ClientMessage m = consumer.receive(2000); m != null; m = consumer.receive(2000)) {
                m.acknowledge();
                delivered++;
                found.merge(m.getStringProperty("job"), 1, Integer::sum);
            }
        }
        System.out.println("RESULT " + mode + " ids=" + IDS + " sendersPerId=" + N + " commitsOk=" + ok + " commitsFailed=" + failed
                + " delivered=" + delivered + " distinct=" + found.size() + " idsDeliveredMoreThanOnce=" + found.values().stream().filter(v -> v > 1).count()
                + " mostCopies=" + found.values().stream().mapToInt(Integer::intValue).max().orElse(0) + " firstError=" + firstError[0]);
        factory.close();
        locator.close();
        broker.stop();
        System.exit(0);
    }

    static void send(ClientSessionFactory factory, String id, CountDownLatch start, CountDownLatch sent, boolean autoCommit,
                     AtomicInteger ok, AtomicInteger failed, String[] firstError) {
        try (ClientSession session = factory.createSession(autoCommit, autoCommit)) {
            ClientMessage message = session.createMessage(true);
            message.putStringProperty(Message.HDR_DUPLICATE_DETECTION_ID, SimpleString.of(id));
            message.putStringProperty("job", id);
            if (start != null) start.await();
            session.createProducer(QUEUE).send(message);
            if (sent != null) {
                sent.countDown();
                sent.await();
            }
            if (!autoCommit) session.commit();
            ok.incrementAndGet();
        } catch (Exception e) {
            failed.incrementAndGet();
            if (firstError[0] == null) firstError[0] = e.getClass().getSimpleName() + ": " + e.getMessage();
        }
    }
}
