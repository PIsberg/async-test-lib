package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import reactor.core.Disposable;
import reactor.core.publisher.Sinks;
import se.deversity.asynctest.AsyncTest;

class ReactorMulticastEmitProbeTest {
    private Sinks.Many<Long> sink;
    private Disposable subscription;
    private final AtomicLong received = new AtomicLong();
    private final AtomicInteger emitted = new AtomicInteger();

    @BeforeEach
    void setUp() {
        sink = Sinks.many().multicast().onBackpressureBuffer(1 << 16, false);
        subscription = sink.asFlux().subscribe(v -> received.incrementAndGet());
    }

    @AfterEach
    void tearDown() {
        sink.tryEmitComplete();
        subscription.dispose();
        assertEquals(emitted.get(), received.get(), "an emitted item never reached the subscriber");
    }

    @AsyncTest(threads = 6, invocations = 200, detectAll = true)
    void concurrentEmitNextDeliversEveryItem() {
        long n = emitted.incrementAndGet();
        sink.emitNext(n, Sinks.EmitFailureHandler.busyLooping(Duration.ofSeconds(5)));
    }
}
