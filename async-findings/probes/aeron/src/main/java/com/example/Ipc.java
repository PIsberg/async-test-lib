package com.example;

import io.aeron.Aeron;
import io.aeron.Publication;
import io.aeron.Subscription;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import java.nio.file.Files;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;
import org.agrona.concurrent.UnsafeBuffer;

/**
 * Several threads offer sequence-numbered messages to ONE concurrent IPC publication; a subscriber polls them.
 * Reports lost, duplicated, reordered (per sender) and torn messages. {@code -Dsenders=8 -Dmessages=200000 -Dsize=64}
 */
public final class Ipc {
    public static void main(String[] args) throws Exception {
        System.out.println("RESULT " + run(Integer.getInteger("senders", 8), Integer.getInteger("messages", 200_000), Integer.getInteger("size", 64), System.getProperty("mode", "SHARED")));
        System.exit(0);
    }

    public static String run(int senders, int perSender, int size, String mode) throws Exception {
        var dir = Files.createTempDirectory("aeron-probe").toString();
        var ctx = new MediaDriver.Context().aeronDirectoryName(dir).threadingMode(ThreadingMode.valueOf(mode)).dirDeleteOnStart(true).dirDeleteOnShutdown(true);
        try (var driver = MediaDriver.launch(ctx); var aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(dir));
                Publication pub = aeron.addPublication("aeron:ipc", 1); Subscription sub = aeron.addSubscription("aeron:ipc", 1)) {
            var next = new long[senders];
            var lost = new LongAdder();
            var reordered = new LongAdder();
            var duplicated = new LongAdder();
            var torn = new LongAdder();
            var received = new LongAdder();
            var done = new AtomicBoolean();
            var gapLog = new java.util.concurrent.CopyOnWriteArrayList<String>();
            var reader = new Thread(() -> {
                while (!done.get() || received.sum() < (long) senders * perSender) {
                    if (sub.poll((buffer, offset, length, header) -> {
                        int sender = buffer.getInt(offset);
                        long seq = buffer.getLong(offset + 4);
                        for (int i = 12; i < length; i++) {
                            if (buffer.getByte(offset + i) != (byte) (sender + seq)) {
                                torn.increment();
                                break;
                            }
                        }
                        if (seq == next[sender]) next[sender]++;
                        else if (seq > next[sender]) {
                            lost.add(seq - next[sender]);
                            if (gapLog.size() < 12) gapLog.add("sender " + sender + " seq " + next[sender] + ".." + (seq - 1) + " position " + header.position() + " term offset " + header.termOffset() + " termId " + header.termId());
                            reordered.increment();
                            next[sender] = seq + 1;
                        } else duplicated.increment();
                        received.increment();
                    }, 256) == 0) Thread.onSpinWait();
                }
            });
            reader.start();
            long start = System.nanoTime();
            var workers = new Thread[senders];
            var gaveUp = new LongAdder();
            for (int s = 0; s < senders; s++) {
                final int id = s;
                workers[s] = new Thread(() -> {
                    var buf = new UnsafeBuffer(new byte[size]);
                    for (long seq = 0; seq < perSender; seq++) {
                        buf.putInt(0, id);
                        buf.putLong(4, seq);
                        for (int i = 12; i < size; i++) buf.putByte(i, (byte) (id + seq));
                        long r;
                        int spins = 0;
                        while ((r = pub.offer(buf, 0, size)) < 0) {
                            if (r == Publication.CLOSED || r == Publication.MAX_POSITION_EXCEEDED || ++spins > 50_000_000) {
                                gaveUp.increment();
                                return;
                            }
                            Thread.onSpinWait();
                        }
                    }
                });
                workers[s].start();
            }
            for (var w : workers) w.join();
            done.set(true);
            reader.join(60_000);
            long total = (long) senders * perSender;
            return mode + " threading, " + senders + " senders x " + perSender + " x " + size + " B: received " + received + " of " + total + ", lost (gaps) " + lost
                    + ", out of order or skipped " + reordered + ", duplicated " + duplicated + ", torn " + torn + ", senders that gave up " + gaveUp + ", " + (System.nanoTime() - start) / 1_000_000 + " ms, first gaps " + gapLog;
        }
    }
}
