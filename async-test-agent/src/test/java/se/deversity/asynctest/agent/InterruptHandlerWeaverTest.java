package se.deversity.asynctest.agent;

import com.example.agentfixture.InterruptHandlingShapes;
import net.bytebuddy.ByteBuddy;
import net.bytebuddy.dynamic.loading.ClassLoadingStrategy;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AgentThreadHooks;

import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Which {@code catch (InterruptedException e)} shapes the handler weaver calls swallowing.
 *
 * <p>Woven against a stub that keeps what the inserted call hands it, so the assertion is about
 * the bytecode judgement rather than what a detector made of it. Loading each woven class is a
 * check too: the verifier runs on it, so an insertion that left the stack or the frames wrong
 * fails the load.
 */
class InterruptHandlerWeaverTest {

    /** What the inserted call was handed, in order. */
    static final ConcurrentLinkedQueue<String> ENTERED = new ConcurrentLinkedQueue<>();

    /** What the inserted call at the start of a method with a retrying handler was handed (#2009). */
    static final ConcurrentLinkedQueue<String> RETRYING = new ConcurrentLinkedQueue<>();

    /** What the inserted call at the start of a retrying handler was handed, once per run of it (#2009). */
    static final ConcurrentLinkedQueue<String> RETRIED = new ConcurrentLinkedQueue<>();

    /** The method locations the restore call was handed alongside, once per restore (#2009). */
    static final ConcurrentLinkedQueue<String> RETRIED_METHODS = new ConcurrentLinkedQueue<>();

    /** What the call inserted at a catch's start was handed: the caught type and the loop it stops, or null (#1964). */
    static final ConcurrentLinkedQueue<String> CAUGHT = new ConcurrentLinkedQueue<>();

    /** Where a {@code Thread.currentThread().interrupt()} ran, once per run of it (#1964). */
    static final ConcurrentLinkedQueue<String> SET = new ConcurrentLinkedQueue<>();

    /** Where a {@code Thread.interrupt()} on any other receiver ran, and whether it was this thread (#2098). */
    static final ConcurrentLinkedQueue<String> SET_ON = new ConcurrentLinkedQueue<>();

    /** How often the probe before a call a loop-leaving catch protects ran (#2117). */
    static final java.util.concurrent.atomic.AtomicInteger PROBED = new java.util.concurrent.atomic.AtomicInteger();

    /** How often a {@code Thread.interrupted()} ran (#1964). */
    static final java.util.concurrent.atomic.AtomicInteger CLEARED = new java.util.concurrent.atomic.AtomicInteger();

    /** What a woven {@code self::interrupt} was bound to and where it was made (#2118). */
    static final ConcurrentLinkedQueue<String> REFERENCED = new ConcurrentLinkedQueue<>();

    /** Stands in for {@link AgentThreadHooks}, with the methods the weaver resolves. */
    public static class StubHooks {
        public static void interruptSwallowingMethodEntered(String locations) {
            ENTERED.add(locations);
        }

        public static void interruptRetryingMethodEntered(String locations) {
            RETRYING.add(locations);
        }

        public static void interruptRetryingFlagRestored(String methodLocations, String location) {
            RETRIED.add(location);
            RETRIED_METHODS.add(methodLocations);
        }

        public static void interruptCaught(Throwable caught, String loopExit) {
            CAUGHT.add(caught.getClass().getName() + "|" + loopExit);
        }

        public static void interruptSetOnThisThread(String location) {
            SET.add(location);
        }

        public static void interruptFlagCleared(boolean wasSet) {
            CLEARED.incrementAndGet();
        }

        public static boolean interruptedThroughAMethodReference() {
            CLEARED.incrementAndGet();
            return Thread.interrupted();
        }

        public static void interruptSetOnThread(Thread target, String location) {
            SET_ON.add((target == Thread.currentThread() ? "self|" : "other|") + location);
        }

        public static void interruptThroughAMethodReference(Thread target, String location) {
            REFERENCED.add((target == Thread.currentThread() ? "self|" : "other|") + location);
            target.interrupt();
        }

        public static void interruptThroughAnUnboundReference(String location, Thread target) {
            REFERENCED.add((target == Thread.currentThread() ? "self|" : "other|") + location);
            target.interrupt();
        }

        public static void interruptCallProtected() {
            PROBED.incrementAndGet();
        }
    }

    @BeforeEach
    void clear() {
        ENTERED.clear();
        RETRYING.clear();
        RETRIED.clear();
        RETRIED_METHODS.clear();
        CAUGHT.clear();
        SET.clear();
        SET_ON.clear();
        REFERENCED.clear();
        CLEARED.set(0);
        PROBED.set(0);
    }

    private static Class<?> woven(Class<?> type) {
        return new ByteBuddy()
                .redefine(type)
                .visit(InterruptHandlerWeaver.of(StubHooks.class))
                .make()
                .load(InterruptHandlerWeaverTest.class.getClassLoader(),
                        ClassLoadingStrategy.Default.CHILD_FIRST)
                .getLoaded();
    }

    private static String entered(Object sample, String method) throws Exception {
        ENTERED.clear();
        sample.getClass().getMethod(method).invoke(sample);
        return String.join(";", ENTERED);
    }

    @Test
    @DisplayName("the hook resolves against the real hooks class")
    void realHooksClassHasTheHook() {
        InterruptHandlerWeaver.of(AgentThreadHooks.class);
    }

    @Test
    @DisplayName("each swallowing shape is named once per call, with its method and line")
    void swallowingShapesAreNamed() throws Exception {
        Object sample = woven(InterruptHandlingShapes.class).getConstructor().newInstance();
        String owner = InterruptHandlingShapes.class.getName();

        for (String method : List.of("swallowEmpty", "swallowLogged", "swallowByReturning",
                "swallowInAMultiCatch", "restoreOnOnePathOnly", "callAnUninterruptibleMethod")) {
            String entered = entered(sample, method);
            assertTrue(entered.startsWith(owner + "." + method + ":"),
                    method + " neither rethrows nor restores the flag, so its method start must "
                            + "hand its location to the hook; got '" + entered + "'");
            int line = Integer.parseInt(entered.substring(entered.lastIndexOf(':') + 1));
            assertTrue(line > 0, "the location carries the handler's line: " + entered);
            assertEquals(1, ENTERED.size(), method + " has one swallowing handler: " + ENTERED);
        }
    }

    @Test
    @DisplayName("restoring, rethrowing and unrelated handlers are left alone")
    void handledShapesAreNotNamed() throws Exception {
        Object sample = woven(InterruptHandlingShapes.class).getConstructor().newInstance();

        for (String method : List.of("restoreTheFlag", "restoreThroughAHelper", "wrapAndThrow",
                "rethrow", "catchesSomethingElse", "restoreLaterInFinally")) {
            assertEquals("", entered(sample, method),
                    method + " rethrows or restores the flag, or catches something else, so "
                            + "nothing may be inserted for it");
        }
        assertEquals(6, sample.getClass().getField("calls").getInt(sample),
                "the handled shapes still ran their bodies once each");
    }

    @Test
    @DisplayName("a handler that restores the flag inside an outer catch is not named, an empty one is")
    void anOuterCatchDoesNotMakeARestoringHandlerSwallow() throws Exception {
        // The walk added an edge to the outer handler from every instruction its range covers, so
        // the inner handler's ASTORE, before interrupt() is reached, led to a return (#1417).
        Object sample = woven(InterruptHandlingShapes.class).getConstructor().newInstance();

        assertEquals("", entered(sample, "restoreInsideAnOuterCatch"),
                "the handler restores the flag; only a call can throw into the outer catch first");
        assertTrue(entered(sample, "swallowInsideAnOuterCatch")
                        .startsWith(InterruptHandlingShapes.class.getName() + ".swallowInsideAnOuterCatch:"),
                "an empty handler still swallows with an outer catch around it");
    }

    @Test
    @DisplayName("a handler that throws or restores inside an unrelated outer catch is not named (#1761)")
    void anUnrelatedOuterCatchDoesNotTakeWhatTheHandlerThrows() throws Exception {
        Object sample = woven(InterruptHandlingShapes.class).getConstructor().newInstance();

        for (String method : List.of("wrapInsideAnUnrelatedCatch", "wrapWithAMessageInsideAnUnrelatedCatch",
                "logAndRethrowInsideAnUnrelatedCatch", "logAndRestoreInsideAnUnrelatedCatch")) {
            assertEquals("", entered(sample, method),
                    method + " hands the interrupt on; the outer catch does not take what it throws");
        }
    }

    @Test
    @DisplayName("a wrapper that an outer catch takes, or a handler that only logs, is still named (#1761)")
    void aWrapperTheOuterCatchTakesIsSwallowed() throws Exception {
        Object sample = woven(InterruptHandlingShapes.class).getConstructor().newInstance();

        for (String method : List.of("wrapCaughtByItsOwnType", "wrapCaughtByASupertype",
                "wrapCaughtByTheSecondCatch", "logOnlyInsideAnUnrelatedCatch",
                "restoreOnlyIfTheNextCallSucceeds")) {
            assertTrue(entered(sample, method)
                            .startsWith(InterruptHandlingShapes.class.getName() + "." + method + ":"),
                    method + " returns with the interrupt lost; got " + ENTERED);
        }
    }

    @Test
    @DisplayName("a handler that keeps the exception for later is judged by what the later code does with it (#1606)")
    void aStoredExceptionIsFollowed() throws Exception {
        Object sample = woven(InterruptHandlingShapes.class).getConstructor().newInstance();

        assertEquals("", entered(sample, "storeThenRestoreOrRethrow"),
                "the handler keeps the exception in a local, and every path on which that local "
                        + "is set restores the flag or throws it: tomcat-jdbc's poll");
        assertEquals("", entered(sample, "storeThenRethrowUnlessNull"),
                "the same with the null test the other way round, an IFNONNULL");
        assertTrue(entered(sample, "storeThenDrop")
                        .startsWith(InterruptHandlingShapes.class.getName() + ".storeThenDrop:"),
                "keeping the exception and only logging it still loses the interrupt");
    }

    @Test
    @DisplayName("a run() that returns on interrupt is a thread's own policy and is not named")
    void threadRunExitIsNotNamed() throws Exception {
        Runnable worker = (Runnable) woven(InterruptHandlingShapes.Worker.class)
                .getConstructor().newInstance();
        worker.run();
        assertTrue(ENTERED.isEmpty(),
                "Worker.run returns when interrupted, which ends the thread's own loop: the one "
                        + "place an interrupt may be consumed. Got " + ENTERED);
    }

    @Test
    @DisplayName("a retry inside a handler is judged with what the handler already set (#1843)")
    void aRetryInsideAHandlerKeepsWhatTheHandlerSet() throws Exception {
        Object sample = woven(InterruptHandlingShapes.class).getConstructor().newInstance();

        assertEquals("", entered(sample, "retryInsideTheHandlerRestoresInFinally"),
                "the inner catch runs only after the outer one set the flag, so the finally restores "
                        + "on every path: RDF4J's SailSourceBranch");
        assertEquals("", entered(sample, "retryInsideTheHandlerKeepsTheException"),
                "the inner catch restores and throws, and the code after the outer one restores and "
                        + "throws what it kept: RDF4J's AbstractSailConnection.rollback");
        String swallowed = entered(sample, "retryInsideTheHandlerWithoutTheFlag");
        assertTrue(swallowed.startsWith(InterruptHandlingShapes.class.getName()
                        + ".retryInsideTheHandlerWithoutTheFlag:"),
                "without the flag the finally restores nothing, so the retry still loses the "
                        + "interrupt; got " + swallowed);
    }

    @Test
    @DisplayName("a handler that hands the exception to a helper named to throw it is not named (#1821)")
    void aSneakyThrowHelperHandsTheInterruptOn() throws Exception {
        Object sample = woven(InterruptHandlingShapes.class).getConstructor().newInstance();

        assertEquals("", entered(sample, "rethrowThroughASneakyHelper"),
                "throwException(e) always throws e, as SOFAJRaft's ThrowUtil does, so the caller sees "
                        + "the interrupt; the code after the call is not a path the handler can take");
        for (String method : List.of("swallowThroughAConditionalThrowHelper", "swallowThroughALogThrowableHelper")) {
            assertTrue(entered(sample, method)
                            .startsWith(InterruptHandlingShapes.class.getName() + "." + method + ":"),
                    method + " returns from its helper with the interrupt lost; got " + ENTERED);
        }
    }

    @Test
    @DisplayName("a handler that restores the flag and goes round the loop again is named at its method's start (#2009)")
    void aRestoreThatRetriesIsNamed() throws Exception {
        Object sample = woven(InterruptHandlingShapes.class).getConstructor().newInstance();
        String owner = InterruptHandlingShapes.class.getName();

        assertEquals(3, sample.getClass().getMethod("restoreAndRetryInALoop").invoke(sample),
                "no interrupt arrived, so every permit was taken");
        assertEquals(1, RETRYING.size(), "one retrying handler, named once per call: " + RETRYING);
        String location = RETRYING.peek();
        assertTrue(location.startsWith(owner + ".restoreAndRetryInALoop:"), location);
        assertTrue(Integer.parseInt(location.substring(location.lastIndexOf(':') + 1)) > 0, location);
        assertEquals("", String.join(";", ENTERED),
                "the handler restores the flag, so it is not a swallowing one");
        assertTrue(RETRIED.isEmpty(), "no interrupt arrived, so the handler never ran: " + RETRIED);
    }

    @Test
    @DisplayName("a retrying handler announces each run of it, so a second one in a call shows the retry threw at once (#2009)")
    void aRetriedHandlerAnnouncesEachRun() throws Exception {
        Object sample = woven(InterruptHandlingShapes.class).getConstructor().newInstance();
        Thread.currentThread().interrupt();
        Object got;
        try {
            got = sample.getClass().getMethod("restoreAndRetryInALoop").invoke(sample);
        } finally {
            Thread.interrupted(); // the handler restored it; this test's thread must not keep it
        }
        assertEquals(0, got, "with the flag restored every retried acquire threw at once");
        assertEquals(3, RETRIED.size(), "the handler restored once per element: " + RETRIED);
        assertEquals(1, RETRIED.stream().distinct().count(), RETRIED.toString());
        assertEquals(RETRYING.peek(), RETRIED.peek(), "the handler names the location its method start named");
    }

    @Test
    @DisplayName("a restore through a local that only ever holds this thread retries too (#2118)")
    void aRestoreThroughAStoredSelfIsNamedRetrying() throws Exception {
        Object sample = woven(InterruptHandlingShapes.class).getConstructor().newInstance();
        String owner = InterruptHandlingShapes.class.getName();
        Thread.currentThread().interrupt();
        Object got;
        try {
            got = sample.getClass().getMethod("restoreThroughAStoredSelfAndRetry").invoke(sample);
        } finally {
            Thread.interrupted(); // the handler restored it; this test's thread must not keep it
        }
        assertEquals(0, got, "with the flag restored every retried acquire threw at once");
        assertEquals(1, RETRYING.size(), "one retrying handler, named once per call: " + RETRYING);
        assertTrue(RETRYING.peek().startsWith(owner + ".restoreThroughAStoredSelfAndRetry:"), RETRYING.toString());
        assertEquals(3, RETRIED.size(), "the handler restored once per element: " + RETRIED);
    }

    @Test
    @DisplayName("an interrupt through a local that may hold another thread is not a retry (#2118)")
    void anInterruptThroughALocalThatMayHoldAPeerIsNotNamed() throws Exception {
        Object sample = woven(InterruptHandlingShapes.class).getConstructor().newInstance();

        sample.getClass().getMethod("interruptALocalPeerAndRetry").invoke(sample);
        assertTrue(RETRYING.isEmpty(), "the local holds the peer: " + RETRYING);
        sample.getClass().getMethod("interruptALocalSometimesAPeerAndRetry", boolean.class).invoke(sample, false);
        assertTrue(RETRYING.isEmpty(), "one store to the local is the peer: " + RETRYING);
        sample.getClass().getMethod("interruptATernaryLocalAndRetry", boolean.class).invoke(sample, false);
        assertTrue(RETRYING.isEmpty(), "the one store is reached from a ternary's two arms: " + RETRYING);
        sample.getClass().getMethod("interruptAParameterAndRetry", long.class, Thread.class,
                java.util.concurrent.Semaphore.class).invoke(null, 0L, null, new java.util.concurrent.Semaphore(1));
        assertTrue(RETRYING.isEmpty(), "a static method's parameter may be any thread: " + RETRYING);
        sample.getClass().getMethod("interruptAParameterOfAnInstanceAndRetry", long.class, Thread.class)
                .invoke(sample, 0L, null);
        assertTrue(RETRYING.isEmpty(), "an instance method's parameter may be any thread: " + RETRYING);
    }

    @Test
    @DisplayName("a handler that restores and leaves the loop, or a handler outside one, is not named (#2009)")
    void aRestoreThatLeavesIsNotNamedRetrying() throws Exception {
        Object sample = woven(InterruptHandlingShapes.class).getConstructor().newInstance();

        for (String method : List.of("restoreAndBreakOutOfTheLoop", "restoreAndThrowOutOfTheLoop",
                "restoreAndLetTheLoopConditionStop", "restoreAndSetALocalStop",
                "countTheInterruptAndRetry", "interruptAPeerAndRetry",
                "restoreTheFlag", "restoreThroughAHelper", "restoreLaterInFinally",
                "retryInsideTheHandlerRestoresInFinally")) {
            RETRYING.clear();
            sample.getClass().getMethod(method).invoke(sample);
            assertTrue(RETRYING.isEmpty(), method + " does not go back into the call it caught from "
                    + "with the flag set; got " + RETRYING);
        }
    }

    @Test
    @DisplayName("a catch shared with other exceptions counts only the runs that restored the flag (#2009)")
    void aMultiCatchCountsOnlyRestores() throws Exception {
        Object sample = woven(InterruptHandlingShapes.class).getConstructor().newInstance();

        assertEquals(0, sample.getClass().getMethod("restoreOnlyAnInterruptInAMultiCatch").invoke(sample));
        assertEquals(1, RETRYING.size(), "the interrupt path restores and retries: " + RETRYING);
        assertTrue(RETRIED.isEmpty(), "three timeouts took the catch and restored nothing, so no retry "
                + "threw at once: " + RETRIED);
    }
    private static Object invokeAndClearTheFlag(Object sample, String method) throws Exception {
        try {
            return sample.getClass().getMethod(method).invoke(sample);
        } finally {
            Thread.interrupted(); // the shape left it set; this test's thread must not keep it
        }
    }

    @Test
    @DisplayName("a loop's catch that leaves the loop is named at its start; the flag a task set is named where it was set (#1964)")
    void aLoopThatStopsOnAnInterruptIsNamed() throws Exception {
        Object sample = woven(InterruptHandlingShapes.class).getConstructor().newInstance();
        String owner = InterruptHandlingShapes.class.getName();

        assertEquals(1, invokeAndClearTheFlag(sample, "dispatchUntilInterrupted"),
                "the first task set the flag, so the next take threw at once");
        assertEquals(1, CAUGHT.size(), CAUGHT.toString());
        String caught = CAUGHT.peek();
        assertTrue(caught.startsWith("java.lang.InterruptedException|" + owner + ".dispatchUntilInterrupted:"),
                "the catch returns out of the loop around the take, so it names its location: " + caught);
        assertTrue(SET.stream().anyMatch(s -> s.startsWith(owner + ".interruptThisThread:")),
                "the task's interrupt() is named where it ran: " + SET);
        assertTrue(SET.stream().anyMatch(s -> s.startsWith(owner + ".dispatchUntilInterrupted:")),
                "so is the catch's own restore, after the catch was named: " + SET);
    }

    @Test
    @DisplayName("an interrupt() through a stored Thread is handed its receiver; currentThread().interrupt() keeps its own hook (#2098)")
    void anInterruptThroughAStoredThreadIsNamed() throws Exception {
        Object sample = woven(InterruptHandlingShapes.class).getConstructor().newInstance();
        String owner = InterruptHandlingShapes.class.getName();

        invokeAndClearTheFlag(sample, "interruptThroughAStoredReference");
        assertEquals(1, SET_ON.size(), SET_ON.toString());
        assertTrue(SET_ON.peek().startsWith("self|" + owner + ".interruptThroughAStoredReference:"),
                "the stored reference is this thread, so the hook is handed it with the call's location: " + SET_ON);
        assertTrue(SET.isEmpty(), "not the currentThread() form, so its hook did not run: " + SET);

        SET_ON.clear();
        sample.getClass().getMethod("interruptAnotherThread").invoke(sample);
        assertEquals(1, SET_ON.size(), SET_ON.toString());
        assertTrue(SET_ON.peek().startsWith("other|"), "another thread's interrupt is handed that thread: " + SET_ON);

        SET_ON.clear();
        invokeAndClearTheFlag(sample, "catchAnExceptionAroundASleep");
        assertTrue(SET_ON.isEmpty(), "Thread.currentThread().interrupt() goes to its own hook only, once: " + SET_ON);
        assertFalse(SET.isEmpty(), SET.toString());
    }

    @Test
    @DisplayName("a self::interrupt method reference runs through the hook, which still interrupts, and so does an unbound Thread::interrupt (#2118, #2146)")
    void aBoundInterruptReferenceIsNamed() throws Exception {
        Object sample = woven(InterruptHandlingShapes.class).getConstructor().newInstance();
        String owner = InterruptHandlingShapes.class.getName();

        sample.getClass().getMethod("interruptThroughABoundReference").invoke(sample);
        assertTrue(Thread.interrupted(), "the hook interrupts the thread the reference was bound to");
        assertEquals(1, REFERENCED.size(), REFERENCED.toString());
        assertTrue(REFERENCED.peek().startsWith("self|" + owner + ".interruptThroughABoundReference:"),
                "the reference is bound to this thread and names where it was made: " + REFERENCED);

        REFERENCED.clear();
        sample.getClass().getMethod("interruptThroughASubclassTypedReference").invoke(sample);
        assertEquals(1, REFERENCED.size(), "a subclass-typed receiver links and reaches the hook: " + REFERENCED);
        assertTrue(REFERENCED.peek().startsWith("other|"), REFERENCED.toString());

        REFERENCED.clear();
        Thread waker = (Thread) woven(InterruptHandlingShapes.Waker.class).getConstructor().newInstance();
        waker.start();
        waker.join(10_000);
        assertEquals(1, REFERENCED.size(), "this::interrupt in a Thread subclass links: " + REFERENCED);
        assertTrue(REFERENCED.peek().startsWith("self|" + InterruptHandlingShapes.Waker.class.getName() + ".run:"),
                REFERENCED.toString());

        REFERENCED.clear();
        sample.getClass().getMethod("interruptThroughAnUnboundReference").invoke(sample);
        assertTrue(Thread.interrupted(), "the unbound reference still interrupts");
        assertEquals(1, REFERENCED.size(), "an unbound Thread::interrupt reaches the hook: " + REFERENCED);
        assertTrue(REFERENCED.peek().startsWith("self|" + owner + ".interruptThroughAnUnboundReference:"),
                "applied to this thread, and names where the reference was made: " + REFERENCED);

        REFERENCED.clear();
        sample.getClass().getMethod("interruptAnotherThroughAnUnboundReference").invoke(sample);
        assertFalse(Thread.currentThread().isInterrupted(), "the other thread was interrupted, not this one");
        assertEquals(1, REFERENCED.size(), "a reference typed for a subclass links and reaches the hook: " + REFERENCED);
        assertTrue(REFERENCED.peek().startsWith("other|" + owner + ".interruptAnotherThroughAnUnboundReference:"),
                REFERENCED.toString());

        SET_ON.clear();
        Thread viaSuper = (Thread) woven(InterruptHandlingShapes.SuperInterruptingThread.class).getConstructor().newInstance();
        viaSuper.start();
        viaSuper.join(10_000);
        assertEquals(1, SET_ON.size(), "super::interrupt's invokespecial reaches the receiver hook: " + SET_ON);
        assertTrue(SET_ON.peek().startsWith("self|" + InterruptHandlingShapes.SuperInterruptingThread.class.getName() + "."),
                SET_ON.toString());
    }

    @Test
    @DisplayName("an interrupt() override's super.interrupt() is not hooked again, and a reference to the override is followed (#2146 review)")
    void anInterruptOverrideIsFollowedOnce() throws Exception {
        Class<?> type = woven(InterruptHandlingShapes.OverridingThread.class);
        String owner = InterruptHandlingShapes.OverridingThread.class.getName();

        Thread callsItself = (Thread) type.getConstructor(int.class).newInstance(0);
        callsItself.start();
        callsItself.join(10_000);
        assertEquals(1, SET_ON.size(), "the call site is followed, the override's super.interrupt() is not: " + SET_ON);
        assertTrue(SET_ON.peek().startsWith("self|" + owner + ".run:"), SET_ON.toString());

        SET_ON.clear();
        Thread throughAReference = (Thread) type.getConstructor(int.class).newInstance(1);
        throughAReference.start();
        throughAReference.join(10_000);
        assertEquals(1, REFERENCED.size(), "OverridingThread::interrupt names the subclass and still links: " + REFERENCED);
        assertTrue(REFERENCED.peek().startsWith("self|" + owner + ".run:"), REFERENCED.toString());
        assertTrue(SET_ON.isEmpty(), "and the override it runs is not hooked again: " + SET_ON);

        REFERENCED.clear();
        Object sample = woven(InterruptHandlingShapes.class).getConstructor().newInstance();
        sample.getClass().getMethod("interruptAnOverridingThreadThroughAnUnboundReference").invoke(sample);
        assertFalse(Thread.currentThread().isInterrupted(), "the other thread was interrupted, not this one");
        assertEquals(1, REFERENCED.size(), REFERENCED.toString());
        assertTrue(REFERENCED.peek().startsWith("other|"), REFERENCED.toString());
    }

    @Test
    @DisplayName("a Thread subclass's own interrupt() and interrupted() reach the hooks, though javac names the subclass (#2118)")
    void aThreadSubclassesOwnInterruptIsNamed() throws Exception {
        Class<?> type = woven(InterruptHandlingShapes.SelfInterruptingThread.class);
        String owner = InterruptHandlingShapes.SelfInterruptingThread.class.getName();

        Thread self = (Thread) type.getConstructor().newInstance();
        self.start();
        self.join(10_000);
        assertEquals(1, SET_ON.size(), SET_ON.toString());
        assertTrue(SET_ON.peek().startsWith("self|" + owner + ".run:"),
                "interrupt() inside the subclass is the thread setting its own flag: " + SET_ON);
        assertEquals(1, CLEARED.get(), "and interrupted() inside it is the clear");

        SET_ON.clear();
        Thread other = (Thread) type.getConstructor().newInstance();
        type.getMethod("interruptAnother", type).invoke(null, other);
        assertEquals(1, SET_ON.size(), SET_ON.toString());
        assertTrue(SET_ON.peek().startsWith("other|"), "an interrupt of another instance is handed that thread: " + SET_ON);
    }

    @Test
    @DisplayName("an interrupt() whose receiver meets at a join is handed it, not taken as this thread's (#2098 review)")
    void anInterruptAtAJoinIsHandedItsReceiver() throws Exception {
        Object sample = woven(InterruptHandlingShapes.class).getConstructor().newInstance();
        java.lang.reflect.Method either = sample.getClass().getMethod("interruptEitherThread", boolean.class);

        either.invoke(sample, true);
        assertTrue(SET.isEmpty(), "currentThread() was on the branch not taken, so this thread set nothing: " + SET);
        assertEquals(1, SET_ON.size(), SET_ON.toString());
        assertTrue(SET_ON.peek().startsWith("other|"), "the receiver is handed over and checked: " + SET_ON);

        SET_ON.clear();
        either.invoke(sample, false);
        Thread.interrupted();
        assertTrue(SET_ON.peek() != null && SET_ON.peek().startsWith("self|"),
                "the other branch hands this thread, which the hook then counts as its own: " + SET_ON);
    }

    @Test
    @DisplayName("Thread.interrupted() is counted, and a loop that clears the flag runs every task (#1964)")
    void clearingTheFlagIsCounted() throws Exception {
        Object sample = woven(InterruptHandlingShapes.class).getConstructor().newInstance();

        assertEquals(2, invokeAndClearTheFlag(sample, "dispatchClearingTheFlag"));
        assertEquals(2, CLEARED.get(), "one Thread.interrupted() per task");
        assertTrue(CAUGHT.isEmpty(), "nothing threw: " + CAUGHT);
    }

    @Test
    @DisplayName("a catch outside a loop, a loop inside the try, a retrying catch and a catch of Exception name no loop to stop (#1964)")
    void aCatchThatStopsNoLoopIsNamedWithoutOne() throws Exception {
        Object sample = woven(InterruptHandlingShapes.class).getConstructor().newInstance();

        invokeAndClearTheFlag(sample, "restoreAfterASleepOutsideALoop");
        invokeAndClearTheFlag(sample, "catchAnExceptionAroundASleep");
        invokeAndClearTheFlag(sample, "waitAfterALoopInsideTheTry");
        Thread.currentThread().interrupt();
        assertEquals(0, invokeAndClearTheFlag(sample, "restoreAndRetryInALoop"));
        assertEquals(java.util.Collections.nCopies(6, "java.lang.InterruptedException|null"),
                List.copyOf(CAUGHT), "one catch each for the first three, three for the retrying loop, none "
                        + "stopping a loop: the third has a loop inside its try, not around it");
    }

    @Test
    @DisplayName("each call a loop-leaving catch protects is probed; a catch that stops no loop probes nothing (#2117)")
    void onlyCallsALoopExitProtectsAreProbed() throws Exception {
        Object sample = woven(InterruptHandlingShapes.class).getConstructor().newInstance();

        invokeAndClearTheFlag(sample, "restoreAfterASleepOutsideALoop");
        invokeAndClearTheFlag(sample, "catchAnExceptionAroundASleep");
        assertEquals(0, PROBED.get(), "neither catch leaves a loop, so the calls they protect are not probed");

        invokeAndClearTheFlag(sample, "dispatchUntilInterrupted");
        assertEquals(3, PROBED.get(), "the take and the task's run on the first pass, the take on the second: "
                + PROBED.get());

        PROBED.set(0);
        SET_ON.clear();
        invokeAndClearTheFlag(sample, "constructAndInterruptInsideALoop");
        assertEquals(3, PROBED.get(), "String.valueOf, the take and setLength are probed; the StringBuilder's "
                + "constructor and the Thread.interrupt() are not (#2117 review): " + PROBED.get());
        assertEquals(1, SET_ON.size(), SET_ON.toString());
    }

    @Test
    @DisplayName("an interrupt passing through a finally is taken there, before a probe in it reads the flag (#2117 review)")
    void aFinallyTakesTheInterruptBeforeItsProbes() throws Exception {
        Object sample = woven(InterruptHandlingShapes.class).getConstructor().newInstance();
        String owner = InterruptHandlingShapes.class.getName();

        Thread.currentThread().interrupt();
        invokeAndClearTheFlag(sample, "takeUnderALockUntilInterrupted");
        List<String> caught = List.copyOf(CAUGHT);
        assertEquals(2, caught.size(), caught.toString());
        assertEquals("java.lang.InterruptedException|null", caught.get(0),
                "the finally takes the interrupt in flight first, with no loop to name");
        assertTrue(caught.get(1).startsWith("java.lang.InterruptedException|" + owner
                + ".takeUnderALockUntilInterrupted:"), "then the loop's catch, which leaves the loop: " + caught);
        assertEquals(3, PROBED.get(), "the lock() and the take, then the unlock() in the finally the "
                + "interrupt passed through: " + PROBED.get());
    }

    @Test
    @DisplayName("a Thread subclass's own interrupt() inside a protected range is the set, not a probed call (#2118 review)")
    void aThreadSubclassesInterruptInARangeIsNotProbed() throws Exception {
        Class<?> type = woven(InterruptHandlingShapes.SelfInterruptingThread.class);
        Object unstarted = type.getConstructor().newInstance();
        java.util.concurrent.BlockingQueue<String> work =
                new java.util.concurrent.LinkedBlockingQueue<>(List.of("one"));

        type.getMethod("interruptInsideALoop", java.util.concurrent.BlockingQueue.class).invoke(unstarted, work);
        assertEquals(1, PROBED.get(), "the take is probed and the subclass's interrupt() is not, as a call "
                + "owned by Thread is not: " + PROBED.get());
        assertEquals(1, SET_ON.size(), SET_ON.toString());
        assertTrue(SET_ON.peek().startsWith("other|"), "the unstarted instance is not this thread: " + SET_ON);
    }

    @Test
    @DisplayName("currentThread() named on a Thread subclass is Thread's: the interrupt after it is this thread's (#2118 review)")
    void aSubclassesCurrentThreadIsThreads() throws Exception {
        Class<?> type = woven(InterruptHandlingShapes.SelfInterruptingThread.class);
        try {
            type.getMethod("interruptThroughTheSubclassesCurrentThread").invoke(null);
        } finally {
            Thread.interrupted();
        }
        assertEquals(1, SET.size(), "the currentThread().interrupt() form, through its own hook: " + SET);
        assertTrue(SET_ON.isEmpty(), SET_ON.toString());
    }

    @Test
    @DisplayName("statics that hide Thread's, and a class that is no thread, are not Thread's calls (#2118 review)")
    void hidingStaticsAndNonThreadsAreNotThreadsCalls() throws Exception {
        woven(InterruptHandlingShapes.HidingThread.class).getMethod("callTheHidingStatics").invoke(null);
        assertTrue(SET.isEmpty(), "the hiding currentThread() may return another thread: " + SET);
        assertEquals(0, CLEARED.get(), "the hiding interrupted() does not touch the flag");
        assertEquals(1, SET_ON.size(), "the interrupt() after it is a receiver-checked one: " + SET_ON);
        assertTrue(SET_ON.peek().startsWith("other|"), SET_ON.toString());

        SET_ON.clear();
        Object notAThread = woven(InterruptHandlingShapes.NotAThread.class).getConstructor().newInstance();
        assertEquals(true, notAThread.getClass().getMethod("stopThroughItsOwnMethods").invoke(notAThread),
                "the class verifies and runs: a receiver handed to a Thread parameter would not");
        assertTrue(SET_ON.isEmpty() && SET.isEmpty(), "no thread was interrupted: " + SET_ON + SET);
        assertEquals(0, CLEARED.get());
    }

    /** Hooks without the probe, as a library older than the agent would have (#2117 review). */
    public static class HooksWithoutTheProbe {
        public static void interruptSwallowingMethodEntered(String locations) { }

        public static void interruptRetryingMethodEntered(String locations) { }

        public static void interruptRetryingFlagRestored(String methodLocations, String location) { }

        public static void interruptCaught(Throwable caught, String loopExit) { }

        public static void interruptSetOnThisThread(String location) { }

        public static void interruptFlagCleared(boolean wasSet) { }

        public static void interruptSetOnThread(Thread target, String location) { }

        public static void interruptThroughAMethodReference(Thread target, String location) { }
    }

    @Test
    @DisplayName("a hooks class without the probe is refused, not woven into a call that fails in user code (#2117 review)")
    void hooksWithoutTheProbeAreRefused() {
        IllegalStateException refused = assertThrows(IllegalStateException.class,
                () -> InterruptHandlerWeaver.of(HooksWithoutTheProbe.class));
        assertTrue(refused.getMessage().contains(InterruptHandlerWeaver.PROBE_HOOK), refused.getMessage());
    }

    /** Hooks without the unbound-reference target, as a library older than the agent would have (#2146). */
    public static class HooksWithoutTheUnboundReference {
        public static void interruptSwallowingMethodEntered(String locations) { }

        public static void interruptRetryingMethodEntered(String locations) { }

        public static void interruptRetryingFlagRestored(String methodLocations, String location) { }

        public static void interruptCaught(Throwable caught, String loopExit) { }

        public static void interruptSetOnThisThread(String location) { }

        public static void interruptFlagCleared(boolean wasSet) { }

        public static void interruptSetOnThread(Thread target, String location) { }

        public static void interruptThroughAMethodReference(Thread target, String location) { }

        public static void interruptCallProtected() { }
    }

    @Test
    @DisplayName("a hooks class without the unbound-reference target is refused (#2146)")
    void hooksWithoutTheUnboundReferenceAreRefused() {
        IllegalStateException refused = assertThrows(IllegalStateException.class,
                () -> InterruptHandlerWeaver.of(HooksWithoutTheUnboundReference.class));
        assertTrue(refused.getMessage().contains(InterruptHandlerWeaver.UNBOUND_REFERENCE_HOOK), refused.getMessage());
    }

    /** Hooks without the method-reference target, as a library older than the agent would have (#2118 review). */
    public static class HooksWithoutTheReference {
        public static void interruptSwallowingMethodEntered(String locations) { }

        public static void interruptRetryingMethodEntered(String locations) { }

        public static void interruptRetryingFlagRestored(String methodLocations, String location) { }

        public static void interruptCaught(Throwable caught, String loopExit) { }

        public static void interruptSetOnThisThread(String location) { }

        public static void interruptFlagCleared(boolean wasSet) { }

        public static void interruptSetOnThread(Thread target, String location) { }

        public static void interruptCallProtected() { }
    }

    @Test
    @DisplayName("a hooks class without the method-reference target is refused (#2118 review)")
    void hooksWithoutTheReferenceAreRefused() {
        IllegalStateException refused = assertThrows(IllegalStateException.class,
                () -> InterruptHandlerWeaver.of(HooksWithoutTheReference.class));
        assertTrue(refused.getMessage().contains(InterruptHandlerWeaver.REFERENCE_HOOK), refused.getMessage());
    }

    @Test
    @DisplayName("a thread's run loop that returns on an interrupt names its catch as a loop exit (#1964)")
    void aRunLoopThatReturnsIsALoopExit() throws Exception {
        Runnable worker = (Runnable) woven(InterruptHandlingShapes.Worker.class).getConstructor().newInstance();
        Thread.currentThread().interrupt();
        try {
            worker.run();
        } finally {
            Thread.interrupted();
        }
        assertEquals(1, CAUGHT.size(), CAUGHT.toString());
        assertTrue(CAUGHT.peek().startsWith("java.lang.InterruptedException|"
                + InterruptHandlingShapes.Worker.class.getName() + ".run:"), CAUGHT.toString());
    }
}
