package kotlin.coroutines;

/**
 * The name kotlin stdlib's {@code Continuation} has, for {@code AgentCoroutineHooks}, which binds a
 * coroutine step by class name; the library's tests have no Kotlin on the class path (#1236).
 */
public interface Continuation {
}
