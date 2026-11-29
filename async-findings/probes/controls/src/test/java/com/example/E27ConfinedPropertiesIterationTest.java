package com.example;

import java.util.Map;
import java.util.Properties;
import se.deversity.asynctest.AsyncTest;

/** Typesafe Config PropertiesParser.fromProperties shape: iterate entrySet() of a Properties only this thread has. */
class E27ConfinedPropertiesIterationTest {
    @AsyncTest(threads = 6, invocations = 300, detectAll = true)
    void iterateOwnCopy() {
        Properties mine = new Properties();
        for (int i = 0; i < 8; i++) mine.setProperty("k" + i, "v");
        int n = 0;
        for (Map.Entry<Object, Object> e : mine.entrySet()) n += e.getKey().hashCode() & 1;
    }
}
