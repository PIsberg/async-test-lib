package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.jgroups.JChannel;
import org.jgroups.Message;
import org.jgroups.ObjectMessage;
import org.jgroups.protocols.*;
import org.jgroups.protocols.pbcast.*;
import org.jgroups.stack.Protocol;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/** Two in-JVM channels on SHARED_LOOPBACK: 6 threads multicast through one; the other must see every message exactly once. */
class JGroupsLoopbackProbeTest {
    JChannel a, b;
    final Set<String> seen = ConcurrentHashMap.newKeySet();
    final AtomicInteger received = new AtomicInteger();
    final AtomicInteger dup = new AtomicInteger();
    final AtomicInteger bodies = new AtomicInteger();
    final AtomicInteger errors = new AtomicInteger();

    static JChannel channel(String name) throws Exception {
        return new JChannel(new Protocol[] { new SHARED_LOOPBACK(), new SHARED_LOOPBACK_PING(), new MERGE3(), new FD_ALL3(),
                new VERIFY_SUSPECT(), new NAKACK2(), new UNICAST3(), new STABLE(), new GMS()}).name(name);
    }

    @BeforeEach
    void setUp() throws Exception {
        a = channel("A");
        b = channel("B");
        b.setReceiver(new org.jgroups.Receiver() {
            @Override public void receive(Message m) {
                received.incrementAndGet();
                if (!seen.add(m.getObject())) dup.incrementAndGet();
            }
        });
        a.connect("probe");
        b.connect("probe");
        for (int i = 0; i < 100 && b.getView().size() < 2; i++) Thread.sleep(50);
    }

    @AfterEach
    void check() throws Exception {
        int n = bodies.get();
        for (int i = 0; i < 100 && received.get() < n; i++) Thread.sleep(50);
        int view = b.getView().size();
        b.close(); a.close();
        System.out.println("PROBE bodies=" + n + " received=" + received + " dup=" + dup + " errors=" + errors + " view=" + view);
        assertEquals(0, errors.get(), "send threw");
        assertEquals(0, dup.get(), "a message was delivered twice");
        assertEquals(n, received.get(), "messages delivered to the second member");
    }

    @AsyncTest(threads = 6, invocations = 50, detectAll = true, timeoutMs = 300_000)
    void body() {
        int n = bodies.incrementAndGet();
        try {
            a.send(new ObjectMessage(null, "m" + n));
        } catch (Throwable e) {
            errors.incrementAndGet();
            if (errors.get() < 3) System.out.println("PROBE error " + e);
        }
    }
}
