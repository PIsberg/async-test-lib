package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.mina.core.future.ConnectFuture;
import org.apache.mina.core.service.IoHandlerAdapter;
import org.apache.mina.core.session.IoSession;
import org.apache.mina.filter.codec.ProtocolCodecFilter;
import org.apache.mina.filter.codec.textline.TextLineCodecFactory;
import org.apache.mina.transport.socket.nio.NioSocketAcceptor;
import org.apache.mina.transport.socket.nio.NioSocketConnector;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/** One connected MINA session written from 8 threads over loopback, 300,000 distinct lines: every line arrives once, session counters match. */
class MinaSessionProbeTest {
    NioSocketAcceptor acceptor;
    NioSocketConnector connector;
    IoSession client;
    final Set<String> seen = ConcurrentHashMap.newKeySet();
    final AtomicInteger received = new AtomicInteger();
    final AtomicInteger dup = new AtomicInteger();
    final AtomicInteger bodies = new AtomicInteger();
    final AtomicInteger errors = new AtomicInteger();

    static TextLineCodecFactory codec() {
        TextLineCodecFactory codec = new TextLineCodecFactory(StandardCharsets.UTF_8);
        codec.setDecoderMaxLineLength(1 << 16);
        return codec;
    }

    @BeforeEach
    void setUp() throws Exception {
        acceptor = new NioSocketAcceptor();
        acceptor.getFilterChain().addLast("codec", new ProtocolCodecFilter(codec()));
        acceptor.setHandler(new IoHandlerAdapter() {
            @Override public void messageReceived(IoSession s, Object m) {
                received.incrementAndGet();
                if (!seen.add(m.toString())) dup.incrementAndGet();
            }
        });
        acceptor.bind(new InetSocketAddress("127.0.0.1", 0));
        connector = new NioSocketConnector();
        connector.getFilterChain().addLast("codec", new ProtocolCodecFilter(codec()));
        connector.setHandler(new IoHandlerAdapter());
        ConnectFuture f = connector.connect(new InetSocketAddress("127.0.0.1", acceptor.getLocalAddress().getPort()));
        f.awaitUninterruptibly();
        client = f.getSession();
    }

    @AfterEach
    void check() throws Exception {
        int n = bodies.get();
        for (int i = 0; i < 1200 && received.get() < n; i++) Thread.sleep(50);
        long written = client.getWrittenMessages();
        long writtenBytes = client.getWrittenBytes();
        client.closeNow().awaitUninterruptibly();
        connector.dispose();
        acceptor.dispose();
        System.out.println("RESULT linesWritten=" + n + " received=" + received + " lost=" + (n - received.get()));
        System.out.println("PROBE bodies=" + n + " received=" + received + " dup=" + dup + " errors=" + errors + " sessionWrittenMessages=" + written + " writtenBytes=" + writtenBytes);
        assertEquals(0, errors.get(), "write threw");
        assertEquals(0, dup.get(), "a line arrived twice");
        assertEquals(n, received.get(), "lines received by the server handler");
        assertEquals(n, written, "IoSession.getWrittenMessages after " + n + " writes");
    }

    static final String WIDE = ("" + (char) 233 + (char) 232 + (char) 252 + (char) 0x4e2d + (char) 0x6587);

    @AsyncTest(threads = 8, invocations = 500, detectAll = true, timeoutMs = 600_000, useVirtualThreads = false)
    void body() {
        // 75 distinct lines per body, with non-ASCII text; the window inside the shared CharsetEncoder is a few
        // instructions wide, so the test writes 300,000 lines
        for (int i = 0; i < 75; i++) {
            int n = bodies.incrementAndGet();
            try {
                client.write("line" + n + WIDE);
            } catch (Throwable e) {
                errors.incrementAndGet();
                if (errors.get() < 3) System.out.println("PROBE error " + e);
            }
        }
    }
}
