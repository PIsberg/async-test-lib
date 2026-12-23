package kotlinx.coroutines.channels;

import kotlin.coroutines.Continuation;

/**
 * The shape kotlinx's {@code SendChannel} has where the woven hooks call it (#2194). kotlinx is not
 * on the library's test class path.
 */
public interface SendChannel {

    /**
     * Sends an element.
     *
     * @param element      the element
     * @param continuation the caller's continuation
     * @return a result, or {@code COROUTINE_SUSPENDED}
     */
    Object send(Object element, Continuation continuation);

    /**
     * Closes the channel.
     *
     * @param cause the cause, or {@code null}
     * @return whether this call closed it
     */
    boolean close(Throwable cause);

    /**
     * The bridge a bare {@code close()} compiles to.
     *
     * @param channel the channel
     * @param cause   the cause as passed
     * @param mask    which parameters were left to their defaults
     * @param marker  always {@code null}
     * @return whether this call closed it
     */
    static boolean close$default(SendChannel channel, Throwable cause, int mask, Object marker) {
        return channel.close((mask & 1) != 0 ? null : cause);
    }
}
