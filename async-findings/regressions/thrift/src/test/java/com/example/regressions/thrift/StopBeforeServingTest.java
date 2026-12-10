package com.example.regressions.thrift;

// caught-by #2037: INVARIANT

import com.example.regressions.usefulness.Usefulness;
import org.apache.thrift.server.TThreadPoolServer;
import org.apache.thrift.transport.TServerSocket;
import org.apache.thrift.transport.TTransportException;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.concurrent.atomic.AtomicInteger;

import static com.example.regressions.thrift.Runs.causeChain;
import static com.example.regressions.thrift.Runs.config;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Apache Thrift (libthrift) 0.25.0 {@code TThreadPoolServer}: a {@code stop()} that arrives before
 * the thread running {@code serve()} has reached {@code preServe()} is lost, because
 * {@code preServe()} sets {@code stopped_ = false} again. {@code stop()} has already closed the
 * server socket, so {@code serve()} never returns and spins in {@code accept()}, which throws
 * "No underlying server socket." on every pass (async-findings report 151, defect 1, #2037; the
 * report saw 10 of 10 rounds stuck and 880,621 WARN lines in about 20 s).
 *
 * <p>Two workers per round, 10 rounds, each with a server of its own on a loopback port the
 * operating system picks: start {@code serve()} on a daemon thread, which is how an application
 * runs a blocking server, then {@code stop()} it, as a shutdown during startup does. The invariant
 * is that {@code serve()} returns within 2 s of {@code stop()}. A stuck server is ended with a
 * second {@code stop()}, which nothing resets, so the spinning thread does not outlive the test.
 * The twin waits until {@code isServing()} is true and answers one {@code add} before it stops the
 * server, the order the report found safe, and counts 20 of 20 servers that returned.
 */
class StopBeforeServingTest {

    private static final int THREADS = 2;
    private static final int ROUNDS = 10;

    private static void run(boolean waitUntilServing) throws Throwable {
        AtomicInteger returned = new AtomicInteger();
        AtomicInteger answered = new AtomicInteger();
        Usefulness.run(config(THREADS, ROUNDS).build(), () -> {
            TServerSocket socket = new TServerSocket(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
            int port = socket.getServerSocket().getLocalPort();
            TThreadPoolServer server = new TThreadPoolServer(new TThreadPoolServer.Args(socket)
                    .processor(new Calc.Processor(0)).protocolFactory(Calc.PROTOCOL));
            Thread serving = Runs.serve(Thread.currentThread().getThreadGroup(), server::serve);
            if (waitUntilServing) {
                Runs.awaitServing(server);
                if (Calc.add(port, false, 20, 22) == 42) {
                    answered.incrementAndGet();
                }
            }
            server.stop();
            serving.join(2_000);
            if (serving.isAlive()) {
                boolean claimsServing = server.isServing();
                server.stop();
                serving.join(10_000);
                throw new AssertionError("serve() still running 2 s after stop(), isServing=" + claimsServing
                        + ", a second stop() ended it: " + !serving.isAlive());
            }
            returned.incrementAndGet();
        });
        if (waitUntilServing) {
            assertEquals(THREADS * ROUNDS, answered.get(), "servers that answered add(20, 22) with 42");
            assertEquals(THREADS * ROUNDS, returned.get(), "servers whose serve() returned after stop()");
        }
    }

    @Test
    @Tag("async-finding-2037")
    void aStopBeforeServeReachesPreServeIsLostAndServeNeverReturns() {
        Throwable thrown = assertThrows(Throwable.class, () -> run(false));        assertTrue(causeChain(thrown).contains("serve() still running 2 s after stop(), isServing=true"),
                causeChain(thrown));
    }

    @Test
    void aStopAfterTheServerIsServingEndsServe() throws Throwable {
        run(true);
    }
}
