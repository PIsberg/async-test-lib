package com.example;

import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import org.zeromq.SocketType;
import org.zeromq.ZContext;
import se.deversity.asynctest.AsyncTest;

/** Closes a context while four threads still create sockets from it. Hangs on 0.6.0. */
class TeardownTest {
    @AsyncTest(threads = 1, invocations = 200, detectAll = true, timeoutMs = 20_000)
    void closeWhileCreating() throws Exception {
        var context = new ZContext();
        context.setLinger(0);
        var started = new CountDownLatch(4);
        var workers = new ArrayList<Thread>();
        for (int w = 0; w < 4; w++) {
            var worker = new Thread(() -> {
                started.countDown();
                try {
                    for (int i = 0; i < 20; i++) context.createSocket(SocketType.PUSH);
                } catch (org.zeromq.ZMQException | zmq.ZError.CtxTerminatedException refused) {
                    // the context is closing
                }
            });
            workers.add(worker);
            worker.start();
        }
        started.await();
        context.close();
        for (Thread worker : workers) worker.join();
    }
}
