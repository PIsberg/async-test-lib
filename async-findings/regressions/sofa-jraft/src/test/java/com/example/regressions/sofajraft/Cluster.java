package com.example.regressions.sofajraft;

import com.alipay.sofa.jraft.rhea.client.DefaultRheaKVStore;
import com.alipay.sofa.jraft.rhea.client.RheaKVStore;
import com.alipay.sofa.jraft.rhea.options.PlacementDriverOptions;
import com.alipay.sofa.jraft.rhea.options.RegionRouteTableOptions;
import com.alipay.sofa.jraft.rhea.options.RheaKVStoreOptions;
import com.alipay.sofa.jraft.rhea.options.StoreEngineOptions;
import com.alipay.sofa.jraft.rhea.options.configured.MultiRegionRouteTableOptionsConfigured;
import com.alipay.sofa.jraft.rhea.options.configured.PlacementDriverOptionsConfigured;
import com.alipay.sofa.jraft.rhea.options.configured.RheaKVStoreOptionsConfigured;
import com.alipay.sofa.jraft.rhea.options.configured.RocksDBOptionsConfigured;
import com.alipay.sofa.jraft.rhea.options.configured.StoreEngineOptionsConfigured;
import com.alipay.sofa.jraft.rhea.storage.StorageType;
import com.alipay.sofa.jraft.util.Endpoint;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

/**
 * Three RheaKV store nodes serving one region, and a client that owns no store engine, all in this
 * JVM. The nodes listen on free loopback ports picked at start, keep their data under
 * {@code target/rheakv/}, and use a fake placement driver, so nothing leaves the host. The jars of
 * SOFAJRaft 1.4.1, Bolt and sofa-common-tools hold no URL besides pom, licence and DTD strings: no
 * telemetry, no update check.
 */
final class Cluster implements AutoCloseable {

    private final List<DefaultRheaKVStore> nodes = new ArrayList<>();
    private final DefaultRheaKVStore client = new DefaultRheaKVStore();
    private final StorageType storage;

    private Cluster(StorageType storage) {
        this.storage = storage;
    }

    static Cluster start(StorageType storage) throws IOException, InterruptedException {
        Cluster c = new Cluster(storage);
        Path dir = Files.createDirectories(Paths.get("target", "rheakv", storage + "-" + System.nanoTime()));
        int[] ports = freePorts(3);
        String servers = "127.0.0.1:" + ports[0] + ",127.0.0.1:" + ports[1] + ",127.0.0.1:" + ports[2];
        List<RheaKVStoreOptions> options = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            StoreEngineOptions engine = StoreEngineOptionsConfigured.newConfigured()
                    .withStorageType(storage)
                    .withRocksDBOptions(RocksDBOptionsConfigured.newConfigured()
                            .withDbPath(dir.resolve("db" + i).toString()).config())
                    .withRaftDataPath(dir.resolve("raft" + i).toString())
                    .withServerAddress(new Endpoint("127.0.0.1", ports[i]))
                    .config();
            options.add(RheaKVStoreOptionsConfigured.newConfigured()
                    // one name per storage: with one shared name, the second cluster's client in this JVM
                    // routed every call to the first cluster
                    .withClusterName("regression-" + storage)
                    .withInitialServerList(servers)
                    .withStoreEngineOptions(engine)
                    .withPlacementDriverOptions(placement(servers))
                    .config());
            c.nodes.add(new DefaultRheaKVStore());
        }
        List<Thread> starts = new ArrayList<>();
        List<Integer> failed = java.util.Collections.synchronizedList(new ArrayList<>());
        for (int i = 0; i < 3; i++) {
            int n = i;
            Thread t = new Thread(() -> {
                if (!c.nodes.get(n).init(options.get(n))) {
                    failed.add(n);
                }
            }, "rheakv-start-" + i);
            starts.add(t);
            t.start();
        }
        for (Thread t : starts) {
            t.join();
        }
        if (!failed.isEmpty()) {
            c.close();
            throw new IllegalStateException("nodes " + failed + " did not start");
        }
        if (!c.client.init(RheaKVStoreOptionsConfigured.newConfigured()
                .withClusterName("regression-" + storage)
                .withPlacementDriverOptions(placement(servers))
                .config())) {
            c.close();
            throw new IllegalStateException("the client did not start");
        }
        long end = System.currentTimeMillis() + 30_000;
        while (true) {
            try {
                if (Boolean.TRUE.equals(c.client.bPut("ready", bytes("1")))) {
                    return c;
                }
            } catch (RuntimeException notYet) {
                if (System.currentTimeMillis() > end) {
                    c.close();
                    throw notYet;
                }
            }
            Thread.sleep(200);
        }
    }

    private static int[] freePorts(int n) throws IOException {
        int[] ports = new int[n];
        List<ServerSocket> held = new ArrayList<>();
        try {
            for (int i = 0; i < n; i++) {
                ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
                held.add(s);
                ports[i] = s.getLocalPort();
            }
        } finally {
            for (ServerSocket s : held) {
                s.close();
            }
        }
        return ports;
    }

    private static PlacementDriverOptions placement(String servers) {
        List<RegionRouteTableOptions> routes = MultiRegionRouteTableOptionsConfigured.newConfigured()
                .withInitialServerList(-1L, servers)
                .config();
        return PlacementDriverOptionsConfigured.newConfigured()
                .withFake(true).withRegionRouteTableOptionsList(routes).config();
    }

    StorageType storage() {
        return storage;
    }

    RheaKVStore store() {
        return client;
    }

    static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    static String string(byte[] b) {
        return b == null ? null : new String(b, StandardCharsets.UTF_8);
    }

    @Override
    public void close() {
        client.shutdown();
        for (DefaultRheaKVStore n : nodes) {
            n.shutdown();
        }
    }
}
