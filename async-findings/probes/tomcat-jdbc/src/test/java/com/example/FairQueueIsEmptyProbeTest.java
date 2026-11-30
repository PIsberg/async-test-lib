package com.example;

import java.util.concurrent.BlockingQueue;
import org.apache.tomcat.jdbc.pool.FairBlockingQueue;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/** Minimal: tomcat-jdbc's FairBlockingQueue used through BlockingQueue; the body never calls peek(). */
class FairQueueIsEmptyProbeTest {
    private BlockingQueue<Integer> queue;

    @BeforeEach void setUp() { queue = new FairBlockingQueue<>(); }

    @AsyncTest(threads = 2, invocations = 20, detectAll = true)
    void offerIsEmptyPoll() {
        queue.offer(1);
        if (!queue.isEmpty()) {
            queue.poll();
        }
    }
}
