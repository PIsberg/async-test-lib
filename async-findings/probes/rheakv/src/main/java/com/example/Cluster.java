package com.example;

import com.alipay.sofa.jraft.Status;
import com.alipay.sofa.jraft.rhea.storage.BaseKVStoreClosure;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import com.alipay.sofa.jraft.rhea.client.DefaultRheaKVStore;
import com.alipay.sofa.jraft.rhea.client.RheaKVStore;
import com.alipay.sofa.jraft.rhea.options.PlacementDriverOptions;
import com.alipay.sofa.jraft.rhea.options.RegionRouteTableOptions;
import com.alipay.sofa.jraft.rhea.options.RheaKVStoreOptions;
import com.alipay.sofa.jraft.rhea.options.StoreEngineOptions;
import com.alipay.sofa.jraft.rhea.options.configured.*;
import com.alipay.sofa.jraft.rhea.storage.StorageType;
import com.alipay.sofa.jraft.util.Endpoint;
import java.io.IOException;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** Three RheaKV store nodes with one region on loopback, in this JVM, and a client that owns no engine. */
public final class Cluster implements AutoCloseable {
    public final List<DefaultRheaKVStore> nodes = new ArrayList<>();
    public final DefaultRheaKVStore client = new DefaultRheaKVStore();
    private final List<RheaKVStoreOptions> options = new ArrayList<>();

    public static Cluster start() throws IOException, InterruptedException {
        return start(StorageType.valueOf(System.getProperty("storage", "RocksDB")));
    }

    public static Cluster start(StorageType storage) throws IOException, InterruptedException {
        Cluster c = new Cluster();
        Path dir = Files.createTempDirectory("rheakv");
        int[] ports = new int[3];
        List<ServerSocket> held = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            ServerSocket s = new ServerSocket(0);
            held.add(s);
            ports[i] = s.getLocalPort();
        }
        for (ServerSocket s : held) s.close();
        String servers = "127.0.0.1:" + ports[0] + ",127.0.0.1:" + ports[1] + ",127.0.0.1:" + ports[2];
        for (int i = 0; i < 3; i++) {
            StoreEngineOptions engine = StoreEngineOptionsConfigured.newConfigured()
                    .withStorageType(storage)
                    .withRocksDBOptions(RocksDBOptionsConfigured.newConfigured().withDbPath(dir.resolve("db" + i).toString()).config())
                    .withRaftDataPath(dir.resolve("raft" + i).toString())
                    .withServerAddress(new Endpoint("127.0.0.1", ports[i]))
                    .config();
            RheaKVStoreOptions o = RheaKVStoreOptionsConfigured.newConfigured()
                    .withClusterName("probe")
                    .withInitialServerList(servers)
                    .withStoreEngineOptions(engine)
                    .withPlacementDriverOptions(placement(servers))
                    .config();
            c.options.add(o);
            c.nodes.add(new DefaultRheaKVStore());
        }
        List<Thread> starts = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            int n = i;
            Thread t = new Thread(() -> {
                if (!c.nodes.get(n).init(c.options.get(n))) throw new IllegalStateException("node " + n + " did not start");
            });
            starts.add(t);
            t.start();
        }
        for (Thread t : starts) t.join();
        RheaKVStoreOptions o = RheaKVStoreOptionsConfigured.newConfigured()
                .withClusterName("probe")
                .withPlacementDriverOptions(placement(servers))
                .config();
        if (!c.client.init(o)) throw new IllegalStateException("client did not start");
        long end = System.currentTimeMillis() + 30_000;
        while (true) {
            try {
                if (Boolean.TRUE.equals(c.client.bPut("ready", bytes("1")))) return c;
            } catch (RuntimeException e) {
                if (System.currentTimeMillis() > end) throw e;
            }
            Thread.sleep(200);
        }
    }

    private static PlacementDriverOptions placement(String servers) {
        List<RegionRouteTableOptions> routes = MultiRegionRouteTableOptionsConfigured.newConfigured()
                .withInitialServerList(-1L, servers)
                .config();
        return PlacementDriverOptionsConfigured.newConfigured().withFake(true).withRegionRouteTableOptionsList(routes).config();
    }

    /** The node that leads the single region now, or -1. */
    public int leader() {
        for (int i = 0; i < nodes.size(); i++) {
            DefaultRheaKVStore n = nodes.get(i);
            if (n != null && n.isLeader(-1)) return i;
        }
        return -1;
    }

    public void stop(int i) {
        nodes.get(i).shutdown();
        nodes.set(i, null);
    }

    public void restart(int i) {
        DefaultRheaKVStore n = new DefaultRheaKVStore();
        if (!n.init(options.get(i))) throw new IllegalStateException("node " + i + " did not restart");
        nodes.set(i, n);
    }

    /** What node i holds for a key in its own storage, bypassing raft. */
    public String local(int i, String key) throws InterruptedException {
        CountDownLatch done = new CountDownLatch(1);
        BaseKVStoreClosure closure = new BaseKVStoreClosure() {
            @Override
            public void run(Status status) {
                done.countDown();
            }
        };
        nodes.get(i).getStoreEngine().getRawKVStore().get(bytes(key), false, closure);
        if (!done.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("local read");
        return string((byte[]) closure.getData());
    }

    /** All three local copies, once they have stopped changing. */
    public String[] copies(String key) throws InterruptedException {
        String[] before = null;
        for (int tries = 0; tries < 20; tries++) {
            Thread.sleep(1_000);
            String[] now = {local(0, key), local(1, key), local(2, key)};
            if (java.util.Arrays.equals(now, before)) return now;
            before = now;
        }
        return before;
    }

    public RheaKVStore store() {
        return client;
    }

    public static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    public static String string(byte[] b) {
        return b == null ? null : new String(b, StandardCharsets.UTF_8);
    }

    @Override
    public void close() {
        client.shutdown();
        for (DefaultRheaKVStore n : nodes) if (n != null) n.shutdown();
    }
}
