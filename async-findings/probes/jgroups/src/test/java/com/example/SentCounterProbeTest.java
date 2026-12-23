package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.concurrent.atomic.LongAdder;
import org.jgroups.JChannel;
import org.jgroups.ObjectMessage;
import org.jgroups.protocols.FD_ALL3;
import org.jgroups.protocols.MERGE3;
import org.jgroups.protocols.SHARED_LOOPBACK;
import org.jgroups.protocols.SHARED_LOOPBACK_PING;
import org.jgroups.protocols.UNICAST3;
import org.jgroups.protocols.VERIFY_SUSPECT;
import org.jgroups.protocols.pbcast.GMS;
import org.jgroups.protocols.pbcast.NAKACK2;
import org.jgroups.protocols.pbcast.STABLE;
import org.jgroups.stack.Protocol;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/** Upstream reproducer: NAKACK2's num_messages_sent equals the number of multicasts sent from several threads. */
class SentCounterProbeTest {
    static JChannel channel;
    static NAKACK2 nakack;
    static final LongAdder sent = new LongAdder();

    @BeforeAll
    static void connect() throws Exception {
        channel = new JChannel(new Protocol[] {new SHARED_LOOPBACK(), new SHARED_LOOPBACK_PING(), new MERGE3(), new FD_ALL3(),
                new VERIFY_SUSPECT(), new NAKACK2(), new UNICAST3(), new STABLE(), new GMS()}).name("A");
        channel.connect("sentcounterprobe");
        nakack = channel.getProtocolStack().findProtocol(NAKACK2.class);
    }

    @AsyncTest(threads = 8, invocations = 200, timeoutMs = 300_000, useVirtualThreads = false)
    void multicast() throws Exception {
        for (int i = 0; i < 25; i++) {
            channel.send(new ObjectMessage(null, "x"));
            sent.increment();
        }
    }

    @AfterAll
    static void verify() {
        int counted = nakack.getNumMessagesSent();
        channel.close();
        System.out.println("RESULT multicasts sent=" + sent.sum() + " num_messages_sent=" + counted + " lost=" + (sent.sum() - counted));
        assertEquals(sent.sum(), counted, "NAKACK2.getNumMessagesSent() after every send returned");
    }
}
