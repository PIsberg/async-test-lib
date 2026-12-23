package com.example.agentfixture;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.Selector;

/**
 * Two ways of driving one shared {@code Selector}, recording nothing (#2189).
 *
 * <p>{@link #pollAndClearUnguarded} selects and clears the selected-key set from whichever thread
 * calls it: a selector's key sets are not thread-safe, so one thread clearing while another selects
 * throws {@code ConcurrentModificationException} or corrupts the set. {@link #pollAndClearGuarded}
 * makes the same calls inside one monitor every caller shares, which is the fix short of confining
 * the selector to one loop thread.
 */
public class SharedSelectorLoop {

    private static final Selector SELECTOR = open();

    private final Object loop = new Object();

    private static Selector open() {
        try {
            return Selector.open();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void pollAndClear() throws IOException {
        SELECTOR.selectNow();
        SELECTOR.selectedKeys().clear();
    }

    /**
     * Selects and clears from the calling thread, whichever it is: the defect.
     *
     * @throws IOException if the selector fails
     */
    public void pollAndClearUnguarded() throws IOException {
        pollAndClear();
    }

    /**
     * The same calls inside one monitor every caller shares: the fix.
     *
     * @throws IOException if the selector fails
     */
    public void pollAndClearGuarded() throws IOException {
        synchronized (loop) {
            pollAndClear();
        }
    }
}
