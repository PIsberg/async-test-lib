package com.example.regressions.milo;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;

import java.net.ServerSocket;
import java.security.KeyPair;
import java.security.cert.X509Certificate;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.sdk.core.AccessLevel;
import org.eclipse.milo.opcua.sdk.server.*;
import org.eclipse.milo.opcua.sdk.server.identity.AnonymousIdentityValidator;
import org.eclipse.milo.opcua.sdk.server.items.DataItem;
import org.eclipse.milo.opcua.sdk.server.items.MonitoredItem;
import org.eclipse.milo.opcua.sdk.server.model.objects.BaseEventTypeNode;
import org.eclipse.milo.opcua.sdk.server.nodes.UaVariableNode;
import org.eclipse.milo.opcua.sdk.server.util.SubscriptionModel;
import org.eclipse.milo.opcua.stack.core.NodeIds;
import org.eclipse.milo.opcua.stack.core.security.*;
import org.eclipse.milo.opcua.stack.core.transport.TransportProfile;
import org.eclipse.milo.opcua.stack.core.types.builtin.*;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MessageSecurityMode;
import org.eclipse.milo.opcua.stack.core.types.structured.EndpointDescription;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateBuilder;
import org.eclipse.milo.opcua.stack.core.util.SelfSignedCertificateGenerator;
import org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerTransport;
import org.eclipse.milo.opcua.stack.transport.server.tcp.OpcTcpServerTransportConfig;

/**
 * A Milo server on loopback with security None, as in the probe of async-findings report 91, and
 * clients for it that connect through another port, such as a {@code LoopbackLink}.
 */
final class Opc implements AutoCloseable {
    private static final String URI = "urn:example:probe";
    public final OpcUaServer server;
    public final Namespace namespace;
    public final String url;
    public final int port;
    private final List<OpcUaClient> clients = new ArrayList<>();

    public static final class Namespace extends ManagedNamespaceWithLifecycle {
        private final SubscriptionModel model;

        Namespace(OpcUaServer server) {
            super(server, "urn:example:ns");
            model = new SubscriptionModel(server, this);
            getLifecycleManager().addLifecycle(model);
        }

        public UaVariableNode variable(String name, Variant initial) {
            var node = new UaVariableNode.UaVariableNodeBuilder(getNodeContext())
                    .setNodeId(new NodeId(getNamespaceIndex(), name))
                    .setBrowseName(new QualifiedName(getNamespaceIndex(), name))
                    .setDisplayName(LocalizedText.english(name))
                    .setDataType(NodeIds.BaseDataType)
                    .setTypeDefinition(NodeIds.BaseDataVariableType)
                    .setAccessLevel(AccessLevel.toValue(AccessLevel.READ_WRITE))
                    .setUserAccessLevel(AccessLevel.toValue(AccessLevel.READ_WRITE))
                    .build();
            node.setValue(new DataValue(initial));
            getNodeManager().addNode(node);
            return node;
        }

        @Override
        public void onDataItemsCreated(List<DataItem> items) {
            model.onDataItemsCreated(items);
        }

        @Override
        public void onDataItemsModified(List<DataItem> items) {
            model.onDataItemsModified(items);
        }

        @Override
        public void onDataItemsDeleted(List<DataItem> items) {
            model.onDataItemsDeleted(items);
        }

        @Override
        public void onMonitoringModeChanged(List<MonitoredItem> items) {
            model.onMonitoringModeChanged(items);
        }
    }

    /** A started server, before it is assigned to the fields. */
    private record Started(OpcUaServer server, Namespace namespace, String url, int port) { }

    /**
     * Starts the server on a free loopback port. The port is found by binding and releasing it,
     * so another process can take it before the server binds; a start that fails is retried on a
     * new port, twice.
     */
    public Opc() throws Exception {
        Started started = null;
        Exception failed = null;
        for (int tries = 0; tries < 3 && started == null; tries++) {
            int candidate;
            try (var s = new ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress())) {
                candidate = s.getLocalPort();
            }
            try {
                started = start(candidate);
            } catch (Exception e) {
                failed = e;
            }
        }
        if (started == null) {
            throw failed;
        }
        server = started.server();
        namespace = started.namespace();
        url = started.url();
        port = started.port();
    }

    private static Started start(int port) throws Exception {
        KeyPair keys = SelfSignedCertificateGenerator.generateRsaKeyPair(2048);
        X509Certificate certificate = new SelfSignedCertificateBuilder(keys).setCommonName("probe").setApplicationUri(URI).build();
        var quarantine = new MemoryCertificateQuarantine();
        var trust = new MemoryTrustListManager();
        var factory = new RsaSha256CertificateFactory() {
            @Override
            protected KeyPair createRsaSha256KeyPair() {
                return keys;
            }

            @Override
            protected X509Certificate[] createRsaSha256CertificateChain(KeyPair keyPair) {
                return new X509Certificate[] {certificate};
            }
        };
        var group = DefaultApplicationGroup.createAndInitialize(trust, new MemoryCertificateStore(), factory,
                new DefaultServerCertificateValidator(trust, quarantine));
        var endpoint = EndpointConfig.newBuilder().setBindAddress("127.0.0.1").setHostname("127.0.0.1").setPath("/probe")
                .setCertificate(certificate).addTokenPolicies(OpcUaServerConfig.USER_TOKEN_POLICY_ANONYMOUS)
                .setSecurityPolicy(SecurityPolicy.None).setSecurityMode(MessageSecurityMode.None)
                .setTransportProfile(TransportProfile.TCP_UASC_UABINARY).setBindPort(port).build();
        var config = OpcUaServerConfig.builder().setApplicationUri(URI).setApplicationName(LocalizedText.english("probe"))
                .setProductUri("urn:example:probe:product").setEndpoints(Set.of(endpoint))
                .setCertificateManager(new DefaultCertificateManager(quarantine, group))
                .setIdentityValidator(AnonymousIdentityValidator.INSTANCE).build();
        var server = new OpcUaServer(config, profile -> new OpcTcpServerTransport(OpcTcpServerTransportConfig.newBuilder().build()));
        var namespace = new Namespace(server);
        try {
            namespace.startup();
            server.startup().get(30, TimeUnit.SECONDS);
        } catch (Exception e) {
            try {
                namespace.shutdown();
                server.shutdown().get(5, TimeUnit.SECONDS);
            } catch (Exception ignored) {
                // it never fully started
            }
            throw e;
        }
        return new Started(server, namespace, endpoint.getEndpointUrl(), port);
    }

    /** A connected client; through {@code viaPort} when that is not the server port, as through a proxy. */
    public OpcUaClient client(int viaPort) throws Exception {
        var client = OpcUaClient.create(url, endpoints -> endpoints.stream().findFirst().map(e -> viaPort == port ? e
                        : new EndpointDescription(e.getEndpointUrl().replace(":" + port + "/", ":" + viaPort + "/"), e.getServer(),
                                e.getServerCertificate(), e.getSecurityMode(), e.getSecurityPolicyUri(), e.getUserIdentityTokens(),
                                e.getTransportProfileUri(), e.getSecurityLevel())),
                transport -> {
                }, c -> c.setApplicationName(LocalizedText.english("probe client")).setApplicationUri("urn:example:client").setRequestTimeout(uint(10_000)));
        try {
            client.connect();
        } catch (Exception e) {
            try {
                client.disconnect();
            } catch (Exception ignored) {
                // it never connected
            }
            throw e;
        }
        clients.add(client);
        return client;
    }

    /** Fires one event from the server object with the given message. */
    public void fire(String message) {
        try {
            UUID id = UUID.randomUUID();
            BaseEventTypeNode event = server.getEventFactory().createEvent(new NodeId(1, id), NodeIds.BaseEventType);
            event.setBrowseName(new QualifiedName(1, "probe"));
            event.setDisplayName(LocalizedText.english("probe"));
            event.setEventId(ByteString.of(id.toString().getBytes()));
            event.setEventType(NodeIds.BaseEventType);
            event.setSourceNode(NodeIds.Server);
            event.setSourceName("Server");
            event.setTime(DateTime.now());
            event.setReceiveTime(DateTime.NULL_VALUE);
            event.setMessage(LocalizedText.english(message));
            event.setSeverity(org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ushort(500));
            server.getEventNotifier().fire(event);
            event.delete();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public void close() {
        for (var c : clients) {
            try {
                c.disconnectAsync().get(5, TimeUnit.SECONDS);
            } catch (Exception ignored) {
            }
        }
        try {
            namespace.shutdown();
            server.shutdown().get(5, TimeUnit.SECONDS);
        } catch (Exception ignored) {
        }
    }
}
