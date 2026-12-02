package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.grpc.CallOptions;
import io.grpc.ManagedChannel;
import io.grpc.MethodDescriptor;
import io.grpc.Server;
import io.grpc.ServerServiceDefinition;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.ClientCalls;
import io.grpc.stub.ServerCalls;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/** A shared in-process channel: every blocking unary call gets its own echo, and the server sees each call once. */
class GrpcInProcessProbeTest {
    static final MethodDescriptor.Marshaller<String> STR = new MethodDescriptor.Marshaller<>() {
        public InputStream stream(String v) { return new ByteArrayInputStream(v.getBytes(StandardCharsets.UTF_8)); }
        public String parse(InputStream in) {
            try { return new String(in.readAllBytes(), StandardCharsets.UTF_8); } catch (Exception e) { throw new RuntimeException(e); }
        }
    };
    static final MethodDescriptor<String, String> ECHO = MethodDescriptor.<String, String>newBuilder()
            .setType(MethodDescriptor.MethodType.UNARY).setFullMethodName("probe.Echo/Echo")
            .setRequestMarshaller(STR).setResponseMarshaller(STR).build();

    private Server server;
    private ManagedChannel channel;
    private final AtomicInteger handled = new AtomicInteger();
    private final AtomicInteger sent = new AtomicInteger();
    private final AtomicInteger wrong = new AtomicInteger();
    private final AtomicInteger errors = new AtomicInteger();
    private final Map<String, StackTraceElement[]> firstByType = new ConcurrentHashMap<>();

    @BeforeEach
    void setUp() throws Exception {
        String name = "probe" + System.nanoTime();
        ServerServiceDefinition svc = ServerServiceDefinition.builder("probe.Echo")
                .addMethod(ECHO, ServerCalls.asyncUnaryCall((req, obs) -> {
                    handled.incrementAndGet();
                    obs.onNext(req);
                    obs.onCompleted();
                })).build();
        server = InProcessServerBuilder.forName(name).addService(svc).build().start();
        channel = InProcessChannelBuilder.forName(name).build();
    }

    @AfterEach
    void tearDown() throws Exception {
        channel.shutdown();
        boolean chanDown = channel.awaitTermination(30, TimeUnit.SECONDS);
        server.shutdown();
        boolean srvDown = server.awaitTermination(30, TimeUnit.SECONDS);
        firstByType.forEach((k, st) -> System.out.println("PROBE-EXC " + k + "\n  at " + String.join("\n  at ", java.util.Arrays.stream(st).limit(8).map(String::valueOf).toList())));
        assertEquals(0, errors.get(), "calls that threw");
        assertEquals(0, wrong.get(), "calls that got another caller's reply");
        assertEquals(sent.get(), handled.get(), "server handled vs client sent");
        assertTrue(chanDown, "channel terminated");
        assertTrue(srvDown, "server terminated");
    }

    @AsyncTest(threads = 6, invocations = 100, detectAll = true, timeoutMs = 300_000)
    void call() {
        String msg = Thread.currentThread().getName() + ":" + System.nanoTime();
        try {
            String r = ClientCalls.blockingUnaryCall(channel, ECHO, CallOptions.DEFAULT, msg);
            sent.incrementAndGet();
            if (!msg.equals(r)) wrong.incrementAndGet();
        } catch (Throwable e) {
            errors.incrementAndGet();
            firstByType.putIfAbsent(String.valueOf(e), e.getStackTrace());
        }
    }
}
