package com.example.regressions.integrationjdbc;

// caught-by #1900: INVARIANT

import org.h2.jdbcx.JdbcConnectionPool;
import org.junit.jupiter.api.Test;
import org.springframework.integration.jdbc.lock.JdbcLockRegistry;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.AsyncTestRunner;

import java.util.ArrayList;
import java.util.ConcurrentModificationException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Lock;

import static com.example.regressions.integrationjdbc.Runs.causeChain;
import static com.example.regressions.integrationjdbc.Runs.config;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Spring Integration JDBC 7.2.0 {@code JdbcLockRegistry}: a {@code Lock} a component obtained before
 * {@code expireUnusedOlderThan} evicted it still locks once anyone has obtained the same key again,
 * so two threads of one node hold one lock at once, and when one of them unlocks, another node takes
 * the lock while the other still holds it (async-findings report 61, #1900; not reported upstream).
 * {@code JdbcLock.doLock} refuses an evicted lock only when the cache has no entry for its key; the
 * evicted object and the fresh one share the registry's client id, so the database row accepts both,
 * and either one's {@code unlock} deletes it. The report saw this in 3 of 3 runs of the plain program
 * and in 11 of 11 runs of its 800-body probe.
 *
 * <p>Each round two workers share one key of their own on an embedded H2 database with two
 * registries, two nodes. The keeper obtains the lock; the newcomer runs the cache cleanup, as a
 * scheduled housekeeping job would, and obtains the same key; then the keeper and the newcomer call
 * {@code tryLock()} one after the other. The invariant: at most one thread holds the lock, and no
 * other node can take it while one does. The twin runs the same cleanup, but the keeper obtains its
 * {@code Lock} right before it locks, as the eviction message asks ("Obtain a fresh one"), so both
 * threads get the same object: exactly one holds it, the other node is refused while it does and
 * takes it once it is released.
 */
class EvictedLockTest {

    private static final int ROUNDS = 20;

    /** One key per round, and what its two workers saw. */
    private static final class Round {
        final String key;
        volatile Lock kept;
        volatile boolean keeperHolds;
        volatile boolean newcomerHolds;
        volatile Lock newcomerLock;
        volatile String newcomerUnlockFailure;

        Round(int index) {
            key = "invoice-" + index;
        }
    }

    private static void run(boolean obtainRightBeforeLocking) throws Throwable {
        JdbcConnectionPool database = Nodes.database("evicted" + obtainRightBeforeLocking);
        try {
            JdbcLockRegistry thisNode = Nodes.node(database);
            JdbcLockRegistry otherNode = Nodes.node(database);
            AtomicInteger bodies = new AtomicInteger();
            Map<Integer, Round> rounds = new ConcurrentHashMap<>();
            AsyncTestRunner.run(config(2, ROUNDS).build(), () -> {
                int body = bodies.getAndIncrement();
                int index = body / 2;
                boolean keeper = body % 2 == 0;
                Round round = rounds.computeIfAbsent(index, Round::new);
                if (keeper) {
                    round.kept = thisNode.obtain(round.key); // a component keeps the Lock it was given
                }
                AsyncTestContext.rendezvous();
                if (!keeper) {
                    thisNode.expireUnusedOlderThan(0); // the periodic cache cleanup
                    round.newcomerLock = thisNode.obtain(round.key);
                }
                AsyncTestContext.rendezvous(); // the cleanup has run and the key is cached again
                Lock keeperLock = null;
                if (keeper) {
                    keeperLock = obtainRightBeforeLocking ? thisNode.obtain(round.key) : round.kept;
                    round.keeperHolds = keeperLock.tryLock();
                }
                AsyncTestContext.rendezvous();
                if (!keeper) {
                    round.newcomerHolds = round.newcomerLock.tryLock();
                }
                AsyncTestContext.rendezvous(); // both have tried
                List<String> broken = new ArrayList<>();
                Lock remote = null;
                boolean remoteHolds = false;
                if (keeper) {
                    remote = otherNode.obtain(round.key);
                    boolean both = round.keeperHolds && round.newcomerHolds;
                    if (both) {
                        keeperLock.unlock(); // the keeper leaves its critical section first
                        round.keeperHolds = false;
                    }
                    if (round.keeperHolds || round.newcomerHolds) {
                        remoteHolds = remote.tryLock();
                    }
                    if (both) {
                        broken.add("2 threads of one node held lock " + round.key + " at once in round " + index
                                + (remoteHolds ? ", and after one unlocked another node took it while the other still held it"
                                        : ""));
                    } else if (!round.keeperHolds && !round.newcomerHolds) {
                        broken.add("no thread got lock " + round.key + " in round " + index);
                    } else if (remoteHolds) {
                        broken.add("another node took lock " + round.key + " while a thread of this node held it in round "
                                + index);
                    }
                    if (round.keeperHolds) {
                        keeperLock.unlock();
                    }
                }
                AsyncTestContext.rendezvous();
                if (!keeper && round.newcomerHolds) {
                    try {
                        round.newcomerLock.unlock();
                    } catch (ConcurrentModificationException released) {
                        // JdbcLock.unlock found the row gone or another node's; a broken round expects it
                        round.newcomerUnlockFailure = released.getMessage();
                    }
                }
                AsyncTestContext.rendezvous(); // every thread of this node has let go
                if (keeper) {
                    if (remoteHolds) {
                        remote.unlock();
                    } else if (round.newcomerUnlockFailure != null) {
                        broken.add("the newcomer's unlock of " + round.key + " failed in round " + index + ": "
                                + round.newcomerUnlockFailure);
                    } else if (broken.isEmpty()) {
                        if (!remote.tryLock()) {
                            broken.add("another node could not take lock " + round.key + " after it was released in round "
                                    + index);
                        } else {
                            remote.unlock();
                        }
                    }
                    rounds.remove(index);
                    if (!broken.isEmpty()) {
                        throw new AssertionError(String.join("; ", broken));
                    }
                }
            });
        } finally {
            database.dispose();
        }
    }

    @Test
    void aLockKeptAcrossTheCacheCleanupIsHeldTwiceAndTakenByAnotherNode() {
        Throwable thrown = assertThrows(Throwable.class, () -> run(false));
        String chain = causeChain(thrown);
        assertTrue(chain.contains("2 threads of one node held lock")
                && chain.contains("another node took it while the other still held it"), chain);
    }

    @Test
    void aLockObtainedRightBeforeLockingHasOneHolderAcrossTheCacheCleanup() throws Throwable {
        run(true);
    }
}
