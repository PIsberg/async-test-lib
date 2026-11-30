package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.esotericsoftware.kryo.Kryo;
import com.esotericsoftware.kryo.io.Input;
import com.esotericsoftware.kryo.io.Output;
import com.esotericsoftware.kryo.util.Pool;
import java.util.ArrayList;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/**
 * Invariants for Kryo's thread-safe Pool (max 4): no Kryo instance obtained by two threads at once; the pool
 * never holds more than 4 free; round trips through pooled instances are correct.
 */
class KryoPoolProbeTest {
    public static class Msg { public String name; public int n; public ArrayList<String> tags = new ArrayList<>(); }

    private Pool<Kryo> pool;
    private final Set<Kryo> inUse = ConcurrentHashMap.newKeySet();
    private final AtomicInteger doubleObtains = new AtomicInteger();
    private final AtomicInteger wrong = new AtomicInteger();
    private final AtomicInteger errors = new AtomicInteger();
    private final AtomicInteger maxFree = new AtomicInteger();

    @BeforeEach
    void setUp() {
        pool = new Pool<>(true, false, 4) {
            @Override protected Kryo create() {
                Kryo k = new Kryo();
                k.register(Msg.class);
                k.register(ArrayList.class);
                return k;
            }
        };
    }

    @AfterEach
    void tearDown() {
        assertEquals(0, errors.get(), "calls that threw");
        assertEquals(0, doubleObtains.get(), "a Kryo obtained by two threads at once");
        assertEquals(0, wrong.get(), "round trips that changed the message");
        assertTrue(maxFree.get() <= 4, "free instances in a pool of max 4: " + maxFree.get());
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true, timeoutMs = 300_000)
    void obtainUseFree() {
        Kryo k = pool.obtain();
        try {
            if (!inUse.add(k)) doubleObtains.incrementAndGet();
            int i = ThreadLocalRandom.current().nextInt(1 << 20);
            Msg m = new Msg();
            m.name = "v" + i;
            m.n = i;
            m.tags.add(m.name);
            Output out = new Output(256, -1);
            k.writeObject(out, m);
            Msg back = k.readObject(new Input(out.toBytes()), Msg.class);
            if (!m.name.equals(back.name) || m.n != back.n || !m.tags.equals(back.tags)) wrong.incrementAndGet();
        } catch (Throwable t) {
            errors.incrementAndGet();
            t.printStackTrace();
        } finally {
            inUse.remove(k);
            pool.free(k);
            maxFree.accumulateAndGet(pool.getFree(), Math::max);
        }
    }
}
