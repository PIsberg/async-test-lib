package com.example;

import java.util.AbstractQueue;
import java.util.ArrayDeque;
import java.util.Iterator;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/**
 * tomcat-jdbc FairBlockingQueue shape: a Queue whose peek() throws UnsupportedOperationException.
 * The body never calls peek; it calls isEmpty, offer and poll, all of which work.
 */
class E19QueuePeekUnsupportedTest {
    static final class NoPeekQueue extends AbstractQueue<Integer> {
        private final ArrayDeque<Integer> items = new ArrayDeque<>();
        @Override public synchronized boolean offer(Integer e) { return items.offer(e); }
        @Override public synchronized Integer poll() { return items.poll(); }
        @Override public Integer peek() { throw new UnsupportedOperationException("E peek()"); }
        @Override public synchronized boolean isEmpty() { return items.isEmpty(); }
        @Override public synchronized int size() { return items.size(); }
        @Override public Iterator<Integer> iterator() { throw new UnsupportedOperationException(); }
    }

    private java.util.Queue<Integer> queue;

    @BeforeEach void setUp() { queue = new NoPeekQueue(); }

    @AsyncTest(threads = 2, invocations = 20, detectAll = true)
    void useWithoutPeek() {
        queue.offer(1);
        if (!queue.isEmpty()) {
            queue.poll();
        }
    }
}
