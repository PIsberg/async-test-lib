package com.example.regressions.lmdbjava;

// caught-by #1991: INVARIANT

import org.junit.jupiter.api.Test;
import org.lmdbjava.Env;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.AsyncTestRunner;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Comparator;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static com.example.regressions.lmdbjava.Runs.causeChain;
import static com.example.regressions.lmdbjava.Runs.config;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * lmdbjava 0.9.3: {@code Env.close()} guards the native close with a plain {@code boolean}
 * ({@code if (closed) return; closed = true; LIB.mdb_env_close(ptr);}), so two threads closing one
 * Env can both read {@code false} and both call {@code mdb_env_close}, which frees the environment
 * twice (async-findings report 132, #1991). The Javadoc promises the call "will silently return if
 * already closed". The report saw it for 2 of 90,000 Envs with 8 threads in plain runs.
 *
 * <p>Each round opens one Env under {@code target/}, and 2 workers call {@code close()} on it at
 * once. The invariant: every Env reaches {@code mdb_env_close} exactly once, counted by
 * {@link NativeCloses}, which swallows a second call so the test JVM survives it. A plain race
 * between the read and the write of {@code closed} is a few nanoseconds wide, so the run uses the
 * controlled schedule: the agent's field weaving makes both accesses scheduling points, and the
 * seed decides whether a second worker reads {@code closed} before the first one writes it. That
 * happened in 21 of 400 rounds with 2 workers (6 of 400 with 4), so the buggy run stops within
 * its first few dozen rounds; its cap of 1,000 rounds leaves a miss chance below 1 in 10^20.
 *
 * <p>The twin makes every worker close the Env inside {@code synchronized (env)}, the lock the
 * report's patch put on {@code close()}; it checks that each of its 300 rounds closed the Env
 * exactly once and that both workers made their call. At 21 in 400, 300 unguarded rounds would
 * have shown a double close with a chance above 1 - 10^-6.
 */
class ConcurrentEnvCloseTest {

    private static final int THREADS = 2;
    /** At most this many rounds for the buggy run; it stops at the first double close. */
    private static final int BUGGY_ROUNDS = 1_000;
    private static final int TWIN_ROUNDS = 300;
    private static final Path ROOT = Paths.get("target", "envs");

    static {
        NativeCloses.install();
    }

    private static Env<ByteBuffer> open(String name, int round) {
        File dir = ROOT.resolve(name + "-" + round).toFile();
        if (!dir.mkdirs() && !dir.isDirectory()) {
            throw new IllegalStateException("cannot create " + dir);
        }
        return Env.create().setMapSize(1 << 20).open(dir);
    }

    private static void delete(String name, int round) {
        Path dir = ROOT.resolve(name + "-" + round);
        try (Stream<Path> files = Files.walk(dir)) {
            files.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        } catch (IOException e) {
            // best effort: target/ is cleaned by the next mvn clean
        }
    }

    /** Runs the rounds and returns how many of them were checked. */
    private static int run(String name, int rounds, boolean serialized) throws Throwable {
        AtomicInteger bodies = new AtomicInteger();
        AtomicInteger closeCalls = new AtomicInteger();
        AtomicInteger checked = new AtomicInteger();
        // The next round's Env is opened by the last body of a round, so no worker opens one
        // while another waits for it.
        AtomicReference<Env<ByteBuffer>> current = new AtomicReference<>(open(name, 0));
        try {
            AsyncTestRunner.run(config(THREADS, rounds).controlledSchedule(true).build(), () -> {
                int body = bodies.getAndIncrement();
                int round = body / THREADS;
                Env<ByteBuffer> env = current.get();
                AsyncTestContext.rendezvous();
                if (serialized) {
                    synchronized (env) {
                        env.close();
                    }
                } else {
                    env.close();
                }
                closeCalls.incrementAndGet();
                AsyncTestContext.rendezvous();
                if (body % THREADS == 0) {
                    int calls = closeCalls.getAndSet(0);
                    int nativeCloses = NativeCloses.of(env);
                    delete(name, round);
                    current.set(open(name, round + 1));
                    if (nativeCloses > 1) {
                        throw new AssertionError("round " + round + ": " + calls + " Env.close() calls reached the native"
                                + " mdb_env_close more than once, " + nativeCloses + " times");
                    }
                    if (nativeCloses != 1 || calls != THREADS) {
                        throw new AssertionError("round " + round + ": " + calls + " of " + THREADS
                                + " Env.close() calls made, " + nativeCloses + " native closes");
                    }
                    checked.incrementAndGet();
                }
            });
        } finally {
            current.get().close();
        }
        return checked.get();
    }

    @Test
    void concurrentClosesReachTheNativeCloseTwice() {
        Throwable thrown = assertThrows(Throwable.class, () -> run("plain", BUGGY_ROUNDS, false));
        String chain = causeChain(thrown);
        // Which round showed it, so a run that needed many rounds is visible in the log.
        System.out.println("ConcurrentEnvCloseTest: " + chain.lines().filter(l -> l.contains("round ")).findFirst().orElse(chain));
        assertTrue(chain.contains("reached the native mdb_env_close more than once"), chain);
    }

    @Test
    void closesSerializedByALockReachTheNativeCloseOnce() throws Throwable {
        assertEquals(TWIN_ROUNDS, run("locked", TWIN_ROUNDS, true));
    }
}
