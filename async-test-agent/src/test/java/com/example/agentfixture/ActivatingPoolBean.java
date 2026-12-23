package com.example.agentfixture;

import com.example.unwoven.commons.pool2.KeyedPooledObjectFactory;
import com.example.unwoven.commons.pool2.PooledObject;
import com.example.unwoven.commons.pool2.PooledObjectFactory;
import com.example.unwoven.commons.pool2.impl.GenericKeyedObjectPool;
import com.example.unwoven.commons.pool2.impl.GenericObjectPool;

/**
 * A buffer lent by pools whose factory resets it in {@code activateObject}, on the borrowing thread
 * inside {@code borrowObject}, after the idle deque handed it over and before the woven call site's
 * take (#2208).
 */
public final class ActivatingPoolBean {

    /** What the pools lend, with a part no pool sees on its own. */
    public static final class Buffer {
        int allocated;
        final Part part = new Part();
    }

    /** State reached through the buffer. */
    public static final class Part {
        int written;
    }

    /** Resets the buffer as it is lent. */
    static final class ResettingFactory implements PooledObjectFactory<Buffer> {
        @Override
        public void activateObject(PooledObject<Buffer> pooled) {
            Buffer buffer = pooled.getObject();
            buffer.allocated = 0;
            buffer.part.written = 0;
        }
    }

    /** Counts its check on the buffer's part, as a testOnBorrow pool has it do; activateObject is the library's. */
    static final class ValidatingFactory implements PooledObjectFactory<Buffer> {
        @Override
        public boolean validateObject(PooledObject<Buffer> pooled) {
            Part part = pooled.getObject().part;
            part.written = part.written + 1;
            return part.written > 0;
        }
    }

    /** Resets the buffer as it is lent under a key; javac adds a bridge taking the key as an Object. */
    static final class ResettingKeyedFactory implements KeyedPooledObjectFactory<String, Buffer> {
        @Override
        public void activateObject(String key, PooledObject<Buffer> pooled) {
            Buffer buffer = pooled.getObject();
            buffer.allocated = 0;
            buffer.part.written = 0;
        }
    }

    private final GenericObjectPool<Buffer> pool = new GenericObjectPool<>();
    private final GenericObjectPool<Buffer> validatingPool = new GenericObjectPool<>();
    private final GenericKeyedObjectPool<String, Buffer> keyedPool = new GenericKeyedObjectPool<>();

    private final Buffer known = new Buffer();

    public ActivatingPoolBean() {
        pool.activateWith(new ResettingFactory());
        pool.addObject(known);
        validatingPool.activateWith(new ValidatingFactory());
        validatingPool.addObject(new Buffer());
        keyedPool.activateWith(new ResettingKeyedFactory());
        keyedPool.addObject("k", new Buffer());
    }

    /** Borrows, writes the buffer and its part with no lock, returns. */
    public void useThroughPool() {
        Buffer buffer = pool.borrowObject();
        write(buffer);
        pool.returnObject(buffer);
    }

    /** {@link #useThroughPool} through the pool whose factory checks the buffer before it is lent. */
    public void useThroughValidatingPool() {
        Buffer buffer = validatingPool.borrowObject();
        write(buffer);
        validatingPool.returnObject(buffer);
    }

    /** {@link #useThroughPool} through the keyed pool. */
    public void useThroughKeyedPool() {
        Buffer buffer = keyedPool.borrowObject("k");
        write(buffer);
        keyedPool.returnObject("k", buffer);
    }

    /**
     * Calls the factory straight on a buffer this thread knows without asking any pool for it: no
     * deque, so nothing orders it after the last borrower.
     */
    public void activateByHand() {
        new ResettingFactory().activateObject(() -> known);
    }

    private static void write(Buffer buffer) {
        buffer.allocated = buffer.allocated + 1;
        Part part = buffer.part;
        part.written = part.written + 1;
    }
}
