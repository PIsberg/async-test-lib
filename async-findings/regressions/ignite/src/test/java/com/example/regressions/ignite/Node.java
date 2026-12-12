package com.example.regressions.ignite;

import org.apache.ignite.Ignite;
import org.apache.ignite.Ignition;
import org.apache.ignite.configuration.DataRegionConfiguration;
import org.apache.ignite.configuration.DataStorageConfiguration;
import org.apache.ignite.configuration.IgniteConfiguration;
import org.apache.ignite.failure.AbstractFailureHandler;
import org.apache.ignite.failure.FailureContext;
import org.apache.ignite.spi.discovery.tcp.TcpDiscoverySpi;
import org.apache.ignite.spi.discovery.tcp.ipfinder.vm.TcpDiscoveryVmIpFinder;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * One in-JVM Ignite 2 server node: persistence off, discovery on 127.0.0.1 only, a work directory
 * under {@code target/}, and a failure handler that records each call instead of halting the JVM,
 * which is what the default {@code StopNodeOrHaltFailureHandler} does on a critical error.
 */
final class Node {

    /** Every failure handler call, as {@code type: error}. */
    static final List<String> FAILURES = new CopyOnWriteArrayList<>();

    private Node() { /* static helpers */ }

    static Ignite start(String name) throws IOException {
        int port;
        try (ServerSocket free = new ServerSocket(0)) {
            port = free.getLocalPort();
        }
        // The one port and the one address: with a range, a second Ignite JVM on this host bound a
        // port in it and the two joined into one cluster (#2082 review).
        TcpDiscoveryVmIpFinder finder = new TcpDiscoveryVmIpFinder();
        finder.setAddresses(List.of("127.0.0.1:" + port));
        TcpDiscoverySpi discovery = new TcpDiscoverySpi();
        discovery.setIpFinder(finder);
        discovery.setLocalAddress("127.0.0.1");
        discovery.setLocalPort(port);
        discovery.setLocalPortRange(0);
        IgniteConfiguration config = new IgniteConfiguration()
                .setIgniteInstanceName(name)
                .setLocalHost("127.0.0.1")
                .setDiscoverySpi(discovery)
                .setPeerClassLoadingEnabled(false)
                .setMetricsLogFrequency(0)
                .setWorkDirectory(Path.of("target", "ignite-" + name + "-" + System.nanoTime()).toAbsolutePath().toString())
                .setDataStorageConfiguration(new DataStorageConfiguration().setDefaultDataRegionConfiguration(
                        new DataRegionConfiguration().setInitialSize(64L << 20).setMaxSize(256L << 20)))
                .setFailureHandler(new AbstractFailureHandler() {
                    @Override
                    protected boolean handle(Ignite ignite, FailureContext ctx) {
                        FAILURES.add(ctx.type() + ": " + ctx.error());
                        return false;
                    }
                });
        return Ignition.start(config);
    }
}
