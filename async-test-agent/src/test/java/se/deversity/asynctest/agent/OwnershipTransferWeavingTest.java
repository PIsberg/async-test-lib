package se.deversity.asynctest.agent;

import com.example.agentfixture.ActivatingPoolBean;
import com.example.agentfixture.HandOffChunkBean;
import com.example.agentfixture.PooledChunkBean;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.diagnostics.AtomicityValidator;
import se.deversity.asynctest.telemetry.TelemetryBridge;
import se.deversity.asynctest.telemetry.TelemetryRegistry;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Pins that a take the weaver can see ends a race that is not a race (#555), and only a take.
 *
 * <p>Each case passes one chunk between two threads, unlocked, through the full woven pipeline:
 * out of a queue, out of an {@code AtomicReference}, out of a {@code VarHandle} slot. The twin
 * does the same reads and writes on a chunk nothing takes. If the take events stopped arriving,
 * the three quiet cases would fire like the twin; if takes excused everything, the twin would go
 * quiet with them.
 *
 * <p>Separate class because {@code selfAttach} is at-most-once per JVM and this class needs
 * {@code fields=true,collections=true}; {@code reuseForks=false} gives it its own fork.
 */
@Tag("e2e")
class OwnershipTransferWeavingTest {

    @BeforeAll
    static void attachWithFieldAndCollectionWeaving() {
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
    }

    @AfterEach
    void stopRegistry() {
        TelemetryRegistry.stop();
    }

    /** Runs {@code work} 200 times on each of two threads with the bridge active, then analyzes. */
    private static AtomicityValidator.AtomicityReport drive(Runnable work) throws Exception {
        AtomicityValidator validator = new AtomicityValidator();
        Set<Long> workerThreadIds = ConcurrentHashMap.newKeySet();
        CountDownLatch done = new CountDownLatch(2);
        try (TelemetryBridge bridge =
                     TelemetryBridge.activateWithFilter(validator, workerThreadIds::contains)) {
            for (int t = 0; t < 2; t++) {
                new Thread(() -> {
                    workerThreadIds.add(Thread.currentThread().threadId());
                    for (int i = 0; i < 200; i++) {
                        work.run();
                    }
                    done.countDown();
                }, "hand-off-worker-" + t).start();
            }
            assertTrue(done.await(10, TimeUnit.SECONDS), "worker threads did not finish");
            TelemetryRegistry.flush();
        }
        return validator.analyzeAtomicity();
    }

    /**
     * {@link #drive} with the two threads lined up on a barrier before every call, so the pooled
     * chunk changes hands between them instead of one thread finishing first. The barrier is
     * awaited from this unwoven class, so it orders nothing the validator can see.
     */
    private static AtomicityValidator.AtomicityReport driveInStep(Runnable work) throws Exception {
        CyclicBarrier step = new CyclicBarrier(2);
        return drive(() -> {
            await(step);
            work.run();
        });
    }

    private static void await(CyclicBarrier step) {
        try {
            step.await(10, TimeUnit.SECONDS);
        } catch (Exception e) { // NOPMD - a broken step fails the run below by timing out
            throw new IllegalStateException(e);
        }
    }

    @Test
    @DisplayName("with fields= and collections= set, no option is named as off (#2045)")
    void everyOptionSetNamesNothing() {
        assertTrue(TelemetryRegistry.agentOptionsNotSet().isEmpty(),
                "fields=true and collections=true analyse everything a clean-run hint would name: "
                        + TelemetryRegistry.agentOptionsNotSet());
    }

    @Test
    @DisplayName("the library knows the arguments the agent was attached with (#2047)")
    void theArgumentsReachTheLibrary() {
        assertEquals("includes=com.example.agentfixture,fields=true,collections=true", TelemetryRegistry.agentArguments());
    }

    @Test
    @DisplayName("a chunk polled from a queue, used unlocked and offered back is not a race")
    void pollingFromAQueueTakesOwnership() throws Exception {
        HandOffChunkBean bean = new HandOffChunkBean();
        AtomicityValidator.AtomicityReport report = drive(bean::useThroughQueue);

        assertFalse(report.hasIssues(),
                "only the thread that polled the chunk touches it before offering it back; the "
                        + "woven Queue.poll must report the take. Findings: "
                        + report.unsafeFieldAccesses + report.totcouRaces);
    }

    @Test
    @DisplayName("a chunk polled from a JCTools-shaped MessagePassingQueue is not a race")
    void pollingFromAMessagePassingQueueTakesOwnership() throws Exception {
        HandOffChunkBean bean = new HandOffChunkBean();
        AtomicityValidator.AtomicityReport report = drive(bean::useThroughMessagePassingQueue);

        assertFalse(report.hasIssues(),
                "relaxedPoll on a MessagePassingQueue, the interface netty's buffer recycler uses, "
                        + "hands the element to one thread. Findings: "
                        + report.unsafeFieldAccesses + report.totcouRaces);
    }

    @Test
    @DisplayName("a chunk swapped out of an AtomicReference is exclusive to the thread that swapped it")
    void atomicReferenceGetAndSetTakesOwnership() throws Exception {
        HandOffChunkBean bean = new HandOffChunkBean();
        AtomicityValidator.AtomicityReport report = drive(bean::useThroughAtomicReference);

        assertFalse(report.hasIssues(),
                "getAndSet(null) removed the chunk from the slot before it was used; the weaver "
                        + "must report the returned reference as taken. Findings: "
                        + report.unsafeFieldAccesses + report.totcouRaces);
    }

    @Test
    @DisplayName("a chunk swapped out of a VarHandle slot is exclusive to the thread that swapped it")
    void varHandleGetAndSetTakesOwnership() throws Exception {
        HandOffChunkBean bean = new HandOffChunkBean();
        AtomicityValidator.AtomicityReport report = drive(bean::useThroughVarHandle);

        assertFalse(report.hasIssues(),
                "a signature-polymorphic VarHandle.getAndSet returns the reference it replaced; "
                        + "that is the take. Findings: "
                        + report.unsafeFieldAccesses + report.totcouRaces);
    }

    @Test
    @DisplayName("a chunk borrowed from a commons-pool2 pool, used unlocked and returned is not a race")
    void borrowingFromAGenericObjectPoolTakesOwnership() throws Exception {
        PooledChunkBean bean = new PooledChunkBean();
        AtomicityValidator.AtomicityReport report = driveInStep(bean::useThroughPool);

        assertFalse(report.hasIssues(),
                "returnObject hands the chunk to the next borrowObject through the pool's idle "
                        + "deque, which the agent does not weave here; the woven call sites must "
                        + "report the return and the borrow (#1983). Findings: "
                        + report.unsafeFieldAccesses + report.totcouRaces + report.unorderedWrites);
    }

    @Test
    @DisplayName("a part the pool's passivate step clears inside returnObject is still handed off (#2141)")
    void aPassivateWriteStaysInsideTheHandOff() throws Exception {
        PooledChunkBean bean = new PooledChunkBean();
        AtomicityValidator.AtomicityReport report = driveInStep(bean::useThroughResettingPool);

        assertFalse(report.hasIssues(),
                "the pool writes the part on the returning thread inside returnObject, after the woven "
                        + "call site released the chunk and before the idle deque hands it on, so the "
                        + "deque's lock orders it before the next borrower's write (#2141). Findings: "
                        + report.unsafeFieldAccesses + report.totcouRaces + report.unorderedWrites);
    }

    @Test
    @DisplayName("what a factory's activateObject writes inside borrowObject follows the hand-off (#2208)")
    void anActivateWriteIsInsideTheHandOff() throws Exception {
        ActivatingPoolBean bean = new ActivatingPoolBean();
        assertActivationIsOrdered(inTurns(bean::useThroughPool, bean::useThroughPool));
    }

    @Test
    @DisplayName("a keyed factory's activateObject, reached through javac's bridge, likewise (#2208)")
    void aKeyedActivateWriteIsInsideTheHandOff() throws Exception {
        ActivatingPoolBean bean = new ActivatingPoolBean();
        assertActivationIsOrdered(inTurns(bean::useThroughKeyedPool, bean::useThroughKeyedPool));
    }

    @Test
    @DisplayName("a factory's validateObject inside borrowObject (testOnBorrow) likewise (#2208)")
    void aValidateWriteOnBorrowIsInsideTheHandOff() throws Exception {
        ActivatingPoolBean bean = new ActivatingPoolBean();
        assertActivationIsOrdered(inTurns(bean::useThroughValidatingPool, bean::useThroughValidatingPool));
    }

    @Test
    @DisplayName("an activateObject called past the pool acquires nothing from its last return (#2208)")
    void anActivateCalledPastThePoolIsStillReported() throws Exception {
        // A fresh bean per round, touched once by each side: the only pair to order is the borrower's
        // writes and the activation after them, which an acquire made for any caller would hide.
        java.util.concurrent.atomic.AtomicReference<ActivatingPoolBean> bean =
                new java.util.concurrent.atomic.AtomicReference<>();
        AtomicityValidator.AtomicityReport report = inTurns(() -> {
            ActivatingPoolBean fresh = new ActivatingPoolBean();
            fresh.useThroughPool();
            bean.set(fresh);
        }, () -> bean.get().activateByHand());

        String findings = String.valueOf(report.unsafeFieldAccesses) + report.totcouRaces + report.unorderedWrites;
        assertTrue(findings.contains("ActivatingPoolBean$Part.written"),
                "borrowObject did not call it, so no idle deque handed the buffer over. Findings: " + findings);
    }

    private static void assertActivationIsOrdered(AtomicityValidator.AtomicityReport report) {
        assertFalse(report.hasIssues(),
                "the idle deque hands the buffer over before borrowObject calls the factory, so its reset "
                        + "is ordered after the previous owner's writes. Findings: "
                        + report.unsafeFieldAccesses + report.totcouRaces + report.unorderedWrites);
    }

    /** Runs {@code first} on worker 0 and then {@code second} on worker 1, over and over; the barrier orders nothing seen. */
    private static AtomicityValidator.AtomicityReport inTurns(Runnable first, Runnable second) throws Exception {
        CyclicBarrier step = new CyclicBarrier(2);
        return drive(() -> {
            boolean zero = Thread.currentThread().getName().endsWith("-0");
            if (zero) {
                first.run();
            }
            await(step);
            if (!zero) {
                second.run();
            }
            await(step);
        });
    }

    @Test
    @DisplayName("a write inside another pool's returnObject is not handed on with the chunk (#2141 review)")
    void aWriteInsideAnUnseenReturnIsNotHandedOn() throws Exception {
        PooledChunkBean bean = new PooledChunkBean();
        CyclicBarrier step = new CyclicBarrier(2);
        // Worker 0 gives the chunk back, then, from the same method, gives another chunk to a second
        // pool through a call the weaver does not see; that pool's passivate step writes shared
        // state. Worker 1 then borrows the chunk and writes the same state. Nothing orders the two
        // writes: the chunk's hand-off covers only what its own returnObject did.
        AtomicityValidator.AtomicityReport report = drive(() -> {
            boolean first = Thread.currentThread().getName().endsWith("-0");
            if (first) {
                bean.giveBackThenReturnUnseen(bean.borrow());
            }
            await(step);
            if (!first) {
                PooledChunkBean.Chunk chunk = bean.borrow();
                bean.touchShared();
                bean.giveBack(chunk);
            }
            await(step);
        });

        String findings = String.valueOf(report.unsafeFieldAccesses) + report.totcouRaces + report.unorderedWrites;
        assertTrue(findings.contains("PooledChunkBean$Part.written"),
                "the second pool's passivate write is inside a returnObject called from another "
                        + "instruction; released with the chunk, it would be ordered before the "
                        + "borrower's write and hidden. Findings: " + findings);
    }

    @Test
    @DisplayName("a write the pool makes after the chunk is idle again is not handed on (#2141 review)")
    void aWriteAfterTheIdleOfferIsNotHandedOn() throws Exception {
        PooledChunkBean bean = new PooledChunkBean();
        CyclicBarrier step = new CyclicBarrier(2);
        // Worker 0 borrows, writes and gives back; the pool clears the part on worker 0 after the
        // chunk is idle again. Only then does worker 1 borrow and write it. Nothing orders the
        // late clear before worker 1's take: the deque released the chunk before it.
        AtomicityValidator.AtomicityReport report = drive(() -> {
            boolean first = Thread.currentThread().getName().endsWith("-0");
            if (first) {
                PooledChunkBean.Chunk chunk = bean.borrowFromIdleResetting();
                PooledChunkBean.usePart(chunk);
                if (chunk != null) {
                    bean.giveBackToIdleResetting(chunk);
                }
            }
            await(step);
            if (!first) {
                PooledChunkBean.Chunk chunk = bean.borrowFromIdleResetting();
                PooledChunkBean.usePart(chunk);
                if (chunk != null) {
                    bean.giveBackToIdleResetting(chunk);
                }
            }
            await(step);
        });

        String findings = String.valueOf(report.unsafeFieldAccesses) + report.totcouRaces + report.unorderedWrites;
        assertTrue(findings.contains("PooledChunkBean$Part.written"),
                "the pool clears the part inside returnObject but after offering the chunk idle, in a "
                        + "step that is no factory callback (a keyed pool's reuseCapacity), so it is not "
                        + "handed on with the chunk. Findings: " + findings);
    }

    @Test
    @DisplayName("a keyed pool's passivate write stays inside the hand-off (#2141 review)")
    void aKeyedPassivateWriteStaysInsideTheHandOff() throws Exception {
        PooledChunkBean bean = new PooledChunkBean();
        AtomicityValidator.AtomicityReport report = driveInStep(bean::useThroughResettingKeyedPool);

        assertFalse(report.hasIssues(),
                "returnObject(K, V) is woven with the object copied over the key; its passivate write "
                        + "is handed off as the unkeyed one is. Findings: "
                        + report.unsafeFieldAccesses + report.totcouRaces + report.unorderedWrites);
    }

    @Test
    @DisplayName("a passivate write behind a return through the interface stays inside the hand-off (#2141 review)")
    void aPassivateWriteThroughTheInterfaceStaysInsideTheHandOff() throws Exception {
        PooledChunkBean bean = new PooledChunkBean();
        AtomicityValidator.AtomicityReport report = driveInStep(bean::useThroughResettingInterface);

        assertFalse(report.hasIssues(),
                "an INVOKEINTERFACE return goes to ownershipOfferedToPool, one more registry frame "
                        + "under the hook; the call site is the same. Findings: "
                        + report.unsafeFieldAccesses + report.totcouRaces + report.unorderedWrites);
    }

    @Test
    @DisplayName("the last of five returns in a loop hands its reset to its own borrower (#2141 third review)")
    void theLastOfFiveReturnsHandsItsResetToItsOwnBorrower() throws Exception {
        PooledChunkBean bean = new PooledChunkBean();
        CyclicBarrier step = new CyclicBarrier(2);
        // Worker 0 borrows all five chunks and gives them back in a loop; worker 1 then borrows only
        // one, the last given back (the pool lends last in, first out), and writes its part. Its
        // reset must have been released with that chunk, not with the one returned before it.
        AtomicityValidator.AtomicityReport report = drive(() -> {
            boolean first = Thread.currentThread().getName().endsWith("-0");
            if (first) {
                bean.useAllOfTheFiveChunkPool();
            }
            await(step);
            if (!first) {
                bean.useOneOfTheFiveChunkPool();
            }
            await(step);
        });

        assertFalse(report.hasIssues(),
                "four marks fit; the fifth return must not lose its own. Findings: "
                        + report.unsafeFieldAccesses + report.totcouRaces + report.unorderedWrites);
    }

    @Test
    @DisplayName("a write after a recursive return inside a passivate step is not handed on with the inner chunk (#2141 third review)")
    void aRecursiveReturnInsideAPassivateStepHandsNothingOnWrongly() throws Exception {
        // Worker 0 gives the outer chunk back through giveBackThrough; the outer pool's passivate
        // step gives the inner chunk back through the same method and instruction, then writes
        // shared state. Worker 1 then borrows only the inner chunk and writes the same state. The
        // write was made after the inner return ended: the inner chunk's hand-off orders nothing
        // of it, and the two frames of giveBackThrough cannot be told apart.
        PooledChunkBean bean = new PooledChunkBean();
        assertRecursionHandsNothingOnWrongly(recursionThenAnOrdinaryReturn(bean, bean::returnOuterWithInnerInside));
    }

    @Test
    @DisplayName("a field write in the inner call before its return does not let the inner return be marked (#2141 fourth review)")
    void aFieldWriteBeforeTheInnerReturnKeepsTheRecursionUnmarked() throws Exception {
        // As above, but the inner call writes a field before its return: taking the moved-on
        // method frame for the end of the outer return would forget the outer mark there.
        PooledChunkBean bean = new PooledChunkBean();
        assertRecursionHandsNothingOnWrongly(
                recursionThenAnOrdinaryReturn(bean, bean::returnOuterWithInnerInsideCounting));
    }

    @Test
    @DisplayName("a recursion whose inner return is 70 frames above the outer one marks nothing (#2141 fourth review)")
    void aDeepRecursionMarksNothing() throws Exception {
        // The walks stop at 64 frames, short of the outer frame: the inner return must not be
        // marked, since nothing rules the recursion out.
        PooledChunkBean bean = new PooledChunkBean();
        assertRecursionHandsNothingOnWrongly(
                recursionThenAnOrdinaryReturn(bean, bean::returnOuterWithInnerInsideDeep));
    }

    @Test
    @DisplayName("a return to a pool that lends to all forgets the ended return the same instruction made (#2141 fourth review)")
    void aReturnToAnUnconfirmedPoolForgetsTheEndedReturnBeforeIt() throws Exception {
        PooledChunkBean bean = new PooledChunkBean();
        CyclicBarrier step = new CyclicBarrier(2);
        // Worker 0 gives a chunk back to a confirmed pool through an interface-typed instruction,
        // then the one object of a pool that lends it to all through the same instruction; that
        // pool's passivate step writes shared state. Worker 1 borrows the first chunk and writes
        // the same state. The first return had ended: its chunk orders nothing of that write.
        AtomicityValidator.AtomicityReport report = drive(() -> {
            boolean first = Thread.currentThread().getName().endsWith("-0");
            if (first) {
                bean.returnToAConfirmedPoolThenToALenderOfOne();
            }
            await(step);
            if (!first) {
                bean.borrowFromTheConfirmedPoolAndTouch();
            }
            await(step);
        });

        String findings = String.valueOf(report.unsafeFieldAccesses) + report.totcouRaces + report.unorderedWrites;
        assertTrue(findings.contains("PooledChunkBean$Shared.touched"),
                "released with the first chunk, the second pool's passivate write would be hidden. Findings: "
                        + findings);
    }

    @Test
    @DisplayName("a return to a pool that lends to all, made from a confirmed pool's idle step, hands nothing on (#2141 fifth review)")
    void aReturnToAnUnconfirmedPoolInsideAnIdleStepHandsNothingOn() throws Exception {
        PooledChunkBean bean = new PooledChunkBean();
        CyclicBarrier step = new CyclicBarrier(2);
        // Worker 0 gives a chunk back to a confirmed pool; after the chunk is idle, the pool's own
        // step gives the one object of a pool that lends to all back through the same instruction,
        // and that pool's passivate step writes shared state. Worker 1 borrows the first chunk and
        // writes the same state: the chunk was idle before that write.
        AtomicityValidator.AtomicityReport report = drive(() -> {
            boolean first = Thread.currentThread().getName().endsWith("-0");
            if (first) {
                bean.returnToALenderOfOneFromAnIdleStep();
            }
            await(step);
            if (!first) {
                bean.borrowFromTheIdleReturningPoolAndTouch();
            }
            await(step);
        });

        String findings = String.valueOf(report.unsafeFieldAccesses) + report.totcouRaces + report.unorderedWrites;
        assertTrue(findings.contains("PooledChunkBean$Shared.touched"),
                "released with the idle chunk, the other pool's passivate write would be hidden. Findings: " + findings);
    }

    @Test
    @DisplayName("a confirmed return made inside an unconfirmed pool's passivate step hands nothing on (#2141 fifth review)")
    void aConfirmedReturnInsideAnUnconfirmedOneHandsNothingOn() throws Exception {
        PooledChunkBean bean = new PooledChunkBean();
        CyclicBarrier step = new CyclicBarrier(2);
        // Worker 0 gives back the one object of a pool that lends to all; its passivate step gives a
        // chunk back to a confirmed pool through the same instruction, then writes shared state.
        // Worker 1 borrows that chunk and writes the same state: its return had ended.
        AtomicityValidator.AtomicityReport report = drive(() -> {
            boolean first = Thread.currentThread().getName().endsWith("-0");
            if (first) {
                bean.returnToALenderOfOneWithAConfirmedReturnInside();
            }
            await(step);
            if (!first) {
                bean.borrowTheInsideChunkAndTouch();
            }
            await(step);
        });

        String findings = String.valueOf(report.unsafeFieldAccesses) + report.totcouRaces + report.unorderedWrites;
        assertTrue(findings.contains("PooledChunkBean$Shared.touched"),
                "released with the inner chunk, the outer passivate write would be hidden. Findings: " + findings);
    }

    @Test
    @DisplayName("a sixth nested return from the first's instruction marks nothing once the marks overflowed (#2141 fourth review)")
    void aRecursionAfterTheMarksOverflowedMarksNothing() throws Exception {
        PooledChunkBean bean = new PooledChunkBean();
        CyclicBarrier step = new CyclicBarrier(2);
        // Five returns nest through passivate steps, past the four marks a thread keeps, so every
        // mark is dropped; the sixth repeats the first's instruction. The first pool's passivate
        // step then writes shared state, and worker 1 borrows only the sixth chunk and writes it.
        AtomicityValidator.AtomicityReport report = drive(() -> {
            boolean first = Thread.currentThread().getName().endsWith("-0");
            if (first) {
                bean.nestFiveReturnsThenRepeatTheFirst();
            }
            await(step);
            if (!first) {
                bean.borrowTheSixthAndTouch();
            }
            await(step);
        });

        String findings = String.valueOf(report.unsafeFieldAccesses) + report.totcouRaces + report.unorderedWrites;
        assertTrue(findings.contains("PooledChunkBean$Shared.touched"),
                "released with the sixth chunk, the first passivate step's write would be hidden. Findings: "
                        + findings);
    }

    /**
     * Worker 0 runs {@code recursion}, worker 1 borrows the inner chunk and writes the state the outer
     * passivate step wrote; then each in turn uses a resetting pool, whose reset must be handed on
     * again once the recursion is over.
     */
    private static AtomicityValidator.AtomicityReport recursionThenAnOrdinaryReturn(
            PooledChunkBean bean, Runnable recursion) throws Exception {
        CyclicBarrier step = new CyclicBarrier(2);
        return drive(() -> {
            boolean first = Thread.currentThread().getName().endsWith("-0");
            if (first) {
                recursion.run();
            }
            await(step);
            if (!first) {
                bean.borrowInnerAndTouchShared();
            }
            await(step);
            if (first) {
                bean.useAfterRecursion();
            }
            await(step);
            if (!first) {
                bean.useAfterRecursion();
            }
            await(step);
        });
    }

    private static void assertRecursionHandsNothingOnWrongly(AtomicityValidator.AtomicityReport report) {
        String findings = String.valueOf(report.unsafeFieldAccesses) + report.totcouRaces + report.unorderedWrites;
        assertTrue(findings.contains("PooledChunkBean$Shared.touched"),
                "released with the inner chunk, the outer passivate step's write would be ordered "
                        + "before worker 1's and hidden. Findings: " + findings);
        assertFalse(findings.contains("PooledChunkBean$Part.written"),
                "after the recursion an ordinary return must hand its reset on again. Findings: " + findings);
    }

    @Test
    @DisplayName("returns in a loop each hand off their own passivate write (#2141 review)")
    void returnsInALoopEachHandOffTheirOwnPassivateWrite() throws Exception {
        PooledChunkBean bean = new PooledChunkBean();
        CyclicBarrier step = new CyclicBarrier(2);
        // Each worker in turn borrows all four chunks, writes each, and gives them back from one
        // instruction in a loop; each passivate step clears the chunk it gets. The other worker
        // borrows them only after that, so every chunk changes threads every pass.
        AtomicityValidator.AtomicityReport report = drive(() -> {
            boolean first = Thread.currentThread().getName().endsWith("-0");
            for (int turn = 0; turn < 2; turn++) {
                if (first == (turn == 0)) {
                    PooledChunkBean.Chunk[] held = bean.borrowBatch();
                    for (PooledChunkBean.Chunk chunk : held) {
                        PooledChunkBean.usePart(chunk);
                    }
                    bean.giveBackBatch(held);
                }
                await(step);
            }
        });

        assertFalse(report.hasIssues(),
                "four returns from one instruction with no access between them: each return's mark "
                        + "must be forgotten before the next, or later chunks' resets are released with "
                        + "the wrong chunk or not at all. Findings: "
                        + report.unsafeFieldAccesses + report.totcouRaces + report.unorderedWrites);
    }

    @Test
    @DisplayName("a chunk borrowed with a Duration wait is taken like one borrowed without")
    void aTimedBorrowTakesOwnership() throws Exception {
        PooledChunkBean bean = new PooledChunkBean();
        AtomicityValidator.AtomicityReport report = driveInStep(bean::useThroughTimedBorrow);

        assertFalse(report.hasIssues(),
                "borrowObject(Duration) lends the chunk as borrowObject() does; the woven call site "
                        + "must report the take (#2058). Findings: "
                        + report.unsafeFieldAccesses + report.totcouRaces + report.unorderedWrites);
    }

    @Test
    @DisplayName("a chunk borrowed with a wait in milliseconds is taken like one borrowed without")
    void aMillisecondBorrowTakesOwnership() throws Exception {
        PooledChunkBean bean = new PooledChunkBean();
        AtomicityValidator.AtomicityReport report = driveInStep(bean::useThroughMillisBorrow);

        assertFalse(report.hasIssues(),
                "borrowObject(long) lends the chunk as borrowObject() does, with a two-slot argument "
                        + "over the pool; the woven call site must report the take (#2058). Findings: "
                        + report.unsafeFieldAccesses + report.totcouRaces + report.unorderedWrites);
    }

    @Test
    @DisplayName("a chunk borrowed from a keyed pool, in each borrow form, is taken (#2121)")
    void aKeyedPoolTakesOwnership() throws Exception {
        PooledChunkBean bean = new PooledChunkBean();
        AtomicityValidator.AtomicityReport report = driveInStep(bean::useThroughKeyedPool);

        assertFalse(report.hasIssues(),
                "borrowObject(K), (K, Duration), (K, long) and returnObject(K, V) on a keyed pool hand "
                        + "the chunk on through the pool; the field weaver must report each (#2121). Findings: "
                        + report.unsafeFieldAccesses + report.totcouRaces + report.unorderedWrites);
    }

    @Test
    @DisplayName("a chunk borrowed through a call typed by a pool subclass is taken (#2121)")
    void aSubclassedPoolTakesOwnership() throws Exception {
        PooledChunkBean bean = new PooledChunkBean();
        AtomicityValidator.AtomicityReport report = driveInStep(bean::useThroughSubclassedPool);

        assertFalse(report.hasIssues(),
                "javac names the subclass as the owner; the field weaver resolves its superclass "
                        + "(#2121). Findings: "
                        + report.unsafeFieldAccesses + report.totcouRaces + report.unorderedWrites);
    }

    @Test
    @DisplayName("a chunk borrowed from a soft reference pool is taken (#2121 review)")
    void aSoftReferencePoolTakesOwnership() throws Exception {
        PooledChunkBean bean = new PooledChunkBean();
        AtomicityValidator.AtomicityReport report = driveInStep(bean::useThroughSoftPool);

        assertFalse(report.hasIssues(),
                "SoftReferenceObjectPool lends under its own monitor; the field weaver must report the "
                        + "return and the borrow (#2121). Findings: "
                        + report.unsafeFieldAccesses + report.totcouRaces + report.unorderedWrites);
    }

    @Test
    @DisplayName("a chunk written after it went back to a keyed pool still fires (#2121 review)")
    void usingAKeyedChunkAfterReturningItIsStillReported() throws Exception {
        PooledChunkBean bean = new PooledChunkBean();
        CyclicBarrier step = new CyclicBarrier(2);
        AtomicityValidator.AtomicityReport report = drive(() -> {
            boolean stale = Thread.currentThread().getName().endsWith("-0");
            PooledChunkBean.Chunk chunk = stale ? bean.borrowKeyed() : null;
            if (stale) {
                bean.giveBackKeyed(chunk);
            }
            await(step);
            if (!stale) {
                chunk = bean.borrowKeyed();
            }
            await(step);
            PooledChunkBean.use(chunk);
            if (!stale) {
                bean.giveBackKeyed(chunk);
            }
            await(step);
        });

        assertTrue(report.hasIssues(),
                "the write after a keyed returnObject races the next borrower's in the field weaver "
                        + "too, which also shows the keyed calls were woven and the bean loaded");
    }

    @Test
    @DisplayName("a chunk written after it went back to the pool still fires")
    void usingAChunkAfterReturningItIsStillReported() throws Exception {
        PooledChunkBean bean = new PooledChunkBean();
        CyclicBarrier step = new CyclicBarrier(2);
        // Worker 0 borrows and gives back; worker 1 borrows; then both write, worker 0 to a chunk
        // it no longer holds. The barriers fix that order on every pass; they are awaited here,
        // unwoven, so they order nothing the validator can see.
        AtomicityValidator.AtomicityReport report = drive(() -> {
            boolean stale = Thread.currentThread().getName().endsWith("-0");
            PooledChunkBean.Chunk chunk = stale ? bean.borrow() : null;
            if (stale) {
                bean.giveBack(chunk);
            }
            await(step);
            if (!stale) {
                chunk = bean.borrow();
            }
            await(step);
            PooledChunkBean.use(chunk);
            if (!stale) {
                bean.giveBack(chunk);
            }
            await(step);
        });

        assertTrue(report.hasIssues(),
                "the write after returnObject races the next borrower's; the hand-off must not "
                        + "have quietened it");
    }

    @Test
    @DisplayName("a chunk written after it went back to the pool still fires when the borrows waited")
    void usingAChunkAfterReturningItIsStillReportedWithTimedBorrows() throws Exception {
        PooledChunkBean bean = new PooledChunkBean();
        CyclicBarrier step = new CyclicBarrier(2);
        // The twin above, through the timed borrows (#2058): worker 0 borrows with a Duration and
        // gives back, worker 1 borrows with milliseconds, then both write. If weaving the timed
        // borrows failed verification, the class would stay unwoven and nothing would be reported.
        AtomicityValidator.AtomicityReport report = drive(() -> {
            boolean stale = Thread.currentThread().getName().endsWith("-0");
            PooledChunkBean.Chunk chunk = stale ? bean.borrowWaiting() : null;
            if (stale) {
                bean.giveBack(chunk);
            }
            await(step);
            if (!stale) {
                chunk = bean.borrowWaitingMillis();
            }
            await(step);
            PooledChunkBean.use(chunk);
            if (!stale) {
                bean.giveBack(chunk);
            }
            await(step);
        });

        assertTrue(report.hasIssues(),
                "the write after returnObject races the next timed borrower's; the hand-off must "
                        + "not have quietened it");
    }

    @Test
    @DisplayName("the same reads and writes on a chunk nothing takes still fire")
    void usingAChunkNobodyTookIsStillReported() throws Exception {
        HandOffChunkBean bean = new HandOffChunkBean();
        AtomicityValidator.AtomicityReport report = drive(bean::useWithoutTaking);

        assertTrue(report.hasIssues(),
                "two threads increment one chunk with no lock and no take between them; that is "
                        + "the race, and the ownership model must not have quietened it");
    }
}
