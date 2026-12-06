package com.example;

import static org.junit.jupiter.api.Assertions.*;

import com.corundumstudio.socketio.Configuration;
import com.corundumstudio.socketio.namespace.Namespace;
import com.corundumstudio.socketio.protocol.*;
import io.netty.buffer.ByteBufAllocator;
import io.netty.util.CharsetUtil;
import java.util.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.*;
import se.deversity.asynctest.AsyncTest;

/** Four clients join and leave one room; each asserts its own membership. Fails on 2.0.14. */
class RoomsTest {
    static final Namespace namespace = new Namespace("", new Configuration());
    static final AtomicInteger lost = new AtomicInteger();

    @AsyncTest(threads = 4, invocations = 200, detectAll = true, timeoutMs = 120_000)
    void joinAndLeaveOneRoom() {
        UUID me = UUID.randomUUID();
        namespace.addClient(Rooms.client(me));
        for (int i = 0; i < 200; i++) {
            namespace.join("lobby", me);
            if (!Rooms.member(namespace, "lobby", me)) {
                lost.incrementAndGet();
                fail("joined, and not in the room");
            }
            namespace.leave("lobby", me);
        }
    }

    @AfterAll
    static void report() {
        System.out.println("ROOMS RoomsTest joins lost=" + lost);
    }
}
