package com.example.agentfixture;

import com.example.unwoven.SharingPool;
import com.example.unwoven.SubclassedPool;
import com.example.unwoven.commons.pool2.ObjectPool;
import com.example.unwoven.commons.pool2.TrackedPool;
import com.example.unwoven.commons.pool2.impl.GenericKeyedObjectPool;
import com.example.unwoven.commons.pool2.impl.GenericObjectPool;
import com.example.unwoven.commons.pool2.impl.SoftReferenceObjectPool;
import java.util.ArrayList;
import java.util.List;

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

        /** Buffers a factory empties when the chunk comes back, as a connection's are (#2208). */
        final List<String> lines = new ArrayList<>();
        final StringBuilder text = new StringBuilder();
        final int[] counts = new int[1];
    }

    /** State no pool lends, written inside a pool's passivate step and by another thread (#2141). */
    public static final class Shared {
        int touched;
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
    private final Shared recursionShared = new Shared();
    private boolean countingRecursion;
    private boolean deepRecursion;
    private int returnedCount;

    /** A resetting pool of one chunk, used after a recursion left the thread unable to mark (#2141 fourth review). */
    private final GenericObjectPool<Chunk> afterRecursionPool = new GenericObjectPool<>();

    /** A confirmed pool and one that lends its one object to all, both reached through the interface. */
    private final ObjectPool<Chunk> confirmedThroughInterface;
    private final ObjectPool<Chunk> lendingToAll;
    private final Shared afterSharingReturn = new Shared();

    /** A confirmed pool whose step after the object is idle returns {@link #heldOne} to {@link #lendingToAll}. */
    private final GenericObjectPool<Chunk> idleReturningPool = new GenericObjectPool<>();
    private Chunk heldOne;

    /** A pool that lends to all, whose passivate step returns {@link #heldLent} to a confirmed pool. */
    private final SharingPool<Chunk> lendingAroundAReturn = new SharingPool<>();
    private final GenericObjectPool<Chunk> confirmedInside = new GenericObjectPool<>();
    private Chunk heldLent;
    private final Shared aroundShared = new Shared();

    /**
     * Six pools whose passivate steps nest returns five deep; the sixth return repeats the first's
     * instruction (#2141 fourth review).
     */
    private final List<GenericObjectPool<Chunk>> nestPools = new ArrayList<>();
    private final Chunk[] nestHeld = new Chunk[6];
    private final Shared nestShared = new Shared();

    /**
     * A resetting pool holding four chunks, returned in a loop (#2141 review). Four, not five: a
     * return released later on the same thread carries that thread's whole clock, so only the last
     * return's reset going unreleased can show.
     */
    private final GenericObjectPool<Chunk> batchPool = new GenericObjectPool<>();

    /** Pools that empty the chunk's buffers as it comes back, and only once it is idle again (#2208). */
    private final GenericObjectPool<Chunk> emptyingPool = new GenericObjectPool<>();
    private final GenericObjectPool<Chunk> idleEmptyingPool = new GenericObjectPool<>();

    private final GenericKeyedObjectPool<String, Chunk> keyedPool = new GenericKeyedObjectPool<>();
    private final SubclassedPool<Chunk> subclassedPool = new SubclassedPool<>();
    private final SoftReferenceObjectPool<Chunk> softPool = new SoftReferenceObjectPool<>();

    public PooledChunkBean() {
        pool.addObject(new Chunk());
        emptyingPool.onReturn(PooledChunkBean::empty);
        emptyingPool.addObject(new Chunk());
        idleEmptyingPool.onIdle(PooledChunkBean::empty);
        idleEmptyingPool.addObject(new Chunk());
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
        afterRecursionPool.onReturn(chunk -> chunk.part.written = 0);
        afterRecursionPool.addObject(new Chunk());
        GenericObjectPool<Chunk> confirmed = new GenericObjectPool<>();
        confirmed.onReturn(chunk -> chunk.part.written = 0);
        confirmed.addObject(new Chunk());
        confirmedThroughInterface = confirmed;
        SharingPool<Chunk> sharing = new SharingPool<>();
        sharing.onReturn(chunk -> afterSharingReturn.touched = 0);
        sharing.addObject(new Chunk());
        lendingToAll = sharing;
        idleReturningPool.addObject(new Chunk());
        idleReturningPool.onIdle(chunk -> {
            Chunk one = heldOne;
            heldOne = null;
            giveBackVia(lendingToAll, one);
        });
        confirmedInside.addObject(new Chunk());
        lendingAroundAReturn.addObject(new Chunk());
        lendingAroundAReturn.onReturn(chunk -> {
            Chunk lent = heldLent;
            heldLent = null;
            giveBackVia(confirmedInside, lent);
            aroundShared.touched = 0;
        });
        for (int level = 0; level < 6; level++) {
            GenericObjectPool<Chunk> pool = new GenericObjectPool<>();
            pool.addObject(new Chunk());
            int next = level + 1;
            if (next < 6) {
                pool.onReturn(chunk -> {
                    nest(next);
                    if (next == 1) {
                        nestShared.touched = 0;
                    }
                });
            }
            nestPools.add(pool);
        }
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
                if (deepRecursion) {
                    descend(70, inner, innerPool, this);
                } else if (countingRecursion) {
                    giveBackCounting(inner, innerPool);
                } else {
                    giveBackThrough(inner, innerPool);
                }
            }
            recursionShared.touched = 0;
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

    private static void empty(Chunk chunk) {
        chunk.lines.clear();
        chunk.text.setLength(0);
        chunk.text.append("header"); // setLength is not woven, an append is
        // Last: a release after it would carry its clock too, and hide that its own is missing.
        chunk.counts[0] = 0;
    }

    /** Borrows from the pool whose passivate step empties the buffers, fills them, returns the chunk (#2208). */
    public void fillThroughEmptyingPool() {
        Chunk chunk = emptyingPool.borrowObject();
        chunk.counts[0]++;
        chunk.lines.add("line");
        chunk.text.append("text");
        emptyingPool.returnObject(chunk);
    }

    /** {@link #fillThroughEmptyingPool} with a pool that empties them once the chunk is idle again (#2208). */
    public void fillThroughIdleEmptyingPool() {
        Chunk chunk = idleEmptyingPool.borrowObject();
        chunk.counts[0]++;
        chunk.lines.add("line");
        chunk.text.append("text");
        idleEmptyingPool.returnObject(chunk);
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

    /**
     * {@link #giveBackThrough} after a field write, so the inner call touches state before its return.
     *
     * @param chunk the chunk to give back
     * @param to    the pool it came from
     */
    public void giveBackCounting(Chunk chunk, GenericObjectPool<Chunk> to) {
        returnedCount++;
        to.returnObject(chunk);
    }

    /** {@link #returnOuterWithInnerInside} through {@link #giveBackCounting}. */
    public void returnOuterWithInnerInsideCounting() {
        countingRecursion = true;
        Chunk outer = outerPool.borrowObject();
        innerHeld = innerPool.borrowObject();
        if (outer != null) {
            giveBackCounting(outer, outerPool);
        }
    }

    /** {@link #returnOuterWithInnerInside} with the inner return made 70 frames above the outer one. */
    public void returnOuterWithInnerInsideDeep() {
        deepRecursion = true;
        returnOuterWithInnerInside();
    }

    private static void descend(int depth, Chunk chunk, GenericObjectPool<Chunk> to, PooledChunkBean bean) {
        if (depth == 0) {
            bean.giveBackThrough(chunk, to);
        } else {
            descend(depth - 1, chunk, to, bean);
        }
    }

    /** Borrows the one chunk of a resetting pool, writes its part, gives it back. */
    public void useAfterRecursion() {
        Chunk chunk = afterRecursionPool.borrowObject();
        usePart(chunk);
        if (chunk != null) {
            afterRecursionPool.returnObject(chunk);
        }
    }

    /**
     * Returns a chunk to a confirmed pool, then, from the same instruction and with no access in
     * between, the one object of a pool that lends it to all, whose passivate step writes shared state.
     */
    public void returnToAConfirmedPoolThenToALenderOfOne() {
        ObjectPool<Chunk> confirmed = confirmedThroughInterface;
        ObjectPool<Chunk> sharing = lendingToAll;
        Chunk lent = confirmed.borrowObject();
        Chunk one = sharing.borrowObject();
        giveBackVia(confirmed, lent);
        giveBackVia(sharing, one);
    }

    /** Borrows from the confirmed pool, writes the state the other pool's passivate step writes. */
    public void borrowFromTheConfirmedPoolAndTouch() {
        ObjectPool<Chunk> confirmed = confirmedThroughInterface;
        Chunk lent = confirmed.borrowObject();
        afterSharingReturn.touched = afterSharingReturn.touched + 1;
        giveBackVia(confirmed, lent);
    }

    /**
     * Returns a chunk to a confirmed pool whose step after the chunk is idle returns the one object of
     * a pool that lends to all, through the same instruction; that pool's passivate step writes shared
     * state.
     */
    public void returnToALenderOfOneFromAnIdleStep() {
        Chunk lent = idleReturningPool.borrowObject();
        heldOne = lendingToAll.borrowObject();
        giveBackVia(idleReturningPool, lent);
    }

    /** Borrows from the idle-returning pool, writes the state the other pool's passivate step writes. */
    public void borrowFromTheIdleReturningPoolAndTouch() {
        Chunk lent = idleReturningPool.borrowObject();
        afterSharingReturn.touched = afterSharingReturn.touched + 1;
        giveBackVia(idleReturningPool, lent);
    }

    /**
     * Returns the one object of a pool that lends to all; its passivate step returns a chunk to a
     * confirmed pool through the same instruction, then writes shared state.
     */
    public void returnToALenderOfOneWithAConfirmedReturnInside() {
        heldLent = confirmedInside.borrowObject();
        giveBackVia(lendingAroundAReturn, lendingAroundAReturn.borrowObject());
    }

    /** Borrows the confirmed pool's chunk, writes the state the outer passivate step writes. */
    public void borrowTheInsideChunkAndTouch() {
        Chunk lent = confirmedInside.borrowObject();
        aroundShared.touched = aroundShared.touched + 1;
        giveBackVia(confirmedInside, lent);
    }

    private static void giveBackVia(ObjectPool<Chunk> to, Chunk chunk) {
        if (chunk != null) {
            to.returnObject(chunk);
        }
    }

    /**
     * Gives back the chunk held at {@code level}. Levels 0 and 5 share one instruction and the
     * others have one each, so the sixth return repeats the first's instruction five returns deep.
     *
     * @param level which pool and chunk, 0 to 5
     */
    void nest(int level) {
        Chunk chunk = nestHeld[level];
        GenericObjectPool<Chunk> pool = nestPools.get(level);
        switch (level) {
            case 0, 5 -> pool.returnObject(chunk);
            case 1 -> pool.returnObject(chunk);
            case 2 -> pool.returnObject(chunk);
            case 3 -> pool.returnObject(chunk);
            default -> pool.returnObject(chunk);
        }
    }

    /** Borrows one chunk from each of the six nesting pools, then gives the first back. */
    public void nestFiveReturnsThenRepeatTheFirst() {
        for (int level = 0; level < 6; level++) {
            nestHeld[level] = nestPools.get(level).borrowObject();
        }
        nest(0);
    }

    /** Borrows the sixth chunk, writes the state the first pool's passivate step writes, gives it back. */
    public void borrowTheSixthAndTouch() {
        GenericObjectPool<Chunk> pool = nestPools.get(5);
        Chunk chunk = pool.borrowObject();
        nestShared.touched = nestShared.touched + 1;
        if (chunk != null) {
            pool.returnObject(chunk);
        }
    }

    /** Borrows the inner chunk, writes the state the outer passivate step writes, gives the chunk back. */
    public void borrowInnerAndTouchShared() {
        Chunk inner = innerPool.borrowObject();
        recursionShared.touched = recursionShared.touched + 1;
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
