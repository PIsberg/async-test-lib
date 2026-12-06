package com.example;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import org.eclipse.californium.core.CoapResource;
import org.eclipse.californium.core.CoapServer;
import org.eclipse.californium.core.config.CoapConfig;
import org.eclipse.californium.core.network.CoapEndpoint;
import org.eclipse.californium.elements.config.Configuration;
import org.eclipse.californium.elements.config.UdpConfig;

/** A server on a free loopback port with default settings, and the base URI to reach it. */
public final class Coap {
    static {
        CoapConfig.register();
        UdpConfig.register();
        Configuration.setStandard(Configuration.createStandardWithoutFile());
    }

    public final CoapServer server;
    public final String base;

    public Coap(CoapResource... resources) {
        var config = Configuration.getStandard();
        server = new CoapServer(config);
        var endpoint = CoapEndpoint.builder().setConfiguration(config)
                .setInetSocketAddress(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0)).build();
        server.addEndpoint(endpoint);
        server.add(resources);
        server.start();
        base = "coap://127.0.0.1:" + endpoint.getAddress().getPort() + "/";
    }

    public static CoapEndpoint clientEndpoint() {
        var endpoint = CoapEndpoint.builder().setConfiguration(Configuration.getStandard())
                .setInetSocketAddress(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0)).build();
        try {
            endpoint.start();
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        return endpoint;
    }
}
