package com.example.regressions.thrift;

// caught-by #2039: INVARIANT

import com.example.regressions.usefulness.Usefulness;
import org.apache.thrift.server.TThreadedSelectorServer;
import org.apache.thrift.transport.TNonblockingServerSocket;
import org.apache.thrift.transport.layered.TFramedTransport;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static com.example.regressions.thrift.Runs.causeChain;
import static com.example.regressions.thrift.Runs.config;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Apache Thrift (libthrift) 0.25.0 {@code TThreadedSelectorServer}: when the thread running
 * {@code serve()} is interrupted, {@code waitForShutdown()} logs the {@code InterruptedException}
 * and carries on, so {@code serve()} returns and {@code isServing()} is false while the accept
 * thread and the selector threads keep running until a later {@code stop()} (async-findings report
 * 151, defect 3, #2039; the report saw 3 server threads left).
 *
 * <p>Two workers per round, 5 rounds, each with a server of its own on a loopback port the
 * operating system picks, running {@code serve()} on a daemon thread in a {@code ThreadGroup} of
 * its own, so the IO threads it starts are found by group. Each server answers one
 * {@code add(20, 22)}, then its serve thread is interrupted. The invariant is that once
 * {@code serve()} has returned, none of the server's threads is still running 2 s later. Threads
 * left over are ended with {@code stop()} before the assertion. The twin runs {@code serve()} and
 * then {@code stop()} on the serve thread, so an interrupted serve still stops its IO threads, and
 * counts 10 of 10 servers left with no thread.
 */
class InterruptedServeTest {

    private static final int THREADS = 2;
    private static final int ROUNDS = 5;

    private static void run(boolean stopAfterServe) throws Throwable {
        AtomicInteger clean = new AtomicInteger();
        AtomicInteger servers = new AtomicInteger();
        Usefulness.run(config(THREADS, ROUNDS).build(), () -> {
            TNonblockingServerSocket socket =
                    new TNonblockingServerSocket(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
            TThreadedSelectorServer server = new TThreadedSelectorServer(new TThreadedSelectorServer.Args(socket)
                    .processor(new Calc.Processor(0)).protocolFactory(Calc.PROTOCOL)
                    .transportFactory(new TFramedTransport.Factory()));
            ThreadGroup group = new ThreadGroup("thrift-server-" + servers.getAndIncrement());
            Runnable serve = stopAfterServe ? () -> {
                try {
                    server.serve();
                } finally {
                    server.stop();
                }
            } : server::serve;
            Thread serving = Runs.serve(group, serve);
            try {
                Runs.awaitServing(server);
                int sum = Calc.add(socket.getPort(), true, 20, 22);
                if (sum != 42) {
                    throw new AssertionError("add(20, 22) answered " + sum);
                }
                int ioThreads = Runs.liveThreads(group, serving).size();
                if (ioThreads < 3) {
                    throw new AssertionError("expected the accept thread and 2 selector threads, found " + ioThreads);
                }
                serving.interrupt();
                serving.join(10_000);
                if (serving.isAlive()) {
                    throw new AssertionError("serve() did not return in 10 s after an interrupt");
                }
                List<Thread> left = Runs.awaitNoThreads(group, serving, 2_000);
                if (!left.isEmpty()) {
                    boolean claimsServing = server.isServing();
                    server.stop();
                    List<Thread> afterStop = Runs.awaitNoThreads(group, serving, 10_000);
                    throw new AssertionError("serve() returned after an interrupt, isServing=" + claimsServing
                            + ", but " + left.size() + " server threads are still running 2 s later, "
                            + afterStop.size() + " after a later stop()");
                }
                clean.incrementAndGet();
            } finally {
                server.stop();
                serving.join(10_000);
            }
        });
        if (stopAfterServe) {
            assertEquals(THREADS * ROUNDS, clean.get(), "servers left with no thread after an interrupted serve()");
        }
    }

    @Test
    @Tag("async-finding-2039")
    void anInterruptedServeReturnsWhileItsIoThreadsKeepRunning() {
        Throwable thrown = assertThrows(Throwable.class, () -> run(false));        assertTrue(causeChain(thrown).contains("serve() returned after an interrupt, isServing=false, but "),
                causeChain(thrown));
        assertTrue(causeChain(thrown).contains("server threads are still running 2 s later"), causeChain(thrown));
    }

    @Test
    void stoppingAfterAnInterruptedServeEndsItsIoThreads() throws Throwable {
        run(true);
    }
}
