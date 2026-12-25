package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.Test;

import java.lang.ref.WeakReference;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.function.BiFunction;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Which maps get a per-key token: those whose atomic per-key updates are the JDK's own (#1245,
 * #1259). A token on a map whose update is not atomic would hide a real race, so every class that
 * might run the function outside the map's lock must get none.
 */
class AtomicMapUpdateTokensTest {

    static class Plain<K, V> extends ConcurrentHashMap<K, V> {
        private static final long serialVersionUID = 1L;
    }

    static final class PlainGrandchild<K, V> extends Plain<K, V> {
        private static final long serialVersionUID = 1L;
    }

    static class OverridesCompute<K, V> extends ConcurrentHashMap<K, V> {
        private static final long serialVersionUID = 1L;

        @Override
        public V compute(K key, BiFunction<? super K, ? super V, ? extends V> remapping) {
            return super.compute(key, remapping);
        }
    }

    static final class BelowOverride<K, V> extends OverridesCompute<K, V> {
        private static final long serialVersionUID = 1L;
    }

    static final class OverridesComputeIfPresent<K, V> extends ConcurrentHashMap<K, V> {
        private static final long serialVersionUID = 1L;

        @Override
        public V computeIfPresent(K key, BiFunction<? super K, ? super V, ? extends V> remapping) {
            return super.computeIfPresent(key, remapping);
        }
    }

    static final class OverridesComputeIfAbsent<K, V> extends ConcurrentHashMap<K, V> {
        private static final long serialVersionUID = 1L;

        @Override
        public V computeIfAbsent(K key, Function<? super K, ? extends V> mapping) {
            return super.computeIfAbsent(key, mapping);
        }
    }

    static final class OverridesMerge<K, V> extends ConcurrentHashMap<K, V> {
        private static final long serialVersionUID = 1L;

        @Override
        public V merge(K key, V value, BiFunction<? super V, ? super V, ? extends V> remapping) {
            return super.merge(key, value, remapping);
        }
    }

    /** Overrides an unrelated method, which does not change how the updates run. */
    static final class OverridesGet<K, V> extends ConcurrentHashMap<K, V> {
        private static final long serialVersionUID = 1L;

        @Override
        public V get(Object key) {
            return super.get(key);
        }
    }

    @Test
    void aConcurrentHashMapGetsOneTokenPerKey() {
        Map<String, Integer> map = new ConcurrentHashMap<>();
        Object a = AtomicMapUpdateTokens.tokenFor(map, "a");
        assertNotNull(a);
        assertSame(a, AtomicMapUpdateTokens.tokenFor(map, "a"), "one key, one token");
        assertNotSame(a, AtomicMapUpdateTokens.tokenFor(map, "b"), "two keys update concurrently");
    }

    @Test
    void aSubclassThatOverridesNoUpdateGetsATokenAtAnyDepth() {
        assertNotNull(AtomicMapUpdateTokens.tokenFor(new Plain<>(), "k"));
        assertNotNull(AtomicMapUpdateTokens.tokenFor(new PlainGrandchild<>(), "k"));
        assertNotNull(AtomicMapUpdateTokens.tokenFor(new OverridesGet<>(), "k"),
                "get is not one of the four updates");
    }

    @Test
    void aSubclassThatOverridesAnyUpdateGetsNone() {
        assertNull(AtomicMapUpdateTokens.tokenFor(new OverridesCompute<>(), "k"));
        assertNull(AtomicMapUpdateTokens.tokenFor(new OverridesComputeIfPresent<>(), "k"));
        assertNull(AtomicMapUpdateTokens.tokenFor(new OverridesComputeIfAbsent<>(), "k"));
        assertNull(AtomicMapUpdateTokens.tokenFor(new OverridesMerge<>(), "k"));
        assertNull(AtomicMapUpdateTokens.tokenFor(new BelowOverride<>(), "k"),
                "the override is inherited from a level above");
    }

    @Test
    void aMapThatIsNotAConcurrentHashMapGetsNone() {
        assertNull(AtomicMapUpdateTokens.tokenFor(new ConcurrentSkipListMap<>(), "k"));
        assertNull(AtomicMapUpdateTokens.tokenFor(new HashMap<>(), "k"));
        assertNull(AtomicMapUpdateTokens.tokenFor(null, "k"));
        assertNull(AtomicMapUpdateTokens.tokenFor(new ConcurrentHashMap<>(), null));
    }

    @Test
    void aLookFindsTheTokenOfAStoreAndMakesNone() {
        Map<Object, Object> map = new ConcurrentHashMap<>();
        assertNull(AtomicMapUpdateTokens.knownTokenFor(map, "k"), "a map nothing was stored in through a hook");
        Object token = AtomicMapUpdateTokens.tokenFor(map, "k");
        assertNotNull(token);
        assertSame(token, AtomicMapUpdateTokens.knownTokenFor(map, new String("k".toCharArray())));
        assertNull(AtomicMapUpdateTokens.knownTokenFor(map, "another"));
        assertNull(AtomicMapUpdateTokens.knownTokenFor(new HashMap<>(), "k"));
        assertNull(AtomicMapUpdateTokens.knownTokenFor(map, null));
        assertNull(AtomicMapUpdateTokens.knownTokenFor(null, "k"));
    }

    /** Equal to every other, as the map must decide and nobody else. */
    private static final class Key {
        private static int compared;

        @Override
        public int hashCode() {
            return 7;
        }

        @Override
        public boolean equals(Object other) {
            compared++;
            return other instanceof Key;
        }
    }

    @Test
    void aKeyIsNeitherComparedNorKept() throws InterruptedException {
        Map<Object, Object> map = new ConcurrentHashMap<>();
        WeakReference<Object> key = new WeakReference<>(new Key());
        Object token = AtomicMapUpdateTokens.tokenFor(map, key.get());
        assertNotNull(token);
        assertSame(token, AtomicMapUpdateTokens.tokenFor(map, new Key()), "the map locks by the hash code");
        assertSame(token, AtomicMapUpdateTokens.knownTokenFor(map, new Key()));
        assertEquals(0, Key.compared);
        for (int i = 0; i < 100 && !key.refersTo(null); i++) {
            System.gc();
            Thread.sleep(20);
        }
        assertTrue(key.refersTo(null), "the program removed it, so it may go while the map lives on");
        assertNotNull(map);
    }

    @Test
    void aKeyThatThrowsIsLeftToTheMapsOwnCall() {
        Map<Object, Object> map = new ConcurrentHashMap<>();
        AtomicMapUpdateTokens.tokenFor(map, "k");
        assertNull(AtomicMapUpdateTokens.knownTokenFor(map, new Object() {
            @Override
            public int hashCode() {
                throw new IllegalStateException("the key's own");
            }

            @Override
            public boolean equals(Object other) {
                return this == other;
            }
        }));
    }
}
