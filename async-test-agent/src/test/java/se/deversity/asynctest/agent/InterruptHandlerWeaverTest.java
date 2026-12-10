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
    }

    @BeforeEach
    void clear() {
        ENTERED.clear();
        RETRYING.clear();
        RETRIED.clear();
        RETRIED_METHODS.clear();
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
}
