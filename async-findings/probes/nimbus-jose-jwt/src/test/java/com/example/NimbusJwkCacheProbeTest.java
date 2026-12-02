package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.nimbusds.jose.jwk.*;
import com.nimbusds.jose.jwk.gen.OctetSequenceKeyGenerator;
import com.nimbusds.jose.jwk.source.*;
import com.nimbusds.jose.proc.SecurityContext;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import se.deversity.asynctest.AsyncTest;

/**
 * Key rotation through the caching JWKSource: a key published before a lookup starts is found by
 * that lookup, even while the cache expires, refreshes ahead and refreshes for unknown key ids.
 */
class NimbusJwkCacheProbeTest {
    static final List<JWK> KEYS = new ArrayList<>();
    static {
        try {
            for (int i = 0; i <= 400; i++) KEYS.add(new OctetSequenceKeyGenerator(256).keyID("k" + i).generate());
        } catch (Exception e) {
            throw new ExceptionInInitializerError(e);
        }
    }
    static final AtomicInteger published = new AtomicInteger();
    static final AtomicInteger fetches = new AtomicInteger();
    static final AtomicInteger inFetch = new AtomicInteger();
    static final AtomicInteger maxInFetch = new AtomicInteger();

    static final class Source implements JWKSetSource<SecurityContext> {
        @Override
        public JWKSet getJWKSet(JWKSetCacheRefreshEvaluator evaluator, long now, SecurityContext context) {
            fetches.incrementAndGet();
            maxInFetch.accumulateAndGet(inFetch.incrementAndGet(), Math::max);
            try {
                return new JWKSet(new ArrayList<>(KEYS.subList(0, published.get() + 1)));
            } finally {
                inFetch.decrementAndGet();
            }
        }

        @Override
        public void close() {
        }
    }

    static final JWKSource<SecurityContext> CACHE = JWKSourceBuilder.create(new Source())
            .cache(60, 40).refreshAheadCache(15, true).rateLimited(false).retrying(true).build();

    final AtomicInteger bodies = new AtomicInteger();
    final AtomicInteger missing = new AtomicInteger();
    final AtomicInteger errors = new AtomicInteger();

    @AfterEach
    void check() {
        System.out.println("PROBE bodies=" + bodies + " published=" + published + " fetches=" + fetches + " maxInFetch=" + maxInFetch + " missing=" + missing + " errors=" + errors);
        assertEquals(0, errors.get(), "a key lookup threw");
        assertEquals(0, missing.get(), "a key published before the lookup was not found");
    }

    @AfterAll
    static void close() throws Exception {
        ((java.io.Closeable) CACHE).close();
    }

    @AsyncTest(threads = 6, invocations = 60, detectAll = true, timeoutMs = 300_000)
    void body() {
        int n = bodies.incrementAndGet();
        try {
            int kid = n % 6 == 0 ? published.incrementAndGet() : published.get();
            JWKSelector sel = new JWKSelector(new JWKMatcher.Builder().keyID("k" + kid).build());
            if (CACHE.get(sel, null).isEmpty()) missing.incrementAndGet();
            if (CACHE.get(new JWKSelector(new JWKMatcher.Builder().keyID("k0").build()), null).isEmpty()) missing.incrementAndGet();
        } catch (Throwable t) {
            if (errors.incrementAndGet() < 4) t.printStackTrace(System.out);
        }
    }
}
