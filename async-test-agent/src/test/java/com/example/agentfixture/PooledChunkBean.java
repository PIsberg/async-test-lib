package com.example.agentfixture;

import com.example.unwoven.commons.pool2.impl.GenericObjectPool;

/**
 * One mutable chunk lent out by a commons-pool2-shaped pool, the way Jedis's {@code JedisPool}
 * lends a connection (#1983): borrowed, used with no lock, returned.
 *
 * <p>{@link #borrow}, {@link #giveBack} and {@link #use} are the twin's steps, for a test to put in
 * order: a chunk written after it went back, while the next borrower holds it, races that
 * borrower's write, and the hand-off must not excuse it.
 */
public final class PooledChunkBean {

    /** The state that changes hands, and a part of it the pool never sees on its own. */
    public static final class Chunk {
        int allocated;
        final Part part = new Part();
    }

    /**
     * State reached through the chunk, as Jedis reaches its connection's streams: never borrowed
     * itself, so only the release at the return and the acquire at the borrow order its writes.
     */
    public static final class Part {
        int written;
    }

    private final GenericObjectPool<Chunk> pool = new GenericObjectPool<>();

    public PooledChunkBean() {
        pool.addObject(new Chunk());
    }

    /** Borrows the chunk, uses it, returns it. */
    public void useThroughPool() {
        Chunk chunk = pool.borrowObject();
        if (chunk != null) {
            chunk.allocated = chunk.allocated + 1;
            Part part = chunk.part;
            part.written = part.written + 1;
            pool.returnObject(chunk);
        }
    }

    /** @return the chunk, or {@code null} while another thread holds it */
    public Chunk borrow() {
        return pool.borrowObject();
    }

    /** @param chunk the chunk {@link #borrow} lent, given back */
    public void giveBack(Chunk chunk) {
        pool.returnObject(chunk);
    }

    /** @param chunk the chunk to write, with no lock */
    public static void use(Chunk chunk) {
        chunk.allocated = chunk.allocated + 1;
    }
}
