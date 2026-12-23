package kotlin.coroutines;

/**
 * The name kotlin stdlib's {@code Continuation} has, for {@code AgentCoroutineHooks}, which binds a
 * coroutine step by class name; the library's tests have no Kotlin on the class path (#1236).
 */
public interface Continuation {

    /**
     * {@return the coroutine's context, which a step's {@code Job} is read from (#2202)} This stand-in's
     * has no elements unless a test overrides it.
     */
    default CoroutineContext getContext() {
        return key -> null;
    }
}
