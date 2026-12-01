package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.grpc.CallOptions;
import io.grpc.ConnectivityState;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.ServerServiceDefinition;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.ClientCalls;
import io.grpc.stub.ServerCalls;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/** Calls on a shared channel while another thread keeps sending it to idle with enterIdle(). Every call must still succeed. */
class GrpcIdleProbeTest {
    private Server server;
    private ManagedChannel channel;
    private final AtomicInteger handled = new AtomicInteger();
    private final AtomicInteger sent = new AtomicInteger();
    private final AtomicInteger wrong = new AtomicInteger();
    private final AtomicInteger errors = new AtomicInteger();
    private final AtomicInteger n = new AtomicInteger();
    private final Map<String, StackTraceElement[]> firstByType = new ConcurrentHashMap<>();

    @BeforeEach
    void setUp() throws Exception {
        String name = "idle" + System.nanoTime();
        ServerServiceDefinition svc = ServerServiceDefinition.builder("probe.Echo")
                .addMethod(GrpcInProcessProbeTest.ECHO, ServerCalls.asyncUnaryCall((req, obs) -> {
                    handled.incrementAndGet();
                    obs.onNext(req);
                    obs.onCompleted();
                })).build();
        server = InProcessServerBuilder.forName(name).addService(svc).build().start();
        channel = InProcessChannelBuilder.forName(name).build();
    }

    @AfterEach
    void tearDown() throws Exception {
        channel.shutdown().awaitTermination(30, TimeUnit.SECONDS);
        server.shutdown().awaitTermination(30, TimeUnit.SECONDS);
        firstByType.forEach((k, st) -> System.out.println("PROBE-EXC " + k + "\n  at " + String.join("\n  at ", java.util.Arrays.stream(st).limit(8).map(String::valueOf).toList())));
        System.out.println("PROBE sent=" + sent.get() + " handled=" + handled.get() + " errors=" + errors.get());
        assertEquals(0, errors.get(), "calls that threw");
        assertEquals(0, wrong.get(), "calls that got another caller's reply");
        assertEquals(sent.get(), handled.get(), "server handled vs client sent");
    }

    @AsyncTest(threads = 6, invocations = 100, detectAll = true, timeoutMs = 300_000)
    void callWhileIdling() {
        if (n.incrementAndGet() % 3 == 0) {
            channel.enterIdle();
        }
        String msg = Thread.currentThread().getName() + ":" + System.nanoTime();
        try {
            String r = ClientCalls.blockingUnaryCall(channel, GrpcInProcessProbeTest.ECHO, CallOptions.DEFAULT, msg);
            sent.incrementAndGet();
            if (!msg.equals(r)) wrong.incrementAndGet();
        } catch (Throwable e) {
            errors.incrementAndGet();
            firstByType.putIfAbsent(String.valueOf(e), e.getStackTrace());
        }
    }
}
