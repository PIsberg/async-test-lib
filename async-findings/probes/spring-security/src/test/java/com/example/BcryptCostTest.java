package com.example;

import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import se.deversity.asynctest.AsyncTest;

/** Times one default-strength BCrypt hash with the woven classes, outside a run and inside one. */
class BcryptCostTest {
    static void time(String where) {
        BCryptPasswordEncoder e = new BCryptPasswordEncoder(Integer.getInteger("strength", 6));
        StringBuilder times = new StringBuilder();
        for (int i = 0; i < 4; i++) {
            long t0 = System.nanoTime();
            e.encode("secret");
            times.append(' ').append((System.nanoTime() - t0) / 1_000_000);
        }
        System.out.println("PROBE " + where + " strength " + Integer.getInteger("strength", 6) + ", ms per hash:" + times);
    }

    @Test
    void outsideARun() {
        time("woven, plain @Test");
    }

    @AsyncTest(threads = 1, invocations = 1, detectAll = true, timeoutMs = 200_000)
    void insideARun() {
        time("woven, @AsyncTest detectAll");
    }
}
