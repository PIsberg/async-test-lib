package kotlin.coroutines.jvm.internal;

import kotlin.coroutines.Continuation;

/**
 * The shape kotlin stdlib's {@code BaseContinuationImpl} has where {@code AgentCoroutineHooks} reads
 * it: a protected {@code invokeSuspend(Object)}, which the woven {@code resumeWith} calls through the
 * hook (#1007, #1236). Kotlin is not on the library's test class path.
 */
public abstract class BaseContinuationImpl implements Continuation {

    /**
     * One step of the coroutine.
     *
     * @param result the value or failure the step is resumed with
     * @return what the step returned
     */
    protected abstract Object invokeSuspend(Object result);

    /**
     * Runs one step, as kotlin's does, so a step has this class's frame on its stack (#2207 review).
     *
     * @param result the value the step is resumed with
     */
    public final void resumeWith(Object result) {
        invokeSuspend(result);
    }
}
