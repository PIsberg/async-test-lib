package kotlinx.coroutines.flow;

import kotlin.coroutines.Continuation;

/**
 * The shape kotlinx's {@code FlowCollector} has where the woven {@code emit} hook calls it (#2194).
 * kotlinx is not on the library's test class path.
 */
public interface FlowCollector {

    /**
     * Emits a value.
     *
     * @param value        the value
     * @param continuation the caller's continuation
     * @return a result, or {@code COROUTINE_SUSPENDED}
     */
    Object emit(Object value, Continuation continuation);
}
