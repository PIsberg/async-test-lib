package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.encrypt.Encryptors;
import org.springframework.security.crypto.encrypt.TextEncryptor;
import org.springframework.security.crypto.password.DelegatingPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import se.deversity.asynctest.AsyncTest;

/** Shared password encoders and text encryptors: own password matches, another's never does, own text comes back. */
class PasswordProbeTest {
    static final PasswordEncoder BCRYPT = new BCryptPasswordEncoder(4);
    // BCrypt at the lowest cost and no delegating encoder (cost 10): under fields=true a cost-10 hash
    // takes tens of seconds, and the first version of this probe never finished a round. See BcryptCostTest.
    static final PasswordEncoder DELEGATING = new DelegatingPasswordEncoder("bcrypt", Map.of("bcrypt", BCRYPT));
    static final TextEncryptor TEXT = Encryptors.delux("password", "5c0744940b5c369b");
    static final TextEncryptor STRONG = Encryptors.text("password", "5c0744940b5c369b");
    final AtomicInteger bodies = new AtomicInteger();
    final AtomicInteger wrong = new AtomicInteger();
    final AtomicInteger admitted = new AtomicInteger();
    final AtomicInteger errors = new AtomicInteger();

    @AfterEach
    void check() {
        System.out.println("PROBE bodies=" + bodies + " wrong=" + wrong + " admitted=" + admitted + " errors=" + errors);
        assertEquals(0, errors.get(), "a crypto call threw");
        assertEquals(0, wrong.get(), "own password or own text was not returned");
        assertEquals(0, admitted.get(), "another password matched");
    }

    @AsyncTest(threads = 6, invocations = 10, detectAll = true, timeoutMs = 300_000)
    void body() {
        int n = bodies.incrementAndGet();
        String secret = "secret-" + n;
        try {
            String b = BCRYPT.encode(secret);
            if (!BCRYPT.matches(secret, b)) wrong.incrementAndGet();
            if (BCRYPT.matches(secret + "x", b)) admitted.incrementAndGet();
            String d = DELEGATING.encode(secret);
            if (!DELEGATING.matches(secret, d)) wrong.incrementAndGet();
            if (DELEGATING.matches(secret + "x", d)) admitted.incrementAndGet();
            if (!secret.equals(TEXT.decrypt(TEXT.encrypt(secret)))) wrong.incrementAndGet();
            if (!secret.equals(STRONG.decrypt(STRONG.encrypt(secret)))) wrong.incrementAndGet();
        } catch (Throwable t) {
            if (errors.incrementAndGet() < 4) t.printStackTrace(System.out);
        }
    }
}
