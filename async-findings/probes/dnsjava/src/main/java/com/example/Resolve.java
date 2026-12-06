package com.example;

import java.net.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.xbill.DNS.*;

/** A loopback UDP/TCP DNS server answers hN.example. with 10.(N/65536).(N/256).(N%256) after a random delay; N threads resolve through one SimpleResolver; each answer must match its question. */
public final class Resolve {
    static int ipOf(String label) { return Integer.parseInt(label.substring(1)); }

    public static void main(String[] args) throws Exception {
        int threads = Integer.getInteger("threads", 16), per = Integer.getInteger("per", 1500), delay = Integer.getInteger("delay", 3);
        boolean tcp = Boolean.getBoolean("tcp");
        var sock = new DatagramSocket(new InetSocketAddress("127.0.0.1", 0)); int port = sock.getLocalPort();
        var srvPool = Executors.newFixedThreadPool(8);
        var srv = new Thread(() -> {
            var buf = new byte[512];
            while (!sock.isClosed()) {
                try {
                    var p = new DatagramPacket(buf, buf.length); sock.receive(p);
                    var data = Arrays.copyOf(p.getData(), p.getLength()); var from = p.getSocketAddress();
                    srvPool.execute(() -> {
                        try {
                            var q = new Message(data);
                            var name = q.getQuestion().getName();
                            int n = ipOf(name.getLabelString(0));
                            var r = new Message(q.getHeader().getID());
                            r.getHeader().setFlag(Flags.QR); r.getHeader().setFlag(Flags.AA);
                            r.addRecord(q.getQuestion(), Section.QUESTION);
                            r.addRecord(new ARecord(name, DClass.IN, 0, InetAddress.getByAddress(new byte[]{10, (byte) (n >> 16), (byte) (n >> 8), (byte) n})), Section.ANSWER);
                            if (delay > 0) Thread.sleep(ThreadLocalRandom.current().nextInt(delay + 1));
                            var out = r.toWire(); sock.send(new DatagramPacket(out, out.length, from));
                        } catch (Exception ignore) { }
                    });
                } catch (Exception e) { if (!sock.isClosed()) e.printStackTrace(); }
            }
        });
        srv.setDaemon(true); srv.start();
        var res = new SimpleResolver(new InetSocketAddress("127.0.0.1", port)); res.setTimeout(Duration.ofSeconds(5)); res.setTCP(tcp);
        var ok = new LongAdder(); var wrong = new LongAdder(); var errors = new ConcurrentHashMap<String, LongAdder>();
        var pool = Executors.newFixedThreadPool(threads); var done = new CountDownLatch(threads); var ctr = new AtomicInteger();
        for (int t = 0; t < threads; t++) pool.execute(() -> {
            try {
                for (int i = 0; i < per; i++) {
                    int n = ctr.getAndIncrement();
                    try {
                        var q = Message.newQuery(org.xbill.DNS.Record.newRecord(Name.fromString("h" + n + ".example."), Type.A, DClass.IN));
                        var rsp = (Boolean.getBoolean("async") ? res.sendAsync(q).toCompletableFuture().get(10, TimeUnit.SECONDS) : res.send(q));
                        var a = (ARecord) rsp.getSection(Section.ANSWER).get(0);
                        var b = a.getAddress().getAddress();
                        int got = ((b[1] & 255) << 16) | ((b[2] & 255) << 8) | (b[3] & 255);
                        if (got == n && a.getName().getLabelString(0).equals("h" + n)) ok.increment(); else wrong.increment();
                    } catch (Throwable e) {
                        var c = e instanceof ExecutionException && e.getCause() != null ? e.getCause() : e;
                        errors.computeIfAbsent(c.getClass().getSimpleName() + ": " + String.valueOf(c.getMessage()).split("\n")[0], k -> new LongAdder()).increment();
                    }
                }
            } finally { done.countDown(); }
        });
        done.await(300, TimeUnit.SECONDS); sock.close();
        var err = new TreeMap<String, Long>(); errors.forEach((k, v) -> err.put(k, v.sum()));
        System.out.println("RESULT tcp=" + tcp + " async=" + Boolean.getBoolean("async") + " " + threads + " threads x " + per + ": matching " + ok + ", mismatched " + wrong + ", errors " + err);
        System.exit(0);
    }
}
