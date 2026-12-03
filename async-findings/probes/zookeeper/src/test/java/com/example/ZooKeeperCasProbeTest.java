package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.zookeeper.CreateMode;
import org.apache.zookeeper.KeeperException;
import org.apache.zookeeper.Op;
import org.apache.zookeeper.Watcher;
import org.apache.zookeeper.ZooDefs;
import org.apache.zookeeper.ZooKeeper;
import org.apache.zookeeper.data.Stat;
import org.apache.zookeeper.server.ServerCnxnFactory;
import org.apache.zookeeper.server.ZooKeeperServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/**
 * A standalone server in this JVM, one client per lane. Every body: races to create a node named
 * after its round, adds one to a counter with a version-checked write, moves one unit between two
 * accounts in a multi transaction, and takes a sequential node.
 */
class ZooKeeperCasProbeTest {
    static final int THREADS = 8;
    static ServerCnxnFactory server;
    static final ZooKeeper[] CLIENTS = new ZooKeeper[THREADS];
    static final AtomicInteger bodies = new AtomicInteger(), seq = new AtomicInteger();
    static final AtomicInteger created = new AtomicInteger(), exists = new AtomicInteger(), casRetries = new AtomicInteger();
    static final AtomicInteger increments = new AtomicInteger(), transfers = new AtomicInteger();
    static final Map<String, Integer> sequential = new ConcurrentHashMap<>(), failures = new ConcurrentHashMap<>();

    @BeforeAll
    static void start() throws Exception {
        // not @TempDir: the server keeps its log files open past shutdown, which Windows will not delete
        Path dir = Files.createTempDirectory("zk-probe");
        ZooKeeperServer zk = new ZooKeeperServer(Files.createDirectories(dir.resolve("snap")).toFile(),
                Files.createDirectories(dir.resolve("log")).toFile(), 2000);
        server = ServerCnxnFactory.createFactory(new InetSocketAddress("127.0.0.1", 0), 100);
        server.startup(zk);
        for (int i = 0; i < THREADS; i++) {
            CountDownLatch up = new CountDownLatch(1);
            CLIENTS[i] = new ZooKeeper("127.0.0.1:" + server.getLocalPort(), 30000, e -> {
                if (e.getState() == Watcher.Event.KeeperState.SyncConnected) up.countDown();
            });
            up.await();
        }
        node("/counter", "0");
        node("/a", "10000");
        node("/b", "0");
        node("/seq", "");
        node("/once", "");
    }

    static void node(String path, String value) throws Exception {
        CLIENTS[0].create(path, value.getBytes(StandardCharsets.UTF_8), ZooDefs.Ids.OPEN_ACL_UNSAFE, CreateMode.PERSISTENT);
    }

    static long read(ZooKeeper zk, String path, Stat stat) throws Exception {
        return Long.parseLong(new String(zk.getData(path, false, stat), StandardCharsets.UTF_8));
    }

    static byte[] bytes(long value) {
        return Long.toString(value).getBytes(StandardCharsets.UTF_8);
    }

    @AsyncTest(threads = THREADS, invocations = 50, detectAll = true, timeoutMs = 120000)
    void coordinate() {
        int n = seq.getAndIncrement();
        ZooKeeper zk = CLIENTS[n % THREADS];
        try {
            try {
                zk.create("/once/r" + n / THREADS, new byte[0], ZooDefs.Ids.OPEN_ACL_UNSAFE, CreateMode.PERSISTENT);
                created.incrementAndGet();
            } catch (KeeperException.NodeExistsException e) {
                exists.incrementAndGet();
            }
            while (true) {
                Stat stat = new Stat();
                long value = read(zk, "/counter", stat);
                try {
                    zk.setData("/counter", bytes(value + 1), stat.getVersion());
                    increments.incrementAndGet();
                    break;
                } catch (KeeperException.BadVersionException e) {
                    casRetries.incrementAndGet();
                }
            }
            while (true) {
                Stat a = new Stat(), b = new Stat();
                long from = read(zk, "/a", a), to = read(zk, "/b", b);
                try {
                    zk.multi(List.of(Op.setData("/a", bytes(from - 1), a.getVersion()), Op.setData("/b", bytes(to + 1), b.getVersion())));
                    transfers.incrementAndGet();
                    break;
                } catch (KeeperException.BadVersionException e) {
                    casRetries.incrementAndGet();
                }
            }
            String path = zk.create("/seq/n-", new byte[0], ZooDefs.Ids.OPEN_ACL_UNSAFE, CreateMode.PERSISTENT_SEQUENTIAL);
            sequential.merge(path, 1, Integer::sum);
        } catch (Exception e) {
            failures.merge(e.getClass().getSimpleName() + ": " + e.getMessage(), 1, Integer::sum);
        }
        bodies.incrementAndGet();
    }

    @AfterAll
    static void verify() throws Exception {
        ZooKeeper zk = CLIENTS[0];
        long counter = read(zk, "/counter", null), a = read(zk, "/a", null), b = read(zk, "/b", null);
        int once = zk.getChildren("/once", false).size();
        int seqNodes = zk.getChildren("/seq", false).size();
        System.out.println("PROBE zookeeper bodies=" + bodies + " created=" + created + " refused=" + exists + " onceNodes=" + once
                + " increments=" + increments + " counter=" + counter + " transfers=" + transfers + " a=" + a + " b=" + b
                + " sequentialNames=" + sequential.size() + " sequentialNodes=" + seqNodes + " casRetries=" + casRetries + " failures=" + failures);
        for (ZooKeeper client : CLIENTS) client.close();
        server.shutdown();
        assertEquals(once, created.get(), "one winner per name");
        assertEquals(increments.get(), counter);
        assertEquals(10000, a + b);
        assertEquals(transfers.get(), b);
        assertEquals(bodies.get(), sequential.size());
    }
}
