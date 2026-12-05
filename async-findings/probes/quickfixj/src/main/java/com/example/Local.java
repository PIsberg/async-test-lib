package com.example;

import java.util.concurrent.atomic.AtomicBoolean;
import quickfix.Session;

/**
 * No network. Sender threads call send() while another thread calls reset() once. After all of them have returned, every
 * sequence number below the next one must hold the message with that number. -Dstore= -Dsenders=4 -Drounds=2000
 * -Dafter=true makes the reset wait until the senders have stopped (the control).
 */
public final class Local {
    public static void main(String[] args) throws Exception {
        String store = System.getProperty("store", "file");
        int senders = Integer.getInteger("senders", 4), rounds = Integer.getInteger("rounds", 2000);
        boolean after = Boolean.getBoolean("after");
        Session session = Sessions.create(store);
        int bad = 0;
        String example = null;
        for (int round = 0; round < rounds; round++) {
            session.reset();
            var stop = new AtomicBoolean();
            var threads = new Thread[senders];
            for (int t = 0; t < senders; t++) {
                String me = "o" + round + "-" + t + "-";
                threads[t] = Thread.ofPlatform().start(() -> {
                    for (int n = 0; !stop.get() && n < 200; n++) session.send(Fix.order(me + n));
                });
            }
            if (!after) {
                Thread.sleep(1);
                session.reset();
                Thread.sleep(1);
            }
            stop.set(true);
            for (var t : threads) t.join();
            if (after) session.reset();
            for (int k = 0; k < 20; k++) session.send(Fix.order("tail" + round + "-" + k));
            String wrong = Sessions.check(session);
            if (wrong != null) {
                bad++;
                if (example == null) example = wrong;
            }
        }
        System.out.println("RESULT store=" + store + " senders=" + senders + " reset after senders=" + after + " rounds=" + rounds + " with a damaged store=" + bad);
        if (example != null) System.out.println("RESULT   first: " + (example.length() > 230 ? example.substring(0, 230) : example));
        System.exit(0);
    }
}
