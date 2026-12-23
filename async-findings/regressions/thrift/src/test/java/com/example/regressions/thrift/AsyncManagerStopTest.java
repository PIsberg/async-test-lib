package com.example.regressions.thrift;

// caught-by #2038: INVARIANT

import com.example.regressions.usefulness.Usefulness;
import org.apache.thrift.TException;
import org.apache.thrift.async.AsyncMethodCallback;
import org.apache.thrift.async.TAsyncClientManager;
import org.apache.thrift.server.TThreadedSelectorServer;
import org.apache.thrift.transport.TNonblockingServerSocket;
import org.apache.thrift.transport.TNonblockingSocket;
import org.apache.thrift.transport.layered.TFramedTransport;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.example.regressions.thrift.Runs.causeChain;
import static com.example.regressions.thrift.Runs.config;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Apache Thrift (libthrift) 0.25.0 {@code TAsyncClientManager}: {@code stop()} ends the select loop
 * and closes the selector without calling {@code onComplete} or {@code onError} for the calls it
 * still holds, pending or in flight, and {@code call()} checks {@code isRunning()} before it
 * enqueues, so a call racing {@code stop()} is accepted and then dropped (async-findings report
 * 151, defect 2, #2038; the report saw 199 of 199 accepted calls without a callback).
 *
 * <p>Two workers per round, 20 rounds, sharing one manager and one async client per round against
 * a {@code TThreadedSelectorServer} on a loopback port the operating system picks, whose handler
 * answers after 100 ms. After a rendezvous one worker calls {@code add(20, 22)} and the other calls
 * {@code stop()}. The invariant is that every call {@code call()} accepted gets {@code onComplete}
 * or {@code onError} within 2 s; a call refused with "SelectThread is not running" is the
 * documented refusal and is allowed. The twin stops the manager only once the call's callback has
 * run, and counts 20 of 20 calls answered with 42.
 */
class AsyncManagerStopTest {

    private static final int ROUNDS = 20;

    /** One manager and client per round, and the callback of its one call. */
    private static final class Round implements AsyncMethodCallback<Integer> {
        final TAsyncClientManager manager;
        final TNonblockingSocket transport;
        final Calc.AsyncClient client;
        final CountDownLatch called = new CountDownLatch(1);
        volatile Integer result;
        volatile Exception error;

        Round(int port) {
            try {
                manager = new TAsyncClientManager();
                transport = new TNonblockingSocket(Calc.LOOPBACK, port);
            } catch (IOException | TException e) {
                throw new IllegalStateException(e);
            }
            client = new Calc.AsyncClient(manager, transport);
        }

        @Override
        public void onComplete(Integer response) {
            result = response;
            called.countDown();
        }

        @Override
        public void onError(Exception exception) {
            error = exception;
            called.countDown();
        }
    }

    private static void run(boolean stopAfterCallback) throws Throwable {
        TNonblockingServerSocket socket =
                new TNonblockingServerSocket(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
        TThreadedSelectorServer server = new TThreadedSelectorServer(new TThreadedSelectorServer.Args(socket)
                .processor(new Calc.Processor(100)).protocolFactory(Calc.PROTOCOL)
                .transportFactory(new TFramedTransport.Factory()));
        Thread serving = Runs.serve(Thread.currentThread().getThreadGroup(), server::serve);
        AtomicInteger bodies = new AtomicInteger();
        AtomicInteger answered = new AtomicInteger();
        Map<Integer, Round> rounds = new ConcurrentHashMap<>();
        try {
            Runs.awaitServing(server);
            int port = socket.getPort();
            Usefulness.run(config(2, ROUNDS).build(), () -> {
                int body = bodies.getAndIncrement();
                boolean caller = body % 2 == 0;
                Round round = rounds.computeIfAbsent(body / 2, k -> new Round(port));
                Usefulness.meet();
                if (!caller) {
                    if (stopAfterCallback && !round.called.await(10, TimeUnit.SECONDS)) {
                        throw new AssertionError("add(20, 22) was not answered in 10 s while the manager ran");
                    }
                    round.manager.stop();
                    return;
                }
                try {
                    boolean accepted;
                    try {
                        round.client.add(20, 22, round);
                        accepted = true;
                    } catch (TException refused) {
                        if (stopAfterCallback || !"SelectThread is not running".equals(refused.getMessage())) {
                            throw refused;
                        }
                        accepted = false;
                    }
                    if (accepted && !round.called.await(2, TimeUnit.SECONDS)) {
                        throw new AssertionError("call() accepted add(20, 22) but stop() left it without"
                                + " onComplete or onError in 2 s, managerRunning=" + round.manager.isRunning());
                    }
                    if (stopAfterCallback) {
                        if (round.error != null) {
                            throw new AssertionError("add(20, 22) failed", round.error);
                        }
                        if (Integer.valueOf(42).equals(round.result)) {
                            answered.incrementAndGet();
                        }
                    }
                } finally {
                    round.manager.stop();
                    round.transport.close();
                }
            });
        } finally {
            server.stop();
            serving.join(10_000);
        }
        if (stopAfterCallback) {
            assertEquals(ROUNDS, answered.get(), "calls answered with 42 before the manager stopped");
        }
    }

    @Test
    @Tag("async-finding-2038")
    void aCallAcceptedWhileStopRacesItNeverGetsACallback() {
        Throwable thrown = assertThrows(Throwable.class, () -> run(false));        assertTrue(causeChain(thrown).contains("call() accepted add(20, 22) but stop() left it without onComplete or onError"),
                causeChain(thrown));
    }

    @Test
    void stoppingAfterTheCallbackRanLosesNoCall() throws Throwable {
        run(true);
    }
}
