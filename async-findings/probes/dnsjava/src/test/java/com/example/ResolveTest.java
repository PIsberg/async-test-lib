package com.example;

import java.net.*;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.xbill.DNS.*;
import se.deversity.asynctest.AsyncTest;

/** Eight workers resolve distinct names through one SimpleResolver against a loopback UDP server; each answer must match its question. */
class ResolveTest {
    static DatagramSocket sock;
    static SimpleResolver res;
    static final AtomicInteger seq = new AtomicInteger();
    static final AtomicLong ok = new AtomicLong(), wrong = new AtomicLong(), failed = new AtomicLong();

    @BeforeAll
    static void start() throws Exception {
        sock = new DatagramSocket(new InetSocketAddress("127.0.0.1", 0));
        var t = new Thread(() -> {
            var buf = new byte[512];
            while (!sock.isClosed()) {
                try {
                    var p = new DatagramPacket(buf, buf.length); sock.receive(p);
                    var q = new Message(Arrays.copyOf(p.getData(), p.getLength()));
                    var name = q.getQuestion().getName();
                    int n = Integer.parseInt(name.getLabelString(0).substring(1));
                    var r = new Message(q.getHeader().getID());
                    r.getHeader().setFlag(Flags.QR);
                    r.addRecord(q.getQuestion(), Section.QUESTION);
                    r.addRecord(new ARecord(name, DClass.IN, 0, InetAddress.getByAddress(new byte[]{10, (byte) (n >> 16), (byte) (n >> 8), (byte) n})), Section.ANSWER);
                    var out = r.toWire(); sock.send(new DatagramPacket(out, out.length, p.getSocketAddress()));
                } catch (Exception ignore) { }
            }
        });
        t.setDaemon(true); t.start();
        res = new SimpleResolver(new InetSocketAddress("127.0.0.1", sock.getLocalPort())); res.setTimeout(Duration.ofSeconds(5));
    }

    @AsyncTest(threads = 8, invocations = 1500, detectAll = true, timeoutMs = 250_000, useVirtualThreads = false)
    void resolve() {
        int n = seq.getAndIncrement();
        try {
            var rsp = res.send(Message.newQuery(org.xbill.DNS.Record.newRecord(Name.fromString("h" + n + ".example."), Type.A, DClass.IN)));
            var b = ((ARecord) rsp.getSection(Section.ANSWER).get(0)).getAddress().getAddress();
            if ((((b[1] & 255) << 16) | ((b[2] & 255) << 8) | (b[3] & 255)) == n) ok.incrementAndGet(); else wrong.incrementAndGet();
        } catch (Exception e) { failed.incrementAndGet(); }
    }

    @AfterAll
    static void report() { sock.close(); System.out.println("RESULT ok=" + ok + " mismatched=" + wrong + " errors=" + failed); }
}
