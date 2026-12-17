package com.example.agentfixture;

import com.example.unwoven.SubclassedPool;
import com.example.unwoven.commons.pool2.TrackedPool;
import com.example.unwoven.commons.pool2.impl.GenericKeyedObjectPool;
import com.example.unwoven.commons.pool2.impl.GenericObjectPool;
import com.example.unwoven.commons.pool2.impl.SoftReferenceObjectPool;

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

    /**
     * A pool whose factory clears the chunk's part as it comes back, inside {@code returnObject} on
     * the returning thread, after the woven call site released it, as a {@code passivateObject}
     * does (#2141).
     */
    private final GenericObjectPool<Chunk> resettingPool = new GenericObjectPool<>();

    /**
     * A second pool whose passivate step writes {@link #shared}, reached only through a call the
     * weaver does not see (#2141 review).
     */
    private final GenericObjectPool<Chunk> otherPool = new GenericObjectPool<>();
    private final TrackedPool<Chunk> unseenPool = otherPool;
    private final Chunk other = new Chunk();

    /** State no pool lends, written by {@link #otherPool}'s passivate step and by {@link #touchShared}. */
    private final Part shared = new Part();

    private final GenericKeyedObjectPool<String, Chunk> keyedPool = new GenericKeyedObjectPool<>();
    private final SubclassedPool<Chunk> subclassedPool = new SubclassedPool<>();
    private final SoftReferenceObjectPool<Chunk> softPool = new SoftReferenceObjectPool<>();

    public PooledChunkBean() {
        pool.addObject(new Chunk());
        resettingPool.onReturn(chunk -> chunk.part.written = 0);
        resettingPool.addObject(new Chunk());
        otherPool.onReturn(chunk -> shared.written = 0);
        keyedPool.addObject("k", new Chunk());
        subclassedPool.addObject(new Chunk());
        softPool.addObject(new Chunk());
    }

    /** Borrows from a soft reference pool, uses the chunk, returns it (#2121 review). */
    public void useThroughSoftPool() {
        Chunk chunk = softPool.borrowObject();
        if (chunk != null) {
            chunk.allocated = chunk.allocated + 1;
            Part part = chunk.part;
            part.written = part.written + 1;
            softPool.returnObject(chunk);
        }
    }

    /** @return the keyed pool's chunk, borrowed with a wait in milliseconds, or {@code null} while held */
    public Chunk borrowKeyed() {
        return keyedPool.borrowObject("k", 5L);
    }

    /** @param chunk the chunk {@link #borrowKeyed} lent, given back under its key */
    public void giveBackKeyed(Chunk chunk) {
        keyedPool.returnObject("k", chunk);
    }

    /** Borrows from a keyed pool in each borrow form in turn, uses the chunk, returns it under its key (#2121). */
    public void useThroughKeyedPool() {
        for (int form = 0; form < 3; form++) {
            Chunk chunk = form == 0 ? keyedPool.borrowObject("k")
                    : form == 1 ? keyedPool.borrowObject("k", java.time.Duration.ofMillis(5))
                    : keyedPool.borrowObject("k", 5L);
            if (chunk != null) {
                chunk.allocated = chunk.allocated + 1;
                Part part = chunk.part;
                part.written = part.written + 1;
                keyedPool.returnObject("k", chunk);
            }
        }
    }

    /** Borrows through a call typed by a pool subclass, which javac names as the owner (#2121). */
    public void useThroughSubclassedPool() {
        Chunk chunk = subclassedPool.borrowObject();
        if (chunk != null) {
            chunk.allocated = chunk.allocated + 1;
            Part part = chunk.part;
            part.written = part.written + 1;
            subclassedPool.returnObject(chunk);
        }
    }

    /** Borrows from the pool that clears what comes back, uses the chunk and its part, returns it (#2141). */
    public void useThroughResettingPool() {
        Chunk chunk = resettingPool.borrowObject();
        if (chunk != null) {
            chunk.allocated = chunk.allocated + 1;
            Part part = chunk.part;
            part.written = part.written + 1;
            resettingPool.returnObject(chunk);
        }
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

    /** Borrows the chunk with a {@code Duration} wait, uses it, returns it (#2058). */
    public void useThroughTimedBorrow() {
        Chunk chunk = pool.borrowObject(java.time.Duration.ofMillis(5));
        if (chunk != null) {
            chunk.allocated = chunk.allocated + 1;
            Part part = chunk.part;
            part.written = part.written + 1;
            pool.returnObject(chunk);
        }
    }

    /** Borrows the chunk with a wait in milliseconds, a {@code long} under the pool, uses it, returns it (#2058). */
    public void useThroughMillisBorrow() {
        Chunk chunk = pool.borrowObject(5L);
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

    /** @return the chunk, borrowed with a {@code Duration} wait, or {@code null} while another thread holds it */
    public Chunk borrowWaiting() {
        return pool.borrowObject(java.time.Duration.ofMillis(5));
    }

    /** @return the chunk, borrowed with a wait in milliseconds, or {@code null} while another thread holds it */
    public Chunk borrowWaitingMillis() {
        return pool.borrowObject(5L);
    }

    /**
     * Gives {@code chunk} back, then gives another chunk to a second pool through a call the weaver
     * does not see, whose passivate step writes {@link #shared}: that write is inside a pool's
     * {@code returnObject}, but not the one {@code chunk} went back through, so it is not handed on
     * with {@code chunk} (#2141 review).
     *
     * @param chunk the chunk {@link #borrow} lent
     */
    public void giveBackThenReturnUnseen(Chunk chunk) {
        // Loaded first: a field read between the two calls would end the first return's window
        // before the second one starts, and the test would pass without the check it is for.
        TrackedPool<Chunk> unseen = unseenPool;
        Chunk second = other;
        pool.returnObject(chunk);
        unseen.returnObject(second);
    }

    /** Reads and writes {@link #shared} with no lock. */
    public void touchShared() {
        shared.written = shared.written + 1;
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
