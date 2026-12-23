package kotlinx.coroutines.channels;

import kotlin.coroutines.Continuation;

import java.util.concurrent.CancellationException;

/**
 * The shape kotlinx's {@code ReceiveChannel} has where the woven hooks call it (#2194). kotlinx is
 * not on the library's test class path.
 */
public interface ReceiveChannel {

    /**
     * Receives an element.
     *
     * @param continuation the caller's continuation
     * @return the element, or {@code COROUTINE_SUSPENDED}
     */
    Object receive(Continuation continuation);

    /**
     * Cancels the channel.
     *
     * @param cause the cause, or {@code null}
     */
    void cancel(CancellationException cause);

    /**
     * The bridge a bare {@code cancel()} compiles to.
     *
     * @param channel the channel
     * @param cause   the cause as passed
     * @param mask    which parameters were left to their defaults
     * @param marker  always {@code null}
     */
    static void cancel$default(ReceiveChannel channel, CancellationException cause, int mask, Object marker) {
        channel.cancel((mask & 1) != 0 ? null : cause);
    }
}
