package com.example.regressions.rocketmq;

import org.apache.rocketmq.broker.BrokerController;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.common.BrokerConfig;
import org.apache.rocketmq.common.MQVersion;
import org.apache.rocketmq.common.TopicConfig;
import org.apache.rocketmq.common.namesrv.NamesrvConfig;
import org.apache.rocketmq.namesrv.NamesrvController;
import org.apache.rocketmq.remoting.netty.NettyClientConfig;
import org.apache.rocketmq.remoting.netty.NettyServerConfig;
import org.apache.rocketmq.remoting.protocol.RemotingCommand;
import org.apache.rocketmq.store.config.MessageStoreConfig;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;

/**
 * One name server and one broker in this JVM, on loopback, with a fresh store under {@code target/}
 * (a broker that is still mapping its files cannot have them deleted on Windows, and a JUnit
 * {@code @TempDir} would fail the test for it). Settings follow the report's probe: compaction every
 * second instead of every 15 minutes, 1 MiB compaction log files.
 *
 * <p>Nothing here reaches beyond loopback: the clients and the broker are given the name server's
 * address, so neither asks an address server for one ({@code fetchNamesrvAddrByAddressServer} is
 * off by default), and broker metrics export is off by default.
 *
 * <p>The broker refuses every write once the store's partition is 90% full, and no setting lifts
 * that ({@code CleanCommitLogService} clamps the warning ratio to 0.9), so the constructor fails
 * fast on such a disk rather than letting the tests fail at their first send.
 */
final class EmbeddedBroker implements AutoCloseable {

    final String namesrv;
    final BrokerController broker;
    private final NamesrvController names;
    private final Path dir;

    EmbeddedBroker(String name) throws Exception {
        // BrokerStartup and NamesrvStartup set this; without it every request goes out as version 0
        // and the name server drops the broker's topics.
        System.setProperty(RemotingCommand.REMOTING_VERSION_KEY, Integer.toString(MQVersion.CURRENT_VERSION));
        dir = Files.createDirectories(Path.of("target", "rocketmq", name + "-" + System.nanoTime())).toAbsolutePath();
        java.nio.file.FileStore disk = Files.getFileStore(dir);
        double used = 1.0 - (double) disk.getUsableSpace() / disk.getTotalSpace();
        if (used >= 0.9) {
            throw new IllegalStateException(String.format("the partition of %s is %.0f%% full; RocketMQ refuses"
                    + " writes at 90%%, so this test cannot run here", dir, used * 100));
        }

        NettyServerConfig namesrvServer = new NettyServerConfig();
        namesrvServer.setListenPort(free());
        names = new NamesrvController(new NamesrvConfig(), namesrvServer, new NettyClientConfig());
        if (!names.initialize()) {
            throw new IllegalStateException("the name server did not initialize");
        }
        names.start();
        namesrv = "127.0.0.1:" + namesrvServer.getListenPort();

        BrokerConfig config = new BrokerConfig();
        config.setBrokerName("regression-broker");
        config.setNamesrvAddr(namesrv);
        config.setBrokerIP1("127.0.0.1");
        NettyServerConfig server = new NettyServerConfig();
        server.setListenPort(freePair());
        MessageStoreConfig store = new MessageStoreConfig();
        store.setStorePathRootDir(dir.resolve("store").toString());
        store.setStorePathCommitLog(dir.resolve("store").resolve("commitlog").toString());
        store.setHaListenPort(free());
        store.setMappedFileSizeCommitLog(64 * 1024 * 1024);
        store.setMappedFileSizeConsumeQueue(300_000);
        store.setCompactionScheduleInternal(1_000);
        store.setCompactionCqMappedFileSize(46 * 2_000);
        store.setCompactionMappedFileSize(1024 * 1024);
        broker = new BrokerController(config, server, new NettyClientConfig(), store);
        if (!broker.initialize()) {
            throw new IllegalStateException("the broker did not initialize");
        }
        broker.start();
        waitForRoute("TBW102");
    }

    /** A compacted topic ({@code cleanup.policy=COMPACTION}) with this many queues, routed. */
    void compactedTopic(String topic, int queues) {
        TopicConfig t = new TopicConfig(topic, queues, queues);
        t.setAttributes(new HashMap<>(Map.of("+cleanup.policy", "COMPACTION")));
        broker.getTopicConfigManager().updateTopicConfig(t);
        waitForRoute(topic);
    }

    DefaultMQProducer producer(String group) throws Exception {
        DefaultMQProducer p = new DefaultMQProducer(group);
        p.setNamesrvAddr(namesrv);
        p.setSendMsgTimeout(10_000);
        p.start();
        return p;
    }

    private void waitForRoute(String topic) {
        long end = System.currentTimeMillis() + 60_000;
        while (names.getRouteInfoManager().pickupTopicRouteData(topic) == null && System.currentTimeMillis() < end) {
            broker.registerBrokerAll(true, false, true);
            sleep(100);
        }
        if (names.getRouteInfoManager().pickupTopicRouteData(topic) == null) {
            throw new IllegalStateException("the name server has no route for " + topic);
        }
    }

    static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** A port whose neighbour two below, the broker's "VIP" port, is free as well. */
    private static int freePair() throws IOException {
        while (true) {
            int port = free();
            try (ServerSocket a = new ServerSocket(port); ServerSocket b = new ServerSocket(port - 2)) {
                return port;
            } catch (IOException taken) {
                // try another
            }
        }
    }

    private static int free() throws IOException {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    @Override
    public void close() {
        broker.shutdown();
        names.shutdown();
        try (var files = Files.walk(dir)) {
            files.sorted(Comparator.reverseOrder()).forEach(f -> f.toFile().delete());
        } catch (IOException ignored) {
            // files the broker still maps stay behind on Windows, under target/
        }
    }
}
