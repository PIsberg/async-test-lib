package com.example;

import com.corundumstudio.socketio.Configuration;
import com.corundumstudio.socketio.SocketIOClient;
import com.corundumstudio.socketio.namespace.Namespace;
import java.lang.reflect.Proxy;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/**
 * {@code -Dthreads} clients each join and leave one shared room over and over, each only ever touching its own
 * membership. After every join the client must be a member until it leaves itself.
 * -Dthreads=4 -Dseconds=20 -Drooms=1
 */
public final class Rooms {
    public static SocketIOClient client(UUID id) {
        return (SocketIOClient) Proxy.newProxyInstance(Rooms.class.getClassLoader(), new Class<?>[] {SocketIOClient.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getSessionId" -> id;
                    case "hashCode" -> id.hashCode();
                    case "equals" -> p == a[0];
                    default -> null;
                });
    }

    public static void main(String[] args) throws Exception {
        int threads = Integer.getInteger("threads", 4), seconds = Integer.getInteger("seconds", 20), rooms = Integer.getInteger("rooms", 1);
        Namespace namespace = new Namespace("", new Configuration());
        var stop = new AtomicBoolean();
        var joins = new LongAdder();
        var lost = new LongAdder();
        var ghost = new LongAdder();
        var stuck = new LongAdder();
        var disagree = new LongAdder();
        var workers = new ArrayList<Thread>();
        for (int t = 0; t < threads; t++) {
            UUID id = UUID.randomUUID();
            namespace.addClient(client(id));
            var worker = new Thread(() -> {
                while (!stop.get()) {
                    String room = "room" + ThreadLocalRandom.current().nextInt(rooms);
                    namespace.join(room, id);
                    joins.increment();
                    // nobody else removes this client, so it has to be there
                    if (!member(namespace, room, id)) {
                        lost.increment();
                        if (stuck.sum() < 1000) {
                            try {
                                Thread.sleep(5);
                            } catch (InterruptedException ignored) {
                            }
                            if (!member(namespace, room, id)) stuck.increment();
                            if (namespace.getRooms(namespace.getClient(id)).contains(room)) disagree.increment();
                        }
                    }
                    namespace.leave(room, id);
                    if (member(namespace, room, id)) ghost.increment();
                }
            });
            workers.add(worker);
            worker.start();
        }
        Thread.sleep(seconds * 1000L);
        stop.set(true);
        for (Thread w : workers) w.join();
        System.out.println("RESULT threads=" + threads + " rooms=" + rooms + " joins=" + joins + " not a member right after joining=" + lost
                + " (of those re-checked: still not a member 5 ms later=" + stuck + ", client's own room list says it is=" + disagree + ")" + " still a member after leaving=" + ghost + " rooms left over=" + namespace.getRooms().size());
        System.exit(0);
    }

    public static boolean member(Namespace namespace, String room, UUID id) {
        for (SocketIOClient c : namespace.getRoomClients(room)) {
            if (c.getSessionId().equals(id)) return true;
        }
        return false;
    }
}
