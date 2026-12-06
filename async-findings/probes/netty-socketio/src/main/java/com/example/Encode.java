package com.example;

import com.corundumstudio.socketio.Configuration;
import com.corundumstudio.socketio.protocol.*;
import io.netty.buffer.ByteBufAllocator;
import io.netty.util.CharsetUtil;
import java.util.*;

/** One thread, no network: {@code queued} packets are queued and encoded the way a long-polling response is. */
public final class Encode {
    public static void main(String[] args) throws Exception {
        var configuration = new Configuration();
        var encoder = new PacketEncoder(configuration, new JacksonJsonSupport());
        String separator = String.valueOf((char) 0x1e);
        for (int queued : new int[] {50, 51, 101, 200}) {
            Queue<Packet> queue = new ArrayDeque<>();
            for (int i = 0; i < queued; i++) {
                var packet = new Packet(PacketType.MESSAGE, EngineIOVersion.V4);
                packet.setSubType(PacketType.EVENT);
                packet.setName("n");
                packet.setData(List.of(i));
                queue.add(packet);
            }
            int written = 0, responses = 0;
            while (!queue.isEmpty()) {
                var buffer = ByteBufAllocator.DEFAULT.buffer();
                encoder.encodePackets(queue, buffer, ByteBufAllocator.DEFAULT, 50);
                String body = buffer.toString(CharsetUtil.UTF_8);
                if (!body.isEmpty()) written += body.split(separator).length;
                responses++;
                buffer.release();
            }
            System.out.println("RESULT queued=" + queued + " written=" + written + " in " + responses + " responses, discarded=" + (queued - written));
        }
    }
}
