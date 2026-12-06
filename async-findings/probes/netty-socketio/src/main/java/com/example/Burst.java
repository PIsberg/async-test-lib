package com.example;

import io.socket.client.Socket;
import java.util.*;
import java.util.concurrent.*;

/**
 * The server sends {@code -Dburst} numbered events as soon as a client connects, from the connect listener: initial state,
 * history, a backlog. No concurrency in the application. -Dtransport=polling|websocket (unset: the client default)
 * -Dtrials=20 -Dburst=200
 */
public final class Burst {
    public static void main(String[] args) throws Exception {
        int trials = Integer.getInteger("trials", 20), burst = Integer.getInteger("burst", 200);
        String transport = System.getProperty("transport");
        try (var server = new Server(io -> io.addConnectListener(client -> {
            for (int i = 0; i < burst; i++) client.sendEvent("n", i);
        }))) {
            int complete = 0, notConnected = 0;
            long missing = 0;
            var example = new TreeSet<Integer>();
            for (int t = 0; t < trials; t++) {
                Set<Integer> got = ConcurrentHashMap.newKeySet();
                Socket socket;
                try {
                    // an event replayed from before CONNECT carries its name as an extra first argument, so take the last
                    socket = server.connect(s -> s.on("n", a -> got.add((Integer) a[a.length - 1])),
                            transport == null ? new String[0] : new String[] {transport});
                } catch (IllegalStateException e) {
                    notConnected++;
                    continue;
                }
                for (long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3); got.size() < burst && System.nanoTime() < end; ) Thread.sleep(20);
                Thread.sleep(100);
                missing += burst - got.size();
                if (got.size() == burst) complete++;
                else if (example.isEmpty()) {
                    for (int i = 0; i < burst; i++) if (!got.contains(i)) example.add(i);
                }
                socket.close();
            }
            System.out.println("RESULT " + (transport == null ? "client default (polling, then upgrade)" : transport + " only") + " burst=" + burst
                    + " trials=" + trials + ": complete=" + complete + " events missing=" + missing + " never connected=" + notConnected
                    + (example.isEmpty() ? "" : " first incomplete lacks " + example.stream().limit(8).toList()));
        }
        System.exit(0);
    }
}
