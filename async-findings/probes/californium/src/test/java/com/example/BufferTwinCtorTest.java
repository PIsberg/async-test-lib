package com.example;

import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicInteger;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.BeforeEachInvocation;

/** BufferTwinTest with the buffer filled inside the constructor. */
class BufferTwinCtorTest {
    static class Status {
        private final ByteBuffer buf = ByteBuffer.allocate(4096);

        Status() {
            buf.put(new byte[4000]);
            buf.flip();
        }

        final void add(byte[] block) {
            buf.put(block);
        }

        final void flip() {
            buf.flip();
        }

        protected final byte[] block(int position) {
            buf.position(position);
            byte[] out = new byte[Math.min(512, buf.remaining())];
            buf.get(out, 0, out.length);
            return out;
        }

        synchronized byte[] next(int num) {
            return block(num * 512);
        }
    }

    static class Store {
        private Status current;

        synchronized Status get() {
            if (current == null) {
                Status status = new Status();
                current = status;
            }
            return current;
        }

        synchronized void clear() {
            current = null;
        }
    }

    static final Store store = new Store();
    static final AtomicInteger n = new AtomicInteger();

    @BeforeEachInvocation
    void fresh() {
        store.clear();
    }

    @AsyncTest(threads = 8, invocations = 20, detectAll = true)
    void readBlocksOfOneStatus() {
        store.get().next(n.incrementAndGet() % 8);
    }
}
