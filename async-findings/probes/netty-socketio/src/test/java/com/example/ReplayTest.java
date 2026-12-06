package com.example;

import io.socket.client.Socket;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import se.deversity.asynctest.AsyncTest;

/** A client against a server that sends from its connect listener, with no assertion about the arguments. */
class ReplayTest {
    static final AtomicInteger withName = new AtomicInteger();

    @AsyncTest(threads = 2, invocations = 5, detectAll = true, timeoutMs = 60_000)
    void connectAndReceive() throws Exception {
        try (var server = new Server(io -> io.addConnectListener(c -> c.sendEvent("n", 7)))) {
            var heard = new CountDownLatch(1);
            Socket socket = server.connect(s -> s.on("n", a -> {
                if (a.length > 1) withName.incrementAndGet();
                heard.countDown();
            }), "websocket");
            heard.await(5, TimeUnit.SECONDS);
            socket.close();
        }
    }

    @AfterAll
    static void report() {
        System.out.println("POLLING replayed with the name=" + withName);
    }
}
