package se.deversity.asynctest.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.example.agentfixture.SwappingPublisher;
import com.example.agentfixture.SwappingPublisher.Via;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.AsyncTest;

/**
 * {@link AbandonedDrainWeavingTest} with a drain that takes its work off through a swap (#2105): a
 * {@code compareAndSet} loop, and {@code updateAndGet}, and two whose counter is an {@code int} field
 * an {@code AtomicIntegerFieldUpdater} moves, taken by {@code addAndGet} and by {@code updateAndGet}, and
 * two whose counter is a {@code long}: an {@code AtomicLong} taken by {@code addAndGet}, and a field an
 * {@code AtomicLongFieldUpdater} moves, taken by {@code updateAndGet}. Before #2105 none of them reached
 * the drain gate: the swaps were never seen taking, so the gate stayed unjudged, and the field and the
 * {@code long} counters opened no gate at all. So the six stalled publishers reported nothing; the
 * twins, whose acknowledgement reschedules the drain, stay silent.
 */
@Tag("e2e")
class AbandonedDrainSwapWeavingTest {

    private static final int THREADS = 4;

    /** The compareAndSet publisher's loop: a finding names its executor's class, so each run's is told apart. */
    static final class CasLoop extends ThreadPoolExecutor {
        CasLoop() {
            super(1, 1, 0, TimeUnit.MILLISECONDS, new java.util.concurrent.LinkedBlockingQueue<>());
        }
    }

    /** The update publisher's loop, named for the same reason. */
    static final class UpdateLoop extends ThreadPoolExecutor {
        UpdateLoop() {
            super(1, 1, 0, TimeUnit.MILLISECONDS, new java.util.concurrent.LinkedBlockingQueue<>());
        }
    }

    /** The field publisher's loop, named for the same reason. */
    static final class FieldLoop extends ThreadPoolExecutor {
        FieldLoop() {
            super(1, 1, 0, TimeUnit.MILLISECONDS, new java.util.concurrent.LinkedBlockingQueue<>());
        }
    }

    /** The field publisher's loop whose drain takes through updateAndGet. */
    static final class FieldUpdateLoop extends ThreadPoolExecutor {
        FieldUpdateLoop() {
            super(1, 1, 0, TimeUnit.MILLISECONDS, new java.util.concurrent.LinkedBlockingQueue<>());
        }
    }

    /** The AtomicLong publisher's loop, named for the same reason. */
    static final class LongLoop extends ThreadPoolExecutor {
        LongLoop() {
            super(1, 1, 0, TimeUnit.MILLISECONDS, new java.util.concurrent.LinkedBlockingQueue<>());
        }
    }

    /** The long field publisher's loop, named for the same reason. */
    static final class LongFieldLoop extends ThreadPoolExecutor {
        LongFieldLoop() {
            super(1, 1, 0, TimeUnit.MILLISECONDS, new java.util.concurrent.LinkedBlockingQueue<>());
        }
    }

    /** The AtomicLong weakCompareAndSet publisher's loop, named for the same reason. */
    static final class LongWeakLoop extends ThreadPoolExecutor {
        LongWeakLoop() {
            super(1, 1, 0, TimeUnit.MILLISECONDS, new java.util.concurrent.LinkedBlockingQueue<>());
        }
    }

    /** The long field weakCompareAndSet publisher's loop, named for the same reason. */
    static final class LongFieldWeakLoop extends ThreadPoolExecutor {
        LongFieldWeakLoop() {
            super(1, 1, 0, TimeUnit.MILLISECONDS, new java.util.concurrent.LinkedBlockingQueue<>());
        }
    }

    /** The set-taking publisher's loop, named for the same reason. */
    static final class StoreLoop extends ThreadPoolExecutor {
        StoreLoop() {
            super(1, 1, 0, TimeUnit.MILLISECONDS, new java.util.concurrent.LinkedBlockingQueue<>());
        }
    }

    /** The direct-write publisher's loop, named for the same reason. */
    static final class WriteLoop extends ThreadPoolExecutor {
        WriteLoop() {
            super(1, 1, 0, TimeUnit.MILLISECONDS, new java.util.concurrent.LinkedBlockingQueue<>());
        }
    }

    /** The long field direct-write publisher's loop, named for the same reason. */
    static final class LongWriteLoop extends ThreadPoolExecutor {
        LongWriteLoop() {
            super(1, 1, 0, TimeUnit.MILLISECONDS, new java.util.concurrent.LinkedBlockingQueue<>());
        }
    }

    private static AsyncFindings findings;
    private static ExecutorService longAcks;
    private static ExecutorService longLoop;
    private static SwappingPublisher longCounted;
    private static SwappingPublisher fixedLongCounted;
    private static ExecutorService longFieldAcks;
    private static ExecutorService longFieldLoop;
    private static SwappingPublisher longFielded;
    private static SwappingPublisher fixedLongFielded;
    private static ExecutorService longWeakAcks;
    private static ExecutorService longWeakLoop;
    private static SwappingPublisher longWeak;
    private static SwappingPublisher fixedLongWeak;
    private static ExecutorService longFieldWeakAcks;
    private static ExecutorService longFieldWeakLoop;
    private static SwappingPublisher longFieldWeak;
    private static SwappingPublisher fixedLongFieldWeak;
    private static ExecutorService storeAcks;
    private static ExecutorService storeLoop;
    private static SwappingPublisher stored;
    private static SwappingPublisher fixedStored;
    private static ExecutorService writeAcks;
    private static ExecutorService writeLoop;
    private static SwappingPublisher written;
    private static SwappingPublisher fixedWritten;
    private static ExecutorService longWriteAcks;
    private static ExecutorService longWriteLoop;
    private static SwappingPublisher longWritten;
    private static SwappingPublisher fixedLongWritten;
    private static ExecutorService fieldUpdateAcks;
    private static ExecutorService fieldUpdateLoop;
    private static SwappingPublisher fieldUpdated;
    private static SwappingPublisher fixedFieldUpdated;
    private static ExecutorService fieldAcks;
    private static ExecutorService fieldLoop;
    private static SwappingPublisher fielded;
    private static SwappingPublisher fixedFielded;
    private static ExecutorService casAcks;
    private static ExecutorService updateAcks;
    private static ExecutorService fixedAcks;
    private static ExecutorService casLoop;
    private static ExecutorService updateLoop;
    private static ExecutorService fixedLoop;
    private static SwappingPublisher swapped;
    private static SwappingPublisher updated;
    private static SwappingPublisher fixedSwapped;
    private static SwappingPublisher fixedUpdated;
    private static final AtomicInteger TIMED_OUT = new AtomicInteger();
    private static final AtomicInteger FIXED_ACKED = new AtomicInteger();

    @BeforeAll
    static void attach() {
        boolean supported;
        try {
            ByteBuddyAgent.install();
            supported = true;
        } catch (Throwable t) { // NOPMD - broad by design: any attach failure means "unsupported"
            supported = false;
        }
        assumeTrue(supported,
                "self-attach not permitted (run with -Djdk.attach.allowAttachSelf=true)");

        AsyncTestAgent.selfAttach("includes=com.example.agentfixture,fields=true,collections=true");
        findings = AsyncFindings.collect();
        casAcks = Executors.newSingleThreadExecutor();
        updateAcks = Executors.newSingleThreadExecutor();
        fixedAcks = Executors.newSingleThreadExecutor();
        casLoop = new CasLoop();
        updateLoop = new UpdateLoop();
        fixedLoop = Executors.newSingleThreadExecutor();
        fieldAcks = Executors.newSingleThreadExecutor();
        fieldLoop = new FieldLoop();
        fieldUpdateAcks = Executors.newSingleThreadExecutor();
        fieldUpdateLoop = new FieldUpdateLoop();
        swapped = new SwappingPublisher(casLoop, Via.CAS, casAcks, 2, false);
        updated = new SwappingPublisher(updateLoop, Via.UPDATE, updateAcks, 2, false);
        fixedSwapped = new SwappingPublisher(fixedLoop, Via.CAS, fixedAcks, 2, true);
        fixedUpdated = new SwappingPublisher(fixedLoop, Via.UPDATE, fixedAcks, 2, true);
        fielded = new SwappingPublisher(fieldLoop, Via.FIELD, fieldAcks, 2, false);
        fixedFielded = new SwappingPublisher(fixedLoop, Via.FIELD, fixedAcks, 2, true);
        fieldUpdated = new SwappingPublisher(fieldUpdateLoop, Via.FIELD_UPDATE, fieldUpdateAcks, 2, false);
        fixedFieldUpdated = new SwappingPublisher(fixedLoop, Via.FIELD_UPDATE, fixedAcks, 2, true);
        longAcks = Executors.newSingleThreadExecutor();
        longLoop = new LongLoop();
        longFieldAcks = Executors.newSingleThreadExecutor();
        longFieldLoop = new LongFieldLoop();
        longCounted = new SwappingPublisher(longLoop, Via.LONG, longAcks, 2, false);
        fixedLongCounted = new SwappingPublisher(fixedLoop, Via.LONG, fixedAcks, 2, true);
        longFielded = new SwappingPublisher(longFieldLoop, Via.LONG_FIELD, longFieldAcks, 2, false);
        fixedLongFielded = new SwappingPublisher(fixedLoop, Via.LONG_FIELD, fixedAcks, 2, true);
        longWeakAcks = Executors.newSingleThreadExecutor();
        longWeakLoop = new LongWeakLoop();
        longFieldWeakAcks = Executors.newSingleThreadExecutor();
        longFieldWeakLoop = new LongFieldWeakLoop();
        longWeak = new SwappingPublisher(longWeakLoop, Via.LONG_WEAK, longWeakAcks, 2, false);
        fixedLongWeak = new SwappingPublisher(fixedLoop, Via.LONG_WEAK, fixedAcks, 2, true);
        longFieldWeak = new SwappingPublisher(longFieldWeakLoop, Via.LONG_FIELD_WEAK, longFieldWeakAcks, 2, false);
        fixedLongFieldWeak = new SwappingPublisher(fixedLoop, Via.LONG_FIELD_WEAK, fixedAcks, 2, true);
        storeAcks = Executors.newSingleThreadExecutor();
        storeLoop = new StoreLoop();
        stored = new SwappingPublisher(storeLoop, Via.STORE, storeAcks, 2, false);
        fixedStored = new SwappingPublisher(fixedLoop, Via.STORE, fixedAcks, 2, true);
        writeAcks = Executors.newSingleThreadExecutor();
        writeLoop = new WriteLoop();
        written = new SwappingPublisher(writeLoop, Via.FIELD_WRITE, writeAcks, 2, false);
        fixedWritten = new SwappingPublisher(fixedLoop, Via.FIELD_WRITE, fixedAcks, 2, true);
        longWriteAcks = Executors.newSingleThreadExecutor();
        longWriteLoop = new LongWriteLoop();
        longWritten = new SwappingPublisher(longWriteLoop, Via.LONG_FIELD_WRITE, longWriteAcks, 2, false);
        fixedLongWritten = new SwappingPublisher(fixedLoop, Via.LONG_FIELD_WRITE, fixedAcks, 2, true);
    }

    @AsyncTest(threads = THREADS, invocations = 2, detectAll = true)
    void aCompareAndSetDrainThatNeverComesBack() throws Exception {
        awaitOrCount(swapped);
    }

    @AsyncTest(threads = THREADS, invocations = 2, detectAll = true)
    void anUpdateDrainThatNeverComesBack() throws Exception {
        awaitOrCount(updated);
    }

    @AsyncTest(threads = THREADS, invocations = 2, detectAll = true)
    void anAcknowledgementReschedulesTheCompareAndSetDrain()
            throws ExecutionException, InterruptedException, TimeoutException {
        fixedSwapped.publish().get(10, TimeUnit.SECONDS);
        FIXED_ACKED.incrementAndGet();
    }

    @AsyncTest(threads = THREADS, invocations = 2, detectAll = true)
    void anAcknowledgementReschedulesTheUpdateDrain()
            throws ExecutionException, InterruptedException, TimeoutException {
        fixedUpdated.publish().get(10, TimeUnit.SECONDS);
        FIXED_ACKED.incrementAndGet();
    }

    @AsyncTest(threads = THREADS, invocations = 2, detectAll = true)
    void aFieldCounterDrainThatNeverComesBack() throws Exception {
        awaitOrCount(fielded);
    }

    @AsyncTest(threads = THREADS, invocations = 2, detectAll = true)
    void anAcknowledgementReschedulesTheFieldCounterDrain()
            throws ExecutionException, InterruptedException, TimeoutException {
        fixedFielded.publish().get(10, TimeUnit.SECONDS);
        FIXED_ACKED.incrementAndGet();
    }

    @AsyncTest(threads = THREADS, invocations = 2, detectAll = true)
    void aFieldCounterUpdateDrainThatNeverComesBack() throws Exception {
        awaitOrCount(fieldUpdated);
    }

    @AsyncTest(threads = THREADS, invocations = 2, detectAll = true)
    void anAcknowledgementReschedulesTheFieldCounterUpdateDrain()
            throws ExecutionException, InterruptedException, TimeoutException {
        fixedFieldUpdated.publish().get(10, TimeUnit.SECONDS);
        FIXED_ACKED.incrementAndGet();
    }

    @AsyncTest(threads = THREADS, invocations = 2, detectAll = true)
    void anAtomicLongDrainThatNeverComesBack() throws Exception {
        awaitOrCount(longCounted);
    }

    @AsyncTest(threads = THREADS, invocations = 2, detectAll = true)
    void anAcknowledgementReschedulesTheAtomicLongDrain()
            throws ExecutionException, InterruptedException, TimeoutException {
        fixedLongCounted.publish().get(10, TimeUnit.SECONDS);
        FIXED_ACKED.incrementAndGet();
    }

    @AsyncTest(threads = THREADS, invocations = 2, detectAll = true)
    void aLongFieldCounterDrainThatNeverComesBack() throws Exception {
        awaitOrCount(longFielded);
    }

    @AsyncTest(threads = THREADS, invocations = 2, detectAll = true)
    void anAcknowledgementReschedulesTheLongFieldCounterDrain()
            throws ExecutionException, InterruptedException, TimeoutException {
        fixedLongFielded.publish().get(10, TimeUnit.SECONDS);
        FIXED_ACKED.incrementAndGet();
    }

    @AsyncTest(threads = THREADS, invocations = 2, detectAll = true)
    void anAtomicLongWeakSwapDrainThatNeverComesBack() throws Exception {
        awaitOrCount(longWeak);
    }

    @AsyncTest(threads = THREADS, invocations = 2, detectAll = true)
    void anAcknowledgementReschedulesTheAtomicLongWeakSwapDrain()
            throws ExecutionException, InterruptedException, TimeoutException {
        fixedLongWeak.publish().get(10, TimeUnit.SECONDS);
        FIXED_ACKED.incrementAndGet();
    }

    @AsyncTest(threads = THREADS, invocations = 2, detectAll = true)
    void aLongFieldWeakSwapDrainThatNeverComesBack() throws Exception {
        awaitOrCount(longFieldWeak);
    }

    @AsyncTest(threads = THREADS, invocations = 2, detectAll = true)
    void anAcknowledgementReschedulesTheLongFieldWeakSwapDrain()
            throws ExecutionException, InterruptedException, TimeoutException {
        fixedLongFieldWeak.publish().get(10, TimeUnit.SECONDS);
        FIXED_ACKED.incrementAndGet();
    }

    @AsyncTest(threads = THREADS, invocations = 2, detectAll = true)
    void aSetTakingDrainThatNeverComesBack() throws Exception {
        awaitOrCount(stored);
    }

    @AsyncTest(threads = THREADS, invocations = 2, detectAll = true)
    void anAcknowledgementReschedulesTheSetTakingDrain()
            throws ExecutionException, InterruptedException, TimeoutException {
        fixedStored.publish().get(10, TimeUnit.SECONDS);
        FIXED_ACKED.incrementAndGet();
    }

    @AsyncTest(threads = THREADS, invocations = 2, detectAll = true)
    void aDrainTakingByADirectWriteThatNeverComesBack() throws Exception {
        awaitOrCount(written);
    }

    @AsyncTest(threads = THREADS, invocations = 2, detectAll = true)
    void anAcknowledgementReschedulesTheDirectWriteDrain()
            throws ExecutionException, InterruptedException, TimeoutException {
        fixedWritten.publish().get(10, TimeUnit.SECONDS);
        FIXED_ACKED.incrementAndGet();
    }

    @AsyncTest(threads = THREADS, invocations = 2, detectAll = true)
    void aDrainTakingByADirectLongWriteThatNeverComesBack() throws Exception {
        awaitOrCount(longWritten);
    }

    @AsyncTest(threads = THREADS, invocations = 2, detectAll = true)
    void anAcknowledgementReschedulesTheDirectLongWriteDrain()
            throws ExecutionException, InterruptedException, TimeoutException {
        fixedLongWritten.publish().get(10, TimeUnit.SECONDS);
        FIXED_ACKED.incrementAndGet();
    }

    private static void awaitOrCount(SwappingPublisher publisher) throws Exception {
        try {
            publisher.publish().get(1_500, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            TIMED_OUT.incrementAndGet();
        }
    }

    /** {@return the abandoned-drain findings that name {@code SwappingPublisher}} */
    private static List<String> drainFindings() {
        return findings.violationsFrom("MissedSignal").stream()
                .map(v -> v.message() + " " + v.attributes().get("report"))
                .filter(text -> text.contains("SwappingPublisher stopped draining with work still counted"))
                .toList();
    }

    @AfterAll
    static void bothDirectionsHold() {
        try {
            assertEquals(66, TIMED_OUT.get(), "two publishes fit each first window and the other six "
                    + "of each stalled publisher wait forever, or the fixture no longer reproduces the stall");
            assertEquals(THREADS * 22, FIXED_ACKED.get(), "the fix completes every publish");
            List<String> drains = drainFindings();
            assertEquals(11, drains.size(),
                    "each stalled publisher's run must name its drain once. A missing finding means the "
                            + "drain's woven swap or update was not read as a take, or the field or long counter "
                            + "opened no gate; a twelfth is a finding from a fixed run, which is a false positive. "
                            + "Findings were: " + findings.violations());
            assertEquals(1, drains.stream().filter(d -> d.contains(" on CasLoop ")).count(),
                    "the compareAndSet drain is named once: " + drains);
            assertEquals(1, drains.stream().filter(d -> d.contains(" on UpdateLoop ")).count(),
                    "the update drain is named once: " + drains);
            assertEquals(1, drains.stream().filter(d -> d.contains(" on FieldLoop ")
                    && d.contains("the int field of SwappingPublisher")).count(),
                    "the field counter's drain is named once, by its field: " + drains);
            assertEquals(1, drains.stream().filter(d -> d.contains(" on FieldUpdateLoop ")
                    && d.contains("the int field of SwappingPublisher")).count(),
                    "the field counter's updateAndGet drain is named once, by its field: " + drains);
            assertEquals(1, drains.stream().filter(d -> d.contains(" on LongLoop ")
                    && d.contains("the AtomicLong")).count(),
                    "the AtomicLong drain is named once, by its counter: " + drains);
            assertEquals(1, drains.stream().filter(d -> d.contains(" on LongFieldLoop ")
                    && d.contains("the long field of SwappingPublisher")).count(),
                    "the long field counter's drain is named once, by its field: " + drains);
            assertEquals(1, drains.stream().filter(d -> d.contains(" on LongWeakLoop ")).count(),
                    "the AtomicLong weakCompareAndSet drain is named once: " + drains);
            assertEquals(1, drains.stream().filter(d -> d.contains(" on LongFieldWeakLoop ")).count(),
                    "the long field weakCompareAndSet drain is named once: " + drains);
            assertEquals(1, drains.stream().filter(d -> d.contains(" on StoreLoop ")).count(),
                    "the set-taking drain is named once: " + drains);
            assertEquals(1, drains.stream().filter(d -> d.contains(" on WriteLoop ")).count(),
                    "the drain taking by a direct write to its int field is named once: " + drains);
            assertEquals(1, drains.stream().filter(d -> d.contains(" on LongWriteLoop ")).count(),
                    "the drain taking by a direct write to its long field is named once: " + drains);
        } finally {
            findings.close();
            casAcks.shutdownNow();
            updateAcks.shutdownNow();
            fixedAcks.shutdownNow();
            casLoop.shutdownNow();
            updateLoop.shutdownNow();
            fixedLoop.shutdownNow();
            fieldAcks.shutdownNow();
            fieldLoop.shutdownNow();
            fieldUpdateAcks.shutdownNow();
            fieldUpdateLoop.shutdownNow();
            longAcks.shutdownNow();
            longLoop.shutdownNow();
            longFieldAcks.shutdownNow();
            longFieldLoop.shutdownNow();
            longWeakAcks.shutdownNow();
            longWeakLoop.shutdownNow();
            longFieldWeakAcks.shutdownNow();
            longFieldWeakLoop.shutdownNow();
            storeAcks.shutdownNow();
            storeLoop.shutdownNow();
            writeAcks.shutdownNow();
            writeLoop.shutdownNow();
            longWriteAcks.shutdownNow();
            longWriteLoop.shutdownNow();
        }
    }
}
