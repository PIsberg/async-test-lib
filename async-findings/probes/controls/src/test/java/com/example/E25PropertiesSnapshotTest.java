package com.example;

import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/**
 * Typesafe Config 1.4.10 ConfigImpl.getSystemProperties shape: copy a shared Properties by iterating its
 * entrySet() inside synchronized (props). Hashtable.entrySet() is Collections.synchronizedSet(..., this), so
 * the Properties object is the set's mutex and this iteration holds the right lock.
 */
class E25PropertiesSnapshotTest {
    private Properties shared;

    @BeforeEach void setUp() {
        shared = new Properties();
        for (int i = 0; i < 16; i++) shared.setProperty("k" + i, "v");
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true)
    void snapshotWhileWriting() {
        if (ThreadLocalRandom.current().nextInt(5) == 0) {
            shared.setProperty("k" + ThreadLocalRandom.current().nextInt(32), "w");
        } else {
            Properties copy = new Properties();
            synchronized (shared) {
                for (Map.Entry<Object, Object> e : shared.entrySet()) {
                    copy.put(e.getKey(), e.getValue());
                }
            }
        }
    }
}
