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

/** Each thread encodes its own queue of 200 packets as long-polling responses, with no assertion about the loss. */
class PollingLimitTest {
    static final AtomicInteger discarded = new AtomicInteger();

    @AsyncTest(threads = 2, invocations = 5, detectAll = true)
    void encodeABacklog() throws Exception {
        var encoder = new PacketEncoder(new Configuration(), new com.corundumstudio.socketio.protocol.JacksonJsonSupport());
        Queue<Packet> queue = new ArrayDeque<>();
        for (int i = 0; i < 200; i++) {
            var packet = new Packet(PacketType.MESSAGE, EngineIOVersion.V4);
            packet.setSubType(PacketType.EVENT);
            packet.setName("n");
            packet.setData(List.of(i));
            queue.add(packet);
        }
        int written = 0;
        while (!queue.isEmpty()) {
            var buffer = ByteBufAllocator.DEFAULT.buffer();
            encoder.encodePackets(queue, buffer, ByteBufAllocator.DEFAULT, 50);
            String body = buffer.toString(CharsetUtil.UTF_8);
            if (!body.isEmpty()) written += body.split(String.valueOf((char) 0x1e)).length;
            buffer.release();
        }
        discarded.addAndGet(200 - written);
    }

    @AfterAll
    static void report() {
        System.out.println("POLLING discarded=" + discarded);
    }
}
