import com.nimbusds.jose.jwk.*;
import com.nimbusds.jose.jwk.gen.OctetSequenceKeyGenerator;
import com.nimbusds.jose.jwk.source.*;
import com.nimbusds.jose.proc.SecurityContext;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Agent-free, library-free repro (nimbus-jose-jwt only). A fetch that snapshotted the key set
 * before key k1 was published is still in flight when a lookup for k1 starts. That lookup is
 * answered from the older fetch and finds nothing, although k1 is published.
 * Run: java -cp nimbus-jose-jwt-10.11.jar StaleRefresh.java
 */
public class StaleRefresh {
    static JWKSelector kid(String k) {
        return new JWKSelector(new JWKMatcher.Builder().keyID(k).build());
    }

    public static void main(String[] args) throws Exception {
        List<JWK> published = new CopyOnWriteArrayList<>();
        published.add(new OctetSequenceKeyGenerator(256).keyID("k0").generate());
        AtomicInteger fetches = new AtomicInteger();
        CountDownLatch snapshotTaken = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);

        JWKSetSource<SecurityContext> source = new JWKSetSource<>() {
            @Override
            public JWKSet getJWKSet(JWKSetCacheRefreshEvaluator e, long now, SecurityContext c) {
                int n = fetches.incrementAndGet();
                JWKSet snapshot = new JWKSet(new ArrayList<>(published));
                if (n == 2) {
                    snapshotTaken.countDown();
                    try {
                        release.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException x) {
                        throw new IllegalStateException(x);
                    }
                }
                return snapshot;
            }

            @Override
            public void close() {
            }
        };
        JWKSource<SecurityContext> cache = JWKSourceBuilder.create(source)
                .cache(600_000, 10_000).refreshAheadCache(false).rateLimited(false).build();

        cache.get(kid("k0"), null);                      // fetch 1 fills the cache
        Thread a = new Thread(() -> lookup(cache, "other")); // unknown kid: fetch 2, held
        a.start();
        snapshotTaken.await();
        published.add(new OctetSequenceKeyGenerator(256).keyID("k1").generate());
        int[] found = {-1};
        Thread b = new Thread(() -> found[0] = lookup(cache, "k1"));
        b.start();
        Thread.sleep(300);                               // b is now waiting on the refresh lock
        release.countDown();
        a.join();
        b.join();
        System.out.println("k1 published before the lookup; keys found by it: " + found[0] + ", fetches: " + fetches);
        System.out.println("keys found by a second lookup: " + lookup(cache, "k1") + ", fetches: " + fetches);
    }

    static int lookup(JWKSource<SecurityContext> s, String k) {
        try {
            return s.get(kid(k), null).size();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
