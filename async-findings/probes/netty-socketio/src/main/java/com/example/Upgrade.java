package com.example;

import io.socket.client.Socket;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/**
 * Numbered events sent to a client from an application thread while it moves from long polling to WebSocket (the client
 * default). {@code -Dtrials} connections, one after another; each must get 0..events-1, each once, in order.
 * -Dtrials=100 -Devents=2000 -Dpause=500 (microseconds between sends) -Dtransport=websocket (no upgrade: control)
 */
public final class Upgrade {
    public static void main(String[] args) throws Exception {
        int trials = Integer.getInteger("trials", 100), events = Integer.getInteger("events", 2000), pause = Integer.getInteger("pause", 500);
        String transport = System.getProperty("transport");
        var senders = Executors.newCachedThreadPool();
        try (var server = new Server(io -> io.addConnectListener(client -> senders.execute(() -> {
            for (int i = 0; i < events; i++) {
                client.sendEvent("n", i);
                // spun, not slept: Windows would round a sleep this short up to milliseconds
                for (long until = System.nanoTime() + pause * 1000L; System.nanoTime() < until; ) Thread.onSpinWait();
            }
            client.sendEvent("end", events);
        })))) {
            int exact = 0, withMissing = 0, withRepeat = 0, disordered = 0, noEnd = 0;
            long missing = 0, repeated = 0;
            String example = "";
            int notConnected = 0;
            var early = new LongAdder();
            for (int t = 0; t < trials; t++) {
                List<Integer> got = Collections.synchronizedList(new ArrayList<>());
                var end = new CountDownLatch(1);
                Socket socket;
                try {
                    socket = server.connect(s -> {
                    s.on("n", a -> {
                        // an event that arrived before the CONNECT packet is replayed with the event name as an extra first argument
                        if (a.length > 1) early.increment();
                        got.add((Integer) a[a.length - 1]);
                    });
                    s.on("end", a -> end.countDown());
                    }, transport == null ? new String[0] : new String[] {transport});
                } catch (IllegalStateException e) {
                    notConnected++;
                    continue;
                }
                if (!end.await(Integer.getInteger("wait", 10), TimeUnit.SECONDS)) noEnd++;
                Thread.sleep(200);
                socket.close();
                var copy = List.copyOf(got);
                var distinct = new HashSet<>(copy);
                int lost = events - distinct.size(), twice = copy.size() - distinct.size();
                boolean ordered = true;
                for (int i = 1; i < copy.size(); i++) ordered &= copy.get(i) > copy.get(i - 1);
                missing += lost;
                repeated += twice;
                if (lost > 0) {
                    withMissing++;
                    if (example.isEmpty()) {
                        var gone = new ArrayList<Integer>();
                        for (int i = 0; i < events && gone.size() < 8; i++) if (!distinct.contains(i)) gone.add(i);
                        example = " first missing in connection " + t + ": " + gone;
                    }
                }
                if (twice > 0) withRepeat++;
                if (!ordered) disordered++;
                if (ordered && copy.size() == events && lost == 0) exact++;
            }
            System.out.println("RESULT " + (transport == null ? "polling then upgrade" : transport + " only") + " trials=" + trials + " events=" + events
                    + " pause=" + pause + " us: exact=" + exact + " connections with loss=" + withMissing + " (events " + missing + ") with repeats=" + withRepeat
                    + " (events " + repeated + ") out of order=" + disordered + " no end marker=" + noEnd + " never connected=" + notConnected + " events handed over with the name as first argument=" + early + example);
        }
        System.exit(0);
    }
}
