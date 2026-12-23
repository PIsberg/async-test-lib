package com.example.corpus.audit;

import java.util.function.Consumer;

/**
 * The listener of the alien-call agent pair (#2184), declared in another package than the bus that
 * notifies it, as user code registering with a library is. It records under a lock of its own.
 */
public final class CorpusAuditListener {

    private static final Object AUDIT = new Object();
    private static int audited;

    private CorpusAuditListener() {
    }

    /** {@return a listener that takes this class's lock for every event} */
    public static Consumer<String> create() {
        return event -> {
            synchronized (AUDIT) {
                audited++;
            }
        };
    }
}
