package com.example;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import org.apache.rocketmq.broker.BrokerController;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.common.BrokerConfig;
import org.apache.rocketmq.common.MQVersion;
import org.apache.rocketmq.remoting.protocol.RemotingCommand;
import org.apache.rocketmq.common.TopicConfig;
import org.apache.rocketmq.common.message.Message;
import org.apache.rocketmq.namesrv.NamesrvController;
import org.apache.rocketmq.common.namesrv.NamesrvConfig;
import org.apache.rocketmq.remoting.netty.NettyClientConfig;
import org.apache.rocketmq.remoting.netty.NettyServerConfig;
import org.apache.rocketmq.store.config.MessageStoreConfig;

/** One name server and one broker in this JVM, on loopback, with a fresh store. */
public final class Mq implements AutoCloseable {
    public final String namesrv;
    private final NamesrvController names;
    private final Path dir;
    private final int brokerPort;
    public BrokerController broker;

    private Mq(Path dir, int namesrvPort, int brokerPort) throws Exception {
        // BrokerStartup and NamesrvStartup set this; without it every request goes out as version 0 and the name server drops the topics
        System.setProperty(RemotingCommand.REMOTING_VERSION_KEY, Integer.toString(MQVersion.CURRENT_VERSION));
        this.dir = dir;
        System.setProperty("user.home", dir.toString());
        NettyServerConfig ns = new NettyServerConfig();
        ns.setListenPort(namesrvPort);
        names = new NamesrvController(new NamesrvConfig(), ns, new NettyClientConfig());
        if (!names.initialize()) throw new IllegalStateException("namesrv");
        names.start();
        namesrv = "127.0.0.1:" + namesrvPort;
        this.brokerPort = brokerPort;
        startBroker();
    }

    public static Mq start() throws Exception {
        return new Mq(Files.createTempDirectory("rocketmq"), free(), freePair());
    }

    /** A broker over an existing directory and fixed ports, for a broker that runs in a process of its own. */
    static Mq open(Path dir, int namesrvPort, int brokerPort) throws Exception {
        return new Mq(dir, namesrvPort, brokerPort);
    }

    public void startBroker() throws Exception {
        BrokerConfig bc = new BrokerConfig();
        bc.setBrokerName("probe-broker");
        bc.setNamesrvAddr(namesrv);
        bc.setBrokerIP1("127.0.0.1");
        bc.setTransactionCheckInterval(2_000);
        bc.setTransactionTimeOut(2_000);
        bc.setRecallMessageEnable(true);
        NettyServerConfig server = new NettyServerConfig();
        server.setListenPort(brokerPort);
        MessageStoreConfig store = new MessageStoreConfig();
        store.setStorePathRootDir(dir.resolve("store").toString());
        store.setStorePathCommitLog(dir.resolve("store").resolve("commitlog").toString());
        store.setHaListenPort(free());
        store.setMappedFileSizeCommitLog(64 * 1024 * 1024);
        store.setMappedFileSizeConsumeQueue(300_000);
        store.setTimerWheelEnable(true);
        if (Integer.getInteger("compactEvery") != null) {
            store.setCompactionScheduleInternal(Integer.getInteger("compactEvery"));
            store.setCompactionCqMappedFileSize(46 * 2_000);
            store.setCompactionMappedFileSize(1024 * 1024);
        }
        broker = new BrokerController(bc, server, new NettyClientConfig(), store);
        if (!broker.initialize()) {
            errors();
            throw new IllegalStateException("broker did not initialize");
        }
        broker.start();
        long end = System.currentTimeMillis() + 60_000;
        while (names.getRouteInfoManager().pickupTopicRouteData("TBW102") == null && System.currentTimeMillis() < end) {
            Thread.sleep(200);
            broker.registerBrokerAll(true, false, true);
        }
        if (names.getRouteInfoManager().pickupTopicRouteData("TBW102") == null) throw new IllegalStateException("broker did not register");
    }

    public void stopBroker() {
        broker.shutdown();
        broker = null;
    }

    public void topic(String name, int queues, Map<String, String> attributes) {
        TopicConfig t = new TopicConfig(name, queues, queues);
        if (!attributes.isEmpty()) t.setAttributes(new HashMap<>(attributes));
        broker.getTopicConfigManager().updateTopicConfig(t);
        long end = System.currentTimeMillis() + 60_000;
        do {
            broker.registerBrokerAll(true, false, true);
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        } while (names.getRouteInfoManager().pickupTopicRouteData(name) == null && System.currentTimeMillis() < end);
        if (names.getRouteInfoManager().pickupTopicRouteData(name) == null) throw new IllegalStateException("no route for " + name);
    }

    /** The last error lines of the broker's own logs. */
    void errors() throws IOException {
        try (var files = Files.walk(dir)) {
            for (Path f : files.filter(p -> p.toString().endsWith(".log") && p.toString().contains("rocketmqlogs")).toList()) {
                List<String> lines = Files.readAllLines(f, StandardCharsets.ISO_8859_1);
                List<String> bad = new ArrayList<>();
                for (int i = 0; i < lines.size(); i++) {
                    String l = lines.get(i);
                    if (l.contains(" ERROR ") || l.contains("Exception")) bad.add(f.getFileName() + " " + l);
                }
                bad.stream().skip(Math.max(0, bad.size() - 8)).forEach(l -> System.out.println("LOG " + l));
            }
        }
    }

    /** Files an interrupted compaction round has left in the scratch folders. */
    String scratch() throws IOException {
        try (var files = Files.walk(dir)) {
            return files.filter(p -> p.toString().replace('\\', '/').contains("/compacting/") && Files.isRegularFile(p)).map(p -> dir.relativize(p).toString().replaceFirst(".*?store/compaction/", "") + " (" + p.toFile().length() + " B)").sorted().toList().toString();
        }
    }

    /** Shuts broker and name server down and leaves the store where it is. */
    void stop() {
        if (broker != null) broker.shutdown();
        names.shutdown();
    }

    String route(String topic) {
        var r = names.getRouteInfoManager().pickupTopicRouteData(topic);
        return r == null ? "none; brokers=" + new String(names.getRouteInfoManager().getAllClusterInfo().encode()) : r.getQueueDatas().toString();
    }

    public DefaultMQProducer producer(String group) throws Exception {
        DefaultMQProducer p = new DefaultMQProducer(group);
        p.setNamesrvAddr(namesrv);
        p.setSendMsgTimeout(10_000);
        p.start();
        return p;
    }

    public static Message message(String topic, String id) {
        Message m = new Message(topic, id.getBytes(StandardCharsets.UTF_8));
        m.setKeys(id);
        return m;
    }

    /** A port whose neighbour two below, the broker's "VIP" port, is free as well. */
    static int freePair() throws IOException {
        while (true) {
            int port = free();
            try (ServerSocket a = new ServerSocket(port); ServerSocket b = new ServerSocket(port - 2)) {
                return port;
            } catch (IOException taken) {
                // try another
            }
        }
    }

    static int free() throws IOException {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    @Override
    public void close() {
        if (broker != null) broker.shutdown();
        names.shutdown();
        if (Boolean.getBoolean("keep")) {
            System.out.println("store kept in " + dir);
            return;
        }
        try (var files = Files.walk(dir)) {
            files.sorted(Comparator.reverseOrder()).forEach(f -> f.toFile().delete());
        } catch (IOException ignored) {
            // files the broker still maps stay behind on Windows
        }
    }
}
