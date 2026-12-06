package com.example;

import org.apache.ignite.Ignite;
import org.apache.ignite.Ignition;
import org.apache.ignite.configuration.IgniteConfiguration;
import org.apache.ignite.spi.discovery.tcp.TcpDiscoverySpi;
import org.apache.ignite.spi.discovery.tcp.ipfinder.vm.TcpDiscoveryVmIpFinder;
import java.util.List;

/** One local in-JVM Ignite 2.x node, no persistence, no multicast. */
final class Node {
    /** Failure handler calls, so a critical failure is observed instead of halting the JVM. */
    static final java.util.List<String> FAILURES = new java.util.concurrent.CopyOnWriteArrayList<>();
    static Ignite start(String name) {
        IgniteConfiguration c = new IgniteConfiguration();
        c.setIgniteInstanceName(name);
        c.setPeerClassLoadingEnabled(false);
        c.setMetricsLogFrequency(0);
        TcpDiscoverySpi d = new TcpDiscoverySpi();
        TcpDiscoveryVmIpFinder f = new TcpDiscoveryVmIpFinder(); f.setAddresses(List.of("127.0.0.1:47500..47509")); d.setIpFinder(f);
        d.setLocalAddress("127.0.0.1");
        c.setDiscoverySpi(d);
        c.setFailureHandler(new org.apache.ignite.failure.AbstractFailureHandler() {
            @Override protected boolean handle(Ignite ignite, org.apache.ignite.failure.FailureContext ctx) { FAILURES.add(ctx.type() + ": " + ctx.error()); return false; }
        });
        return Ignition.start(c);
    }
}
