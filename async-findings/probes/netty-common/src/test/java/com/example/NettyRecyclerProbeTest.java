package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.netty.util.Recycler;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import se.deversity.asynctest.AsyncTest;

/**
 * Invariant: Recycler never hands one object to two holders at once, also when objects are recycled
 * from a thread other than the one that got them (Netty supports cross-thread recycling).
 */
class NettyRecyclerProbeTest {
    static final class Obj {
        final Recycler.Handle<Obj> handle;
        Obj(Recycler.Handle<Obj> h) { handle = h; }
    }

    private static final Recycler<Obj> RECYCLER = new Recycler<>() {
        @Override protected Obj newObject(Handle<Obj> handle) { return new Obj(handle); }
    };

    private final Set<Obj> held = ConcurrentHashMap.newKeySet();
    private final ConcurrentLinkedQueue<Obj> handOff = new ConcurrentLinkedQueue<>();
    private final AtomicInteger doubleHolds = new AtomicInteger();
    private final AtomicInteger errors = new AtomicInteger();

    private void release(Obj o) {
        held.remove(o);
        o.handle.recycle(o);
    }

    @AfterEach
    void tearDown() {
        Obj o;
        while ((o = handOff.poll()) != null) release(o);
        assertEquals(0, errors.get(), "calls that threw");
        assertEquals(0, doubleHolds.get(), "an object handed to two holders at once");
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true, timeoutMs = 300_000)
    void getAndRecycle() {
        try {
            for (int i = 0; i < 4; i++) {
                Obj o = RECYCLER.get();
                if (!held.add(o)) doubleHolds.incrementAndGet();
                if (ThreadLocalRandom.current().nextBoolean()) {
                    release(o);                 // same-thread recycle
                } else {
                    handOff.add(o);             // someone else recycles it
                }
                Obj other = handOff.poll();
                if (other != null) release(other);
            }
        } catch (Throwable t) {
            errors.incrementAndGet();
            t.printStackTrace();
        }
    }
}
