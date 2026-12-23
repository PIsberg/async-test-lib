package kotlin.coroutines.intrinsics;

/**
 * The name kotlin stdlib's {@code CoroutineSingletons} has, whose {@code COROUTINE_SUSPENDED} a
 * suspending call returns when it suspends; the library's tests have no Kotlin on the class path
 * (#2194).
 */
public enum CoroutineSingletons {
    /** What a suspending call returns when it suspended. */
    COROUTINE_SUSPENDED
}
