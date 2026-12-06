package com.example;

import io.aeron.Aeron;
import io.aeron.FragmentAssembler;
import io.aeron.Publication;
import io.aeron.driver.MediaDriver;
import io.aeron.driver.ThreadingMode;
import java.nio.file.Files;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;
import org.agrona.concurrent.UnsafeBuffer;

/**
 * Several threads offer messages larger than the MTU to one concurrent UDP publication; the subscriber reassembles
 * them. Reports lost, duplicated and torn messages per sender. {@code -Dsenders=8 -Dmessages=20000 -Dsize=20000}
 */
public final class Big {
    public static void main(String[] args) throws Exception {
        int senders = Integer.getInteger("senders", 8), per = Integer.getInteger("messages", 20_000), size = Integer.getInteger("size", 20_000);
        var dir = Files.createTempDirectory("aeron-big").toString();
        var ctx = new MediaDriver.Context().aeronDirectoryName(dir).threadingMode(ThreadingMode.valueOf(System.getProperty("mode", "SHARED"))).dirDeleteOnStart(true).dirDeleteOnShutdown(true);
        try (var driver = MediaDriver.launch(ctx); var aeron = Aeron.connect(new Aeron.Context().aeronDirectoryName(dir));
                var sub = aeron.addSubscription("aeron:udp?endpoint=localhost:24326", 1); Publication pub = aeron.addPublication("aeron:udp?endpoint=localhost:24326", 1)) {
            while (!pub.isConnected()) Thread.sleep(1);
            var next = new long[senders];
            var lost = new LongAdder();
            var dup = new LongAdder();
            var torn = new LongAdder();
            var got = new LongAdder();
            var assembler = new FragmentAssembler((buffer, offset, length, header) -> {
                int sender = buffer.getInt(offset);
                long seq = buffer.getLong(offset + 4);
                if (length != size) torn.increment();
                for (int i = 12; i < length; i += 97) {
                    if (buffer.getByte(offset + i) != (byte) (sender + seq)) {
                        torn.increment();
                        break;
                    }
                }
                if (seq == next[sender]) next[sender]++;
                else if (seq > next[sender]) {
                    lost.add(seq - next[sender]);
                    next[sender] = seq + 1;
                } else dup.increment();
                got.increment();
            });
            var stop = new AtomicBoolean();
            var reader = new Thread(() -> {
                long idleSince = System.nanoTime();
                while (got.sum() < (long) senders * per) {
                    if (sub.poll(assembler, 64) > 0) idleSince = System.nanoTime();
                    else if (stop.get() && System.nanoTime() - idleSince > 5_000_000_000L) break;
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
                    for (long seq = 0; seq < per; seq++) {
                        buf.putInt(0, id);
                        buf.putLong(4, seq);
                        for (int i = 12; i < size; i++) buf.putByte(i, (byte) (id + seq));
                        long r;
                        long spins = 0;
                        while ((r = pub.offer(buf, 0, size)) < 0) {
                            if (r == Publication.CLOSED || r == Publication.MAX_POSITION_EXCEEDED || ++spins > 200_000_000L) {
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
            stop.set(true);
            reader.join(120_000);
            System.out.println("RESULT " + senders + " senders x " + per + " x " + size + " B over UDP: received " + got + " of " + (long) senders * per + ", lost " + lost + ", duplicated " + dup
                    + ", torn " + torn + ", senders that gave up " + gaveUp + ", " + (System.nanoTime() - start) / 1_000_000 + " ms");
        }
        System.exit(0);
    }
}
