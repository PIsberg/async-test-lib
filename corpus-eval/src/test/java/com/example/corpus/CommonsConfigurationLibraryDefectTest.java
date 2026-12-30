package com.example.corpus;

// caught-by #1877: EXCEPTION getList throws ConcurrentModificationException

import org.apache.commons.configuration2.BaseConfiguration;
import org.apache.commons.configuration2.sync.ReadWriteSynchronizer;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;


import static com.example.corpus.LibraryDefectRuns.causeChain;
import static com.example.corpus.LibraryDefectRuns.config;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Apache Commons Configuration 2.15.1: with a {@code ReadWriteSynchronizer}, the documented way to
 * share a configuration, {@code getList} copies the stored list outside the read lock and throws
 * {@code ConcurrentModificationException} while another thread adds to the key (async-findings
 * report 11, #1877).
 *
 * <p>Found by the invariant: a read must never throw. The twin makes each body's add and read one
 * step under a lock of its own, and stays green.
 */
class CommonsConfigurationLibraryDefectTest {

    private static void run(boolean locked) throws Throwable {
        BaseConfiguration config = new BaseConfiguration();
        config.setSynchronizer(new ReadWriteSynchronizer());
        Object lock = new Object();
        LibraryDefectRuns.run(config(6, locked ? 50 : LibraryDefectRuns.roundsUntilItRaces(300)).build(), () -> {
            java.util.SplittableRandom random = LibraryDefectRuns.random(); // a replay draws what the failing round drew (#1943)
            String key = "key" + random.nextInt(4);
            if (locked) {
                synchronized (lock) {
                    config.addProperty(key, Thread.currentThread().getName());
                    config.getList(key);
                }
            } else {
                config.addProperty(key, Thread.currentThread().getName());
                config.getList(key); // throws while another worker adds to the same key
            }
        });
    }

    @Test
    @Tag("async-finding-1877")
    void getListThrowsWhileAnotherThreadAdds() {
        Throwable thrown = assertThrows(Throwable.class, () -> run(false));
        assertTrue(causeChain(thrown).contains("ConcurrentModificationException"), causeChain(thrown));
    }

    @Test
    void addAndReadAsOneStepNeverThrow() throws Throwable {
        run(true);
    }
}
