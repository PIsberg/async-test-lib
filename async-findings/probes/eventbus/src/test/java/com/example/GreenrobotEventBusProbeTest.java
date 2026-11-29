package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import org.greenrobot.eventbus.EventBus;
import org.greenrobot.eventbus.Subscribe;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/**
 * Invariants: a subscriber registered for the whole run receives every posted event exactly once, while other
 * subscribers register and unregister concurrently; the last sticky event posted is the one getStickyEvent returns.
 */
class GreenrobotEventBusProbeTest {
    public static final class Msg { final int id; Msg(int id) { this.id = id; } }
    public static final class Sticky { final int v; Sticky(int v) { this.v = v; } }

    public final class Permanent {
        @Subscribe public void on(Msg m) { received.computeIfAbsent(m.id, k -> new AtomicInteger()).incrementAndGet(); }
    }
    public static final class Transient {
        @Subscribe public void on(Msg m) { }
    }

    private EventBus bus;
    private final Map<Integer, AtomicInteger> received = new ConcurrentHashMap<>();
    private final AtomicInteger posted = new AtomicInteger();
    private final AtomicInteger errors = new AtomicInteger();

    @BeforeEach
    void setUp() {
        bus = EventBus.builder().logNoSubscriberMessages(false).sendNoSubscriberEvent(false).build();
        bus.register(new Permanent());
    }

    @AfterEach
    void tearDown() {
        int twice = (int) received.values().stream().filter(n -> n.get() > 1).count();
        bus.postSticky(new Sticky(-1));
        Sticky last = bus.getStickyEvent(Sticky.class);
        assertEquals(0, errors.get(), "calls that threw");
        assertEquals(posted.get(), received.size(), "events received by the permanent subscriber");
        assertEquals(0, twice, "events received twice");
        assertEquals(-1, last.v, "sticky event after the last postSticky");
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true, timeoutMs = 300_000)
    void postRegisterUnregister() {
        try {
            bus.post(new Msg(posted.incrementAndGet()));
            Transient t = new Transient();
            bus.register(t);
            bus.postSticky(new Sticky(ThreadLocalRandom.current().nextInt(100)));
            bus.unregister(t);
        } catch (RuntimeException e) {
            errors.incrementAndGet();
            e.printStackTrace();
        }
    }
}
