package se.deversity.asynctest;

import kotlin.coroutines.jvm.internal.BaseContinuationImpl;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * A coroutine step marks its continuation on the thread for its length (#1236), so a coroutine call
 * in a non-suspend function the step calls, a helper's {@code Mutex.tryLock}, can name its coroutine.
 * The continuation is a stand-in with stdlib's class name: the library's tests have no Kotlin.
 */
class RunningContinuationTest {

    /** A step that notes what the thread was marked with while it ran, and may run another step. */
    private static final class Noting extends BaseContinuationImpl {
        @Nullable Object during;
        @Nullable Object afterInner;
        @Nullable Noting inner;

        @Override
        protected Object invokeSuspend(Object result) {
            during = AgentCoroutineHooks.runningContinuation();
            if (inner != null) {
                try {
                    AgentCoroutineHooks.coroutineStep(inner, result);
                } catch (Throwable thrown) {
                    throw new IllegalStateException(thrown);
                }
                afterInner = AgentCoroutineHooks.runningContinuation();
            }
            return result;
        }
    }

    @Test
    void aStepMarksItsContinuationForItsLengthOnly() throws Throwable {
        assertNull(AgentCoroutineHooks.runningContinuation(), "no step, nothing marked");
        Noting step = new Noting();

        assertEquals("resumed", AgentCoroutineHooks.coroutineStep(step, "resumed"),
                "the step returns what invokeSuspend returned");
        assertSame(step, step.during, "the thread named the continuation whose step it ran");
        assertNull(AgentCoroutineHooks.runningContinuation(), "and forgot it once the step returned");
    }

    @Test
    void aNestedStepRestoresTheOuterOne() throws Throwable {
        Noting outer = new Noting();
        outer.inner = new Noting();

        AgentCoroutineHooks.coroutineStep(outer, "resumed");

        assertSame(outer.inner, outer.inner.during, "inside the inner step, the inner continuation");
        assertSame(outer, outer.afterInner, "after it, the outer one again");
        assertNull(AgentCoroutineHooks.runningContinuation());
    }

    @Test
    void aStepThatThrowsStillForgetsItsContinuation() {
        BaseContinuationImpl failing = new BaseContinuationImpl() {
            @Override
            protected Object invokeSuspend(Object result) {
                throw new IllegalArgumentException("the step failed");
            }
        };

        try {
            AgentCoroutineHooks.coroutineStep(failing, "resumed");
        } catch (Throwable expected) {
            assertEquals("the step failed", expected.getMessage());
        }
        assertNull(AgentCoroutineHooks.runningContinuation(), "restored in a finally");
    }
}
