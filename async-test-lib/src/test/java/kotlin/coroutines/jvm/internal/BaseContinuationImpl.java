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
}
