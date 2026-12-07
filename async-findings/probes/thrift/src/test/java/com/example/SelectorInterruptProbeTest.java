package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.concurrent.atomic.AtomicInteger;
import org.apache.thrift.server.TServer;
import org.junit.jupiter.api.AfterAll;
import se.deversity.asynctest.AsyncTest;

/**
 * TThreadedSelectorServer: when the thread running serve() is interrupted, serve() returns, and the accept and selector
 * threads it started must not outlive it. Each body runs its own server; the serve thread gets its own ThreadGroup,
 * which the IO threads it starts inherit, so the threads a server leaves behind can be counted.
 */
class SelectorInterruptProbeTest {
    static final AtomicInteger servers = new AtomicInteger(), serversWithThreadsLeft = new AtomicInteger(), threadsLeft = new AtomicInteger();

    @AsyncTest(threads = 4, invocations = 5, timeoutMs = 120_000, useVirtualThreads = false)
    void interruptServe() throws Exception {
        ThreadGroup group = new ThreadGroup("server-" + servers.incrementAndGet());
        TServer server = Repro.newServer("selector", Calc.freePort());
        Thread serve = new Thread(group, server::serve, "serve");
        serve.setDaemon(true);
        serve.start();
        Repro.awaitServing(server);
        serve.interrupt();
        serve.join(10_000);
        int left = group.activeCount();
        for (int i = 0; i < 20 && left > 0; i++) {
            Thread.sleep(50);
            left = group.activeCount();
        }
        if (left > 0) {
            serversWithThreadsLeft.incrementAndGet();
            threadsLeft.addAndGet(left);
        }
        server.stop(); // clean up whatever is left
    }

    @AfterAll
    static void report() {
        System.out.println("RESULT servers=" + servers + " serversThatLeftIoThreadsRunning=" + serversWithThreadsLeft + " threadsLeft=" + threadsLeft);
        assertEquals(0, serversWithThreadsLeft.get(), "servers whose accept or selector threads outlived serve() after an interrupt");
    }
}
