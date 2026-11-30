package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.lmax.disruptor.BlockingWaitStrategy;
import com.lmax.disruptor.EventFactory;
import com.lmax.disruptor.RingBuffer;
import com.lmax.disruptor.dsl.Disruptor;
import com.lmax.disruptor.dsl.ProducerType;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

class DisruptorMultiProducerProbeTest {
    static final class Slot {
        long value;
    }

    private Disruptor<Slot> disruptor;
    private RingBuffer<Slot> ring;
    private final Set<Long> seen = ConcurrentHashMap.newKeySet();
    private final AtomicInteger duplicates = new AtomicInteger();
    private final AtomicInteger published = new AtomicInteger();

    @BeforeEach
    void setUp() {
        disruptor = new Disruptor<>((EventFactory<Slot>) Slot::new, 1024,
                r -> {
                    Thread t = new Thread(r);
                    t.setDaemon(true);
                    return t;
                },
                ProducerType.MULTI, new BlockingWaitStrategy());
        disruptor.handleEventsWith((event, sequence, endOfBatch) -> {
            if (!seen.add(event.value)) {
                duplicates.incrementAndGet();
            }
        });
        disruptor.start();
        ring = disruptor.getRingBuffer();
    }

    @AfterEach
    void tearDown() {
        disruptor.shutdown();
        assertEquals(0, duplicates.get(), "a published event was delivered twice");
        assertEquals(published.get(), seen.size(), "a published event was never delivered");
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true)
    void everyPublishedEventIsDeliveredOnce() {
        long seq = ring.next();
        try {
            ring.get(seq).value = seq;
        } finally {
            ring.publish(seq);
        }
        published.incrementAndGet();
    }
}
