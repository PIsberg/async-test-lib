package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.jsonwebtoken.JwtParser;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.SignatureException;
import java.security.KeyPair;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import javax.crypto.SecretKey;
import org.junit.jupiter.api.AfterEach;
import se.deversity.asynctest.AsyncTest;

/**
 * Shared keys and shared JwtParsers, classes cold on the first round: every token parses to its own
 * subject, a token with another token's signature is refused, no GCM IV repeats.
 */
class JjwtProbeTest {
    final AtomicInteger bodies = new AtomicInteger();
    final AtomicInteger wrong = new AtomicInteger();
    final AtomicInteger forged = new AtomicInteger();
    final AtomicInteger ivRepeats = new AtomicInteger();
    final AtomicInteger errors = new AtomicInteger();
    final Set<String> ivs = ConcurrentHashMap.newKeySet();

    static final class Keys {
        static final SecretKey HS = Jwts.SIG.HS512.key().build();
        static final KeyPair RS = Jwts.SIG.RS256.keyPair().build();
        static final KeyPair ES = Jwts.SIG.ES256.keyPair().build();
        static final SecretKey AES = Jwts.ENC.A256GCM.key().build();
        static final JwtParser HSP = Jwts.parser().verifyWith(HS).build();
        static final JwtParser RSP = Jwts.parser().verifyWith(RS.getPublic()).build();
        static final JwtParser ESP = Jwts.parser().verifyWith(ES.getPublic()).build();
        static final JwtParser JWE = Jwts.parser().decryptWith(AES).build();
    }

    @AfterEach
    void check() {
        System.out.println("PROBE bodies=" + bodies + " wrong=" + wrong + " forged=" + forged + " ivRepeats=" + ivRepeats + " ivs=" + ivs.size() + " errors=" + errors);
        assertEquals(0, errors.get(), "a jjwt call threw");
        assertEquals(0, wrong.get(), "a token did not carry its own subject");
        assertEquals(0, forged.get(), "a token with another token's signature was accepted");
        assertEquals(0, ivRepeats.get(), "a GCM IV was used twice");
    }

    void signed(String a, String b, JwtParser p, String sub) {
        if (!sub.equals(p.parseSignedClaims(a).getPayload().getSubject())) wrong.incrementAndGet();
        String swapped = a.substring(0, a.lastIndexOf('.')) + b.substring(b.lastIndexOf('.'));
        try {
            p.parseSignedClaims(swapped);
            forged.incrementAndGet();
        } catch (SignatureException expected) {
            // refused, as it must be
        }
    }

    @AsyncTest(threads = 6, invocations = 60, detectAll = true, timeoutMs = 300_000)
    void body() {
        int n = bodies.incrementAndGet();
        String sub = "user-" + n;
        try {
            signed(Jwts.builder().subject(sub).signWith(Keys.HS).compact(), Jwts.builder().subject(sub + "x").signWith(Keys.HS).compact(), Keys.HSP, sub);
            signed(Jwts.builder().subject(sub).signWith(Keys.RS.getPrivate()).compact(), Jwts.builder().subject(sub + "x").signWith(Keys.RS.getPrivate()).compact(), Keys.RSP, sub);
            signed(Jwts.builder().subject(sub).signWith(Keys.ES.getPrivate()).compact(), Jwts.builder().subject(sub + "x").signWith(Keys.ES.getPrivate()).compact(), Keys.ESP, sub);
            String w = Jwts.builder().subject(sub).encryptWith(Keys.AES, Jwts.ENC.A256GCM).compact();
            if (!ivs.add(w.split("\\.", -1)[2])) ivRepeats.incrementAndGet();
            if (!sub.equals(Keys.JWE.parseEncryptedClaims(w).getPayload().getSubject())) wrong.incrementAndGet();
        } catch (Throwable t) {
            if (errors.incrementAndGet() < 4) t.printStackTrace(System.out);
        }
    }
}
