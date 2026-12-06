package com.example;

import com.corundumstudio.socketio.protocol.*;
import java.util.List;
import se.deversity.asynctest.AsyncTest;

/** Control for the report on PollingLimitTest: every packet is created, written and read by one thread only. */
class OwnPacketTest {
    @AsyncTest(threads = 2, invocations = 5, detectAll = true)
    void ownPackets() {
        for (int i = 0; i < 200; i++) {
            var packet = new Packet(PacketType.MESSAGE, EngineIOVersion.V4);
            packet.setSubType(PacketType.EVENT);
            packet.setName("n");
            packet.setData(List.of(i));
            if (packet.getSubType() != PacketType.EVENT || packet.getName() == null || packet.getData() == null) {
                throw new AssertionError();
            }
        }
    }
}
