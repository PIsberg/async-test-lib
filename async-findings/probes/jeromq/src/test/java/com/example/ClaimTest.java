package com.example;

import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.zeromq.SocketType;
import org.zeromq.ZContext;
import org.zeromq.ZMQ;
import se.deversity.asynctest.AsyncTest;

/** Threads claim one inproc address in a shared context, with no assertion about who then receives. */
class ClaimTest {
    static final ZContext context = new ZContext();
    static final AtomicInteger stolen = new AtomicInteger();

    @AsyncTest(threads = 4, invocations = 1, detectAll = true, timeoutMs = 60_000)
    void claimAndSend() {
        for (int i = 0; i < 20; i++) {
            String address = "inproc://claim-" + Thread.currentThread().threadId() + "-" + i;
            ZMQ.Socket owner = context.createSocket(SocketType.PULL);
            ZMQ.Socket loser = context.createSocket(SocketType.PULL);
            Bind.bind(owner, address);
            Bind.bind(loser, address);
            ZMQ.Socket push = context.createSocket(SocketType.PUSH);
            push.connect(address);
            push.send("job");
            loser.setReceiveTimeOut(1000);
            if ("job".equals(loser.recvStr())) stolen.incrementAndGet();
        }
    }

    @AfterAll
    static void report() {
        System.out.println("RESULT delivered to the socket whose bind failed=" + stolen);
        context.setLinger(0);
        context.close();
    }
}
