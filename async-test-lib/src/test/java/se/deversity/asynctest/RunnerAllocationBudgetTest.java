package se.deversity.asynctest;

import org.junit.jupiter.api.Test;
import org.junit.platform.testkit.engine.EngineTestKit;
import org.junit.platform.testkit.engine.Events;

import se.deversity.asynctest.diagnostics.HappensBefore;
import se.deversity.asynctest.diagnostics.RaceConditionDetector;
import se.deversity.asynctest.diagnostics.SharedCollectionDetector;
import se.deversity.asynctest.telemetry.TelemetryRegistry;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.junit.platform.engine.discovery.DiscoverySelectors.selectClass;

/**
 * The inner-loop half of the performance contract: how much heap one {@code @AsyncTest} run
 * with every detector enabled is allowed to allocate per body execution.
 *
 * <p><strong>Why allocation, and why a ceiling.</strong> Wall-clock on a shared CI runner
 * varies by more than any regression this library would want to catch, so it is measured in
 * {@code load-tests/} and compared nightly, never asserted. Allocation is what the runner and
 * the detectors control directly, it is the cost a consumer pays on every invocation of every
 * stress test, and it is stable enough across machines to gate: the measurement below is the
 * JVM-wide {@code getTotalThreadAllocatedBytes()} delta around one engine run, divided by the
 * number of body executions. A detector that starts allocating per access, or a runner change
 * that boxes on the hot path, moves this number by integer factors; JIT and OS differences move
 * it by fractions.
 *
 * <p><strong>Two bodies.</strong> The empty body prices the harness: the runner, the rounds and
 * every detector's setup and analysis, with nothing recorded. It cannot see a record path, so an
 * allocation added to one passes it (#752). The recording body prices the record paths that are
 * meant to cost nothing, or close to it, per access once warm: {@code SelfGuard}'s lockset probe,
 * round window and {@link HappensBefore} stamp, reached through {@link SharedCollectionDetector},
 * and the volatile-read acquire the agent's load hook runs on the accessing
 * thread. It drives the first 1,024 times per execution and the second 512 times, so a few bytes
 * more per access move its cost by tens of kilobytes. The paths that store every access by design,
 * {@link RaceConditionDetector}'s field records (a volatile field among them) and the agent's
 * field events ({@link TelemetryRegistry#recordAccess}) drained through the bridge into the run's
 * atomicity detector, run a fixed few times per execution, together with a {@link HappensBefore}
 * release and acquire, so that they are on the measured path without drowning out the rest. No
 * agent is attached: the hooks are called the way the woven call sites call them.
 *
 * <p><strong>How the ceilings were set.</strong> Red first: the ceiling was 1 byte, the failure
 * message printed the measured cost, and the ceiling was set with a stated margin over the
 * highest reading, so a JDK or runner change cannot trip it while a per-access allocation
 * regression still does. When one fails, the message carries the fresh measurement; re-derive
 * the ceiling the same way and say so in the commit, do not just raise it to the number that
 * made the run green.
 *
 * <p>Runs through {@link EngineTestKit} like the other meta-tests, hence {@link E2E}: every CI
 * leg runs the e2e tier, so this holds on every JDK and operating system CI builds on.
 */
@E2E
class RunnerAllocationBudgetTest {

    /** 4 threads x 50 invocations, so one run is 200 body executions. */
    static final int THREADS = 4;
    static final int INVOCATIONS = 50;

    /**
     * Bytes per body execution with every detector enabled, including the runner's per-round
     * and per-run overhead amortised over the 200 executions. Measured 2026-08-15 on JDK 21,
     * Windows 11, after one warmup run, three times: 25,985 / 26,013 / 26,599 bytes (spread
     * 2.4%, from a 1-byte ceiling's failure message). 80,000 is 3.0x the highest reading.
     */
    static final long CEILING_BYTES_PER_EXECUTION = 80_000L;

    /**
     * Loop iterations per execution of the recording body; each makes two {@code SelfGuard}
     * accesses and one volatile read's acquire.
     */
    static final int ITERATIONS = 512;

    /** Runs of each body before measuring, for class loading and compilation. */
    static final int WARMUPS = 2;

    /** Measured runs of each body; the least of them counts. */
    static final int MEASURED = 3;

    /**
     * Bytes per body execution the recording body allocates beyond the empty body, each the least
     * of {@value #MEASURED} runs after {@value #WARMUPS} warmup runs of both, in one JVM.
     *
     * <p>Measured 2026-09-27 on Windows 11 from a 1-byte ceiling's failure message, one JVM per
     * reading, after #812 took the detectors' own bookkeeping off the {@code SharedCollectionDetector}
     * path: JDK 26 17,540 / 17,836 / 17,794 / 17,535 / 17,062 / 17,809; JDK 21 15,835 / 16,718 /
     * 17,134 / 15,206 / 16,164 / 16,658; JDK 24 18,203 / 17,752; with JaCoCo, as CI runs it, JDK 26
     * 17,174 / 17,203 and JDK 21 15,221 / 16,752; held to two processors, JDK 26 12,830 / 12,353 and
     * JDK 21 10,897 / 11,030. What is left is mostly {@link HappensBefore}'s clock joins. Before
     * #812 the same body read 88,203 to 91,227: a key, a capturing lambda and a boxed thread id on
     * every access, 72 bytes, which forced a margin that a 16-byte regression passed.
     *
     * <p>25,000 is 1.37x the highest reading, 6,797 bytes above it, and the regression it has to
     * catch is small per access: one 16-byte object per {@code SelfGuard} access or stamp (1,024
     * per execution) adds 16,384, which the lowest reading, 10,897, turns into 27,281, still red.
     * One of 24 bytes per volatile read acquired (512 per execution, 12,288) is red wherever four
     * or more processors ran the body, whose lowest reading is 15,206; held to two it takes 32
     * bytes. A 16-byte object kept per {@code SelfGuard.noteAccess} call measured 33,808 on JDK 26
     * and 32,217 on JDK 21, and 27,684 and 27,612 held to two processors, all red, while the empty
     * body's test stayed green.
     *
     * <p>The difference, rather than the recording body alone, is asserted because the empty
     * body's own cost moves with the JDK and the processor count (32,168 to 38,134 bytes on JDK 21,
     * 37,743 to 42,711 on JDK 26 in the same runs) and says nothing about the record paths. The
     * least of the runs is taken because a collection or a late compilation only ever adds to a
     * run, while a per-access allocation adds to every run.
     */
    static final long RECORDING_CEILING_BYTES_PER_EXECUTION = 25_000L;

    @Test
    void oneAllDetectorRunStaysUnderTheAllocationCeiling() {
        var bean = allocationBean();

        // Warmup: class loading, detector registry construction and JIT are one-time costs
        // that are not the contract; the second run is the steady state a consumer pays.
        run(EmptyBodyAllDetectors.class);

        long before = bean.getTotalThreadAllocatedBytes();
        Events events = run(EmptyBodyAllDetectors.class);
        long after = bean.getTotalThreadAllocatedBytes();

        assertEquals(0, events.failed().count(), "the empty body must not fail; the measurement "
                + "is meaningless otherwise");
        long executions = (long) THREADS * INVOCATIONS;
        long perExecution = (after - before) / executions;

        assertTrue(perExecution <= CEILING_BYTES_PER_EXECUTION,
                "One all-detector @AsyncTest run allocated " + perExecution + " bytes per body "
                        + "execution (" + (after - before) + " bytes over " + executions
                        + " executions), above the ceiling of " + CEILING_BYTES_PER_EXECUTION
                        + ". Either a detector or the runner started allocating on the per-access "
                        + "path, or the ceiling needs re-deriving (measure, then set ~3x; see the "
                        + "class javadoc).");
    }

    @Test
    void recordingThroughTheCommonPathsStaysUnderItsAllocationCeiling() {
        var bean = allocationBean();
        // What AsyncTestAgent.premain does, so the runner bridges the agent's field events into
        // each run's atomicity detector and the drain thread's share is part of the measurement.
        TelemetryRegistry.start();
        List<Long> empty = new ArrayList<>();
        List<Long> recording = new ArrayList<>();
        try {
            for (int i = 0; i < WARMUPS; i++) {
                run(EmptyBodyAllDetectors.class);
                run(RecordingBodyAllDetectors.class);
            }
            for (int i = 0; i < MEASURED; i++) {
                empty.add(perExecution(bean, EmptyBodyAllDetectors.class));
                recording.add(perExecution(bean, RecordingBodyAllDetectors.class));
            }
        } finally {
            TelemetryRegistry.stop();
        }
        long recordCost = recording.stream().mapToLong(Long::longValue).min().orElseThrow()
                - empty.stream().mapToLong(Long::longValue).min().orElseThrow();

        assertTrue(recordCost <= RECORDING_CEILING_BYTES_PER_EXECUTION,
                "Recording through the common paths allocated " + recordCost + " bytes per body "
                        + "execution beyond the empty body (recording " + recording + ", empty "
                        + empty + ", the least of each counts), above the ceiling of "
                        + RECORDING_CEILING_BYTES_PER_EXECUTION + ". Something on the SelfGuard, "
                        + "HappensBefore, RaceConditionDetector or agent field-event path started "
                        + "allocating per access, or the ceiling needs re-deriving (measure with a "
                        + "1-byte ceiling on each JDK CI runs, then set it under the lowest reading plus "
                        + "16,384 with a stated margin over the highest; see "
                        + "RECORDING_CEILING_BYTES_PER_EXECUTION).");
    }

    /**
     * Bytes per body execution a body that gives an object back to a confirmed pool
     * {@value #POOL_RETURNS} times, with one field access inside each {@code returnObject} and one
     * after it, allocates beyond the recording body without those returns (#2141): the stack walks
     * that decide whether an access is inside the pool's call, and the release of the one inside
     * it, which the body checks happened, and what a return cost before them.
     *
     * <p>Measured 2026-12-18 on Windows 11 from a 1-byte ceiling's failure message, one JVM per
     * reading: JDK 27 77,628 / 77,743; JDK 25 86,643; JDK 21 105,913 / 105,981. JDK 26, a CI leg, was
     * not measured locally. About 16,000 of that on JDK 21 is the walk on past a method frame that
     * moved on, which tells a recursion through a factory callback from a return that ended. The
     * same body with a whole-stack walk added to each decision read 118,894 on JDK 27, 134,467 on
     * JDK 25 and 161,525 on JDK 21.
     *
     * <p>120,000 is 1.13x the highest reading, 14,019 bytes above it. A decision that walks the whole
     * stack again is red on JDK 21 and 25 (and 26, between them); on JDK 27 it reads 118,894 and
     * passes, so the older JDKs' legs are the ones that catch it. The walks never read more than 64
     * frames, which this body's stack does not reach, so removing that cap alone is not seen here.
     */
    static final long POOL_RETURN_CEILING_BYTES_PER_EXECUTION = 120_000L;

    /** Returns to a pool per execution of the pool body. */
    static final int POOL_RETURNS = 16;

    @Test
    void returningToAPoolStaysUnderItsAllocationCeiling() {
        var bean = allocationBean();
        TelemetryRegistry.start();
        List<Long> recording = new ArrayList<>();
        List<Long> returning = new ArrayList<>();
        try {
            for (int i = 0; i < WARMUPS; i++) {
                run(RecordingBodyAllDetectors.class);
                run(PoolReturnBodyAllDetectors.class);
            }
            for (int i = 0; i < MEASURED; i++) {
                recording.add(perExecution(bean, RecordingBodyAllDetectors.class));
                returning.add(perExecution(bean, PoolReturnBodyAllDetectors.class));
            }
        } finally {
            TelemetryRegistry.stop();
        }
        long returnCost = returning.stream().mapToLong(Long::longValue).min().orElseThrow()
                - recording.stream().mapToLong(Long::longValue).min().orElseThrow();

        assertTrue(returnCost <= POOL_RETURN_CEILING_BYTES_PER_EXECUTION,
                "Returning to a pool allocated " + returnCost + " bytes per body execution beyond the "
                        + "recording body (returning " + returning + ", recording " + recording
                        + ", the least of each counts), above the ceiling of "
                        + POOL_RETURN_CEILING_BYTES_PER_EXECUTION + ". AgentPoolHooks' stack walks "
                        + "after a return started costing more, or the ceiling needs re-deriving (see "
                        + "POOL_RETURN_CEILING_BYTES_PER_EXECUTION).");
    }

    /** {@return the bytes allocated JVM-wide per body execution over one run of {@code subject}} */
    private static long perExecution(com.sun.management.ThreadMXBean bean, Class<?> subject) {
        long before = bean.getTotalThreadAllocatedBytes();
        Events events = run(subject);
        long after = bean.getTotalThreadAllocatedBytes();
        assertEquals(0, events.failed().count(), subject.getSimpleName() + " must not fail; the "
                + "measurement is meaningless otherwise");
        return (after - before) / ((long) THREADS * INVOCATIONS);
    }

    private static com.sun.management.ThreadMXBean allocationBean() {
        AllocationBudgets.assumeMeasurable();
        var mx = ManagementFactory.getThreadMXBean();
        assumeTrue(mx instanceof com.sun.management.ThreadMXBean,
                "needs the HotSpot ThreadMXBean for per-thread allocation counters");
        var bean = (com.sun.management.ThreadMXBean) mx;
        assumeTrue(bean.isThreadAllocatedMemorySupported() && bean.isThreadAllocatedMemoryEnabled(),
                "thread allocation accounting is off on this JVM");
        return bean;
    }

    private static Events run(Class<?> subject) {
        return EngineTestKit.engine("junit-jupiter")
                .selectors(selectClass(subject))
                .execute()
                .testEvents();
    }

    /** The subject: every detector on, a body that does nothing, so the cost is the harness. */
    public static class EmptyBodyAllDetectors {
        @AsyncTest(threads = THREADS, invocations = INVOCATIONS, detectAll = true,
                failOn = FailOn.NONE)
        void empty() {
        }
    }

    /**
     * The subject: every detector on, a body that records through the common paths, so its cost
     * beyond the empty body's is what recording costs.
     */
    public static class RecordingBodyAllDetectors {

        /** The object the field records and the agent's events are about. */
        static final class Box {
            int value;
            volatile boolean ready;
        }

        /** The identifier the weaver passes for Box.ready, the declaring class's binary name (#2046). */
        static final String READY = Box.class.getName() + ".ready";

        // Fresh for every engine run, so no clock or tracked instance carries over from a warmup.
        final List<Integer> shared = new ArrayList<>();
        final Box box = new Box();
        final Object handOff = new Object();

        @AsyncTest(threads = THREADS, invocations = INVOCATIONS, detectAll = true,
                failOn = FailOn.NONE)
        void records() {
            SharedCollectionDetector collections = AsyncTestContext.sharedCollectionDetector();
            RaceConditionDetector races = AsyncTestContext.raceConditionDetector();
            long threadId = Thread.currentThread().threadId();
            HappensBefore.acquire(handOff);
            // The box's field accesses hold its own monitor, which both detectors see, so the run
            // reports nothing and the cost measured is recording's, not a report's.
            synchronized (box) {
                // What the weaver emits around a volatile read of Box.ready, before it and after it
                // with the value read, then before a plain read it marks as following that read.
                TelemetryRegistry.recordAccess(box, null, threadId, "Box.ready", false, true,
                        Integer.MIN_VALUE, false, false);
                TelemetryRegistry.volatileLoad(box, 1, READY);
                TelemetryRegistry.recordAccess(box, null, threadId, "Box.value", false, false,
                        Integer.MIN_VALUE, true, false);
                races.recordFieldRead(box, "ready");
                races.recordFieldRead(box, "value");
            }
            for (int i = 0; i < ITERATIONS; i++) {
                // Guarded, so the window never latches as shared and every access takes the whole
                // round path rather than the early return a finding allows.
                synchronized (shared) {
                    collections.recordRead(shared, "shared", "get");
                    collections.recordWrite(shared, "shared", "add");
                }
                // The hook the weaver emits after each volatile read: the field-clock lookup and
                // the acquire of the release whose value the read returned.
                TelemetryRegistry.volatileLoad(box, 1, READY);
            }
            // One publish per execution: a plain write, then the volatile write that releases it,
            // recorded by hand and by the agent's hook, then a release for the next acquirer.
            synchronized (box) {
                races.recordFieldWrite(box, "value");
                races.recordFieldWrite(box, "ready");
                TelemetryRegistry.recordAccess(box, null, threadId, "Box.ready", true, true,
                        Integer.MIN_VALUE, false, false);
                TelemetryRegistry.volatileStore(box, 1, READY);
            }
            HappensBefore.release(handOff);
        }
    }

    /**
     * The subject: the recording body, then {@value #POOL_RETURNS} returns to a pool named like
     * commons-pool2's, as the woven call site reports them, each with a field access inside the
     * pool's {@code returnObject} and one after it.
     */
    public static class PoolReturnBodyAllDetectors extends RecordingBodyAllDetectors {

        final Object pool = new com.example.fakepool.pool2.impl.GenericObjectPool();
        final Box pooled = new Box();

        @Override
        @AsyncTest(threads = THREADS, invocations = INVOCATIONS, detectAll = true,
                failOn = FailOn.NONE)
        void records() {
            super.records();
            long threadId = Thread.currentThread().threadId();
            for (int i = 0; i < POOL_RETURNS; i++) {
                HappensBefore.Stamp[] around = new HappensBefore.Stamp[2];
                com.example.fakepool.pool2.impl.GenericObjectPool.onReturn(() -> {
                    around[0] = HappensBefore.current();
                    TelemetryRegistry.recordAccess(pooled, null, threadId, "Box.value", true, false,
                            Integer.MIN_VALUE, false, false);
                    around[1] = HappensBefore.current();
                });
                synchronized (pooled) {
                    // As a woven call site: the hook, then the pool's call as the very next instruction.
                    // One line: JaCoCo puts a probe between two lines when the second one calls a
                    // method, which would move the call off the hook's index plus 3.
                    TelemetryRegistry.ownershipOffered(pooled, pool); com.example.fakepool.pool2.impl.GenericObjectPool.returnObject();
                    TelemetryRegistry.recordAccess(pooled, null, threadId, "Box.value", false, false,
                            Integer.MIN_VALUE, false, false);
                }
                if (around[0] == around[1]) {
                    throw new AssertionError("the access inside passivateObject released nothing: the "
                            + "body no longer measures the path it is for");
                }
            }
        }
    }
}
