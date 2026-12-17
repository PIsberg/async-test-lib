package com.example.agentfixture;

import com.example.unwoven.SubclassedPool;
import com.example.unwoven.commons.pool2.ObjectPool;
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

    /** A pool that clears the chunk's part on the returning thread after the chunk is idle again (#2141 review). */
    private final GenericObjectPool<Chunk> idleResettingPool = new GenericObjectPool<>();

    /** A keyed pool whose passivate step clears the chunk's part (#2141 review). */
    private final GenericKeyedObjectPool<String, Chunk> resettingKeyedPool = new GenericKeyedObjectPool<>();

    /** A resetting pool reached only through the interface, as dbcp2 reaches its pool (#2141 review). */
    private final ObjectPool<Chunk> resettingInterfacePool;

    /** A resetting pool holding five chunks, returned in a loop; another worker borrows only the last (#2141 third review). */
    private final GenericObjectPool<Chunk> batchOfFivePool = new GenericObjectPool<>();

    /** Pools for a return made from inside another return's passivate step, by the same method (#2141 third review). */
    private final GenericObjectPool<Chunk> outerPool = new GenericObjectPool<>();
    private final GenericObjectPool<Chunk> innerPool = new GenericObjectPool<>();
    private Chunk innerHeld;
    private final Part recursionShared = new Part();

    /**
     * A resetting pool holding four chunks, returned in a loop (#2141 review). Four, not five: a
     * return released later on the same thread carries that thread's whole clock, so only the last
     * return's reset going unreleased can show.
     */
    private final GenericObjectPool<Chunk> batchPool = new GenericObjectPool<>();

    private final GenericKeyedObjectPool<String, Chunk> keyedPool = new GenericKeyedObjectPool<>();
    private final SubclassedPool<Chunk> subclassedPool = new SubclassedPool<>();
    private final SoftReferenceObjectPool<Chunk> softPool = new SoftReferenceObjectPool<>();

    public PooledChunkBean() {
        pool.addObject(new Chunk());
        resettingPool.onReturn(chunk -> chunk.part.written = 0);
        resettingPool.addObject(new Chunk());
        otherPool.onReturn(chunk -> shared.written = 0);
        idleResettingPool.onIdle(chunk -> chunk.part.written = 0);
        idleResettingPool.addObject(new Chunk());
        resettingKeyedPool.onReturn(chunk -> chunk.part.written = 0);
        resettingKeyedPool.addObject("k", new Chunk());
        GenericObjectPool<Chunk> reachedThroughInterface = new GenericObjectPool<>();
        reachedThroughInterface.onReturn(chunk -> chunk.part.written = 0);
        reachedThroughInterface.addObject(new Chunk());
        resettingInterfacePool = reachedThroughInterface;
        batchPool.onReturn(chunk -> chunk.part.written = 0);
        batchOfFivePool.onReturn(chunk -> chunk.part.written = 0);
        for (int i = 0; i < 5; i++) {
            batchOfFivePool.addObject(new Chunk());
        }
        outerPool.addObject(new Chunk());
        innerPool.addObject(new Chunk());
        outerPool.onReturn(chunk -> {
            Chunk inner = innerHeld;
            if (inner != null) {
                innerHeld = null;
                giveBackThrough(inner, innerPool);
            }
            recursionShared.written = 0;
        });
        for (int i = 0; i < 4; i++) {
            batchPool.addObject(new Chunk());
        }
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

    /** Borrows from the keyed pool whose passivate step clears the part, uses it, returns it. */
    public void useThroughResettingKeyedPool() {
        Chunk chunk = resettingKeyedPool.borrowObject("k");
        if (chunk != null) {
            Part part = chunk.part;
            part.written = part.written + 1;
            resettingKeyedPool.returnObject("k", chunk);
        }
    }

    /** Borrows through the interface from a pool whose passivate step clears the part, uses it, returns it. */
    public void useThroughResettingInterface() {
        Chunk chunk = resettingInterfacePool.borrowObject();
        if (chunk != null) {
            Part part = chunk.part;
            part.written = part.written + 1;
            resettingInterfacePool.returnObject(chunk);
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

    /** @return the idle-resetting pool's chunk, or {@code null} while another thread holds it */
    public Chunk borrowFromIdleResetting() {
        return idleResettingPool.borrowObject();
    }

    /** @param chunk the chunk {@link #borrowFromIdleResetting} lent, given back */
    public void giveBackToIdleResetting(Chunk chunk) {
        idleResettingPool.returnObject(chunk);
    }

    /** @return every chunk the batch pool will lend now, {@code null} where it had none */
    public Chunk[] borrowBatch() {
        Chunk[] held = new Chunk[4];
        for (int i = 0; i < held.length; i++) {
            held[i] = batchPool.borrowObject();
        }
        return held;
    }

    /**
     * Gives {@code held} back one after another from one instruction, with no field access between
     * the returns, while each passivate step clears the chunk it gets (#2141 review).
     *
     * @param held what {@link #borrowBatch} lent
     */
    public void giveBackBatch(Chunk[] held) {
        GenericObjectPool<Chunk> pool = batchPool;
        for (Chunk chunk : held) {
            if (chunk != null) {
                pool.returnObject(chunk);
            }
        }
    }

    /** Borrows all five chunks of the five-chunk pool, uses each, gives them back from one instruction. */
    public void useAllOfTheFiveChunkPool() {
        Chunk[] held = new Chunk[5];
        for (int i = 0; i < held.length; i++) {
            held[i] = batchOfFivePool.borrowObject();
            usePart(held[i]);
        }
        GenericObjectPool<Chunk> pool = batchOfFivePool;
        for (Chunk chunk : held) {
            if (chunk != null) {
                pool.returnObject(chunk);
            }
        }
    }

    /** Borrows one chunk of the five-chunk pool, the last one given back, uses it, gives it back. */
    public void useOneOfTheFiveChunkPool() {
        Chunk chunk = batchOfFivePool.borrowObject();
        usePart(chunk);
        if (chunk != null) {
            batchOfFivePool.returnObject(chunk);
        }
    }

    /**
     * Gives {@code chunk} back to {@code to}; the outer pool's passivate step calls this again for
     * the inner chunk, so the method is on the stack twice, at the same instruction.
     *
     * @param chunk the chunk to give back
     * @param to    the pool it came from
     */
    public void giveBackThrough(Chunk chunk, GenericObjectPool<Chunk> to) {
        to.returnObject(chunk);
    }

    /**
     * Borrows a chunk from each pool and gives the outer one back; the outer pool's passivate step
     * gives the inner one back from inside, then writes state no pool lends.
     */
    public void returnOuterWithInnerInside() {
        Chunk outer = outerPool.borrowObject();
        innerHeld = innerPool.borrowObject();
        if (outer != null) {
            giveBackThrough(outer, outerPool);
        }
    }

    /** Borrows the inner chunk, writes the state the outer passivate step writes, gives the chunk back. */
    public void borrowInnerAndTouchShared() {
        Chunk inner = innerPool.borrowObject();
        recursionShared.written = recursionShared.written + 1;
        if (inner != null) {
            innerPool.returnObject(inner);
        }
    }

    /** @param chunk the chunk whose part to read and write, with no lock; {@code null} is skipped */
    public static void usePart(Chunk chunk) {
        if (chunk != null) {
            Part part = chunk.part;
            part.written = part.written + 1;
        }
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
