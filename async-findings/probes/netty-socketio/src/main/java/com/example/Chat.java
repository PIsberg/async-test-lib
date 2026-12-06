package com.example;

import io.socket.client.Ack;
import io.socket.client.Socket;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/**
 * Real clients over WebSocket, each in turn asking to join one shared room and later to leave it. Handlers run on the
 * server's own threads. After a join the server is asked whether the client is in the room; a client that is not gets a
 * broadcast to that room to show what it misses.
 * -Dclients=4 -Dseconds=60
 */
public final class Chat {
    public static void main(String[] args) throws Exception {
        int clients = Integer.getInteger("clients", 4), seconds = Integer.getInteger("seconds", 60);
        try (var server = new Server(io -> {
            io.addEventListener("join", String.class, (client, room, ack) -> {
                client.joinRoom(room);
                ack.sendAckData();
            });
            io.addEventListener("leave", String.class, (client, room, ack) -> {
                client.leaveRoom(room);
                ack.sendAckData();
            });
            io.addEventListener("check", String.class, (client, room, ack) -> {
                boolean member = io.getRoomOperations(room).getClients().stream().anyMatch(c -> c.getSessionId().equals(client.getSessionId()));
                ack.sendAckData(member, client.getAllRooms().contains(room));
            });
            io.addEventListener("say", String.class, (client, text, ack) -> {
                io.getRoomOperations("lobby").sendEvent("said", text);
                ack.sendAckData();
            });
        })) {
            var stop = new AtomicBoolean();
            var joins = new LongAdder();
            var lost = new LongAdder();
            var missed = new LongAdder();
            var listed = new LongAdder();
            var control = new LongAdder();
            var heardControl = new LongAdder();
            var workers = new ArrayList<Thread>();
            for (int i = 0; i < clients; i++) {
                var heard = new LinkedBlockingQueue<String>();
                Socket socket = server.connect(s -> s.on("said", a -> heard.add(String.valueOf(a[0]))), "websocket");
                String me = "client" + i;
                var worker = new Thread(() -> {
                    try {
                        for (int n = 0; !stop.get(); n++) {
                            call(socket, "join", "lobby");
                            joins.increment();
                            Object[] answer = call(socket, "check", "lobby");
                            boolean member = (boolean) answer[0];
                            if (!member) {
                                lost.increment();
                                if ((boolean) answer[1]) listed.increment();
                            }
                            // a client outside the room is shown what it misses; every 500th member is the control
                            if (!member || n % 500 == 0) {
                                String text = me + "-" + n;
                                call(socket, "say", text);
                                boolean got = false;
                                for (String s; !got && (s = heard.poll(500, TimeUnit.MILLISECONDS)) != null; ) got = s.equals(text);
                                if (!member && !got) missed.increment();
                                if (member) {
                                    control.increment();
                                    if (got) heardControl.increment();
                                }
                            }
                            heard.clear();
                            call(socket, "leave", "lobby");
                        }
                    } catch (Exception e) {
                        System.out.println("RESULT worker failed " + e);
                    }
                });
                workers.add(worker);
                worker.start();
            }
            Thread.sleep(seconds * 1000L);
            stop.set(true);
            for (Thread w : workers) w.join(20_000);
            System.out.println("RESULT clients=" + clients + " joins=" + joins + " acknowledged but not in the room=" + lost
                    + " (client.getAllRooms() still lists it=" + listed + ") then missed a broadcast to the room=" + missed + " (control, members that heard their broadcast=" + heardControl + "/" + control + ")");
        }
        System.exit(0);
    }

    public static Object[] call(Socket socket, String event, String argument) throws Exception {
        var answer = new CompletableFuture<Object[]>();
        socket.emit(event, new Object[] {argument}, (Ack) answer::complete);
        return answer.get(10, TimeUnit.SECONDS);
    }
}
