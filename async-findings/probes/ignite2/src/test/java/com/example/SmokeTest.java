package com.example;

import org.apache.ignite.*;
import org.apache.ignite.configuration.CacheConfiguration;
import org.junit.jupiter.api.Test;

class SmokeTest {
    @Test
    void start() {
        try (Ignite i = Node.start("smoke")) {
            IgniteCache<Integer,Integer> c = i.getOrCreateCache(new CacheConfiguration<Integer,Integer>("c"));
            c.put(1, 2);
            System.out.println("SMOKE " + c.get(1) + " nodes=" + i.cluster().nodes().size());
        }
    }
}
