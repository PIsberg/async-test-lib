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

/** The same work with no assertion, to see what the library says on its own. */
class RoomsSilentTest {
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
                // counted only: whatever the run reports has to come from the library
            }
            namespace.leave("lobby", me);
        }
    }

    @AfterAll
    static void report() {
        System.out.println("ROOMS RoomsSilentTest joins lost=" + lost);
    }
}
