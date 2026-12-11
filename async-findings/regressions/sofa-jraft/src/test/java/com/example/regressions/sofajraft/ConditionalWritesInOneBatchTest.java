package com.example.regressions.sofajraft;

// caught-by #1916: INVARIANT

import com.example.regressions.usefulness.Usefulness;
import com.alipay.sofa.jraft.rhea.client.RheaKVStore;
import com.alipay.sofa.jraft.rhea.storage.StorageType;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static com.example.regressions.sofajraft.Cluster.bytes;
import static com.example.regressions.sofajraft.Cluster.string;
import static com.example.regressions.sofajraft.Runs.causeChain;
import static com.example.regressions.sofajraft.Runs.config;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SOFAJRaft RheaKV 1.4.1 on RocksDB, the default storage: the raft state machine hands
 * consecutive operations of one kind to the store as one batch, and {@code RocksRawKVStore}
 * answers every {@code compareAndPut}, {@code putIfAbsent} and {@code getAndPut} of a batch from one
 * {@code multiGet} taken before any of them is applied. Several callers of one conditional write
 * on one key are told they won (async-findings report 79, #1916; with 8 threads the report saw
 * several {@code compareAndPut} winners on 41 to 47 of 50 keys, and replicas that differ on 47 to
 * 72 of 100).
 *
 * <p>Three nodes and one client in this JVM on loopback. Each round, 8 workers sharing the client
 * line up at a rendezvous and make the same conditional write on a key of their own round: move it
 * from {@code "free"} to their name, create it, or swap it from {@code "start"}. The invariant is
 * that exactly one caller wins each key: one {@code compareAndPut} returns true, one
 * {@code putIfAbsent} returns null, one {@code getAndPut} returns {@code "start"}. The twin runs
 * the same workload on a cluster with {@code StorageType.Memory}, whose store applies a batch one
 * operation at a time, and asserts one winner in each of the 30 rounds and, for
 * {@code compareAndPut} and {@code putIfAbsent}, the winner's value stored.
 */
class ConditionalWritesInOneBatchTest {

    private static final int THREADS = 8;
    private static final int ROUNDS = 30;

    private static Cluster rocks;
    private static Cluster memory;

    /** One kind of conditional write: how a key is prepared, and whether a call won it. */
    private enum Op {
        COMPARE_AND_PUT("compareAndPut") {
            @Override
            void seed(RheaKVStore kv, String key) {
                kv.bPut(key, bytes("free"));
            }

            @Override
            boolean wins(RheaKVStore kv, String key, String me) {
                return kv.bCompareAndPut(key, bytes("free"), bytes(me));
            }
        },
        PUT_IF_ABSENT("putIfAbsent") {
            @Override
            void seed(RheaKVStore kv, String key) {
                // absent until the round
            }

            @Override
            boolean wins(RheaKVStore kv, String key, String me) {
                return kv.bPutIfAbsent(key, bytes(me)) == null;
            }
        },
        GET_AND_PUT("getAndPut") {
            @Override
            void seed(RheaKVStore kv, String key) {
                kv.bPut(key, bytes("start"));
            }

            @Override
            boolean wins(RheaKVStore kv, String key, String me) {
                return "start".equals(string(kv.bGetAndPut(key, bytes(me))));
            }

            @Override
            boolean winnerStored() {
                return false; // every caller writes; the last one applied stays
            }
        };

        final String call;

        Op(String call) {
            this.call = call;
        }

        abstract void seed(RheaKVStore kv, String key);

        abstract boolean wins(RheaKVStore kv, String key, String me);

        boolean winnerStored() {
            return true;
        }
    }

    @BeforeAll
    static void start() throws Exception {
        rocks = Cluster.start(StorageType.RocksDB);
        memory = Cluster.start(StorageType.Memory);
    }

    @AfterAll
    static void stop() {
        if (rocks != null) {
            rocks.close();
        }
        if (memory != null) {
            memory.close();
        }
    }

    /** Runs the rounds and returns how many rounds checked their winner. */
    private static int run(Cluster cluster, Op op) throws Throwable {
        RheaKVStore kv = cluster.store();
        String prefix = cluster.storage() + "-" + op.call + "-";
        for (int r = 0; r < ROUNDS; r++) {
            op.seed(kv, prefix + r);
        }
        AtomicInteger bodies = new AtomicInteger();
        AtomicInteger checked = new AtomicInteger();
        Map<Integer, Map<String, Boolean>> winners = new ConcurrentHashMap<>();
        Usefulness.run(config(THREADS, ROUNDS).build(), () -> {
            int body = bodies.getAndIncrement();
            int round = body / THREADS;
            String key = prefix + round;
            String me = "worker" + body;
            Map<String, Boolean> won = winners.computeIfAbsent(round, r -> new ConcurrentHashMap<>());
            Usefulness.meet();
            if (op.wins(kv, key, me)) {
                won.put(me, Boolean.TRUE);
            }
            Usefulness.meet(); // every call of the round has returned
            if (body % THREADS == 0) {
                if (won.size() != 1) {
                    throw new AssertionError(won.size() + " of " + THREADS + " " + op.call
                            + " callers won key " + key + ": " + won.keySet());
                }
                String winner = won.keySet().iterator().next();
                String stored = string(kv.bGet(key));
                if (op.winnerStored() && !Objects.equals(winner, stored)) {
                    throw new AssertionError(key + " holds " + stored + ", not its winner " + winner);
                }
                checked.incrementAndGet();
            }
        });
        return checked.get();
    }

    private static void assertSeveralWinners(Op op) {
        Throwable thrown = assertThrows(Throwable.class, () -> run(rocks, op));
        String chain = causeChain(thrown);
        assertTrue(chain.matches("(?s).*[2-8] of 8 " + op.call + " callers won key .*"), chain);
    }

    @Test
    @Tag("async-finding-1916")
    void severalCompareAndPutCallersWinOneKeyOnRocksDb() {
        assertSeveralWinners(Op.COMPARE_AND_PUT);
    }

    @Test
    @Tag("async-finding-1916")
    void severalPutIfAbsentCallersCreateOneKeyOnRocksDb() {
        assertSeveralWinners(Op.PUT_IF_ABSENT);
    }

    @Test
    @Tag("async-finding-1916")
    void severalGetAndPutCallersSeeTheSameOldValueOnRocksDb() {
        assertSeveralWinners(Op.GET_AND_PUT);
    }

    @Test
    void oneCompareAndPutCallerWinsEachKeyOnMemoryStorage() throws Throwable {
        assertEquals(ROUNDS, run(memory, Op.COMPARE_AND_PUT));
    }

    @Test
    void onePutIfAbsentCallerCreatesEachKeyOnMemoryStorage() throws Throwable {
        assertEquals(ROUNDS, run(memory, Op.PUT_IF_ABSENT));
    }

    @Test
    void oneGetAndPutCallerSeesTheOldValueOnMemoryStorage() throws Throwable {
        assertEquals(ROUNDS, run(memory, Op.GET_AND_PUT));
    }
}
