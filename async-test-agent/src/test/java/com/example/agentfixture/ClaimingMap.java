package com.example.agentfixture;

import java.util.AbstractMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * A {@code ConcurrentMap} over a {@code ConcurrentHashMap}, for {@code OverClaimedRemovalWeavingTest}
 * (#2033). The broken one answers a conditional removal from a check made before it, and ignores
 * what the removal itself said, as Apache Geode 2.0.4's {@code Region.remove(key, value)} did: two
 * racing callers both see the value, both remove, and both are told {@code true}. The correct one
 * hands the delegate's own conditional removal back.
 */
public final class ClaimingMap extends AbstractMap<String, String> implements ConcurrentMap<String, String> {

    private final ConcurrentMap<String, String> delegate = new ConcurrentHashMap<>();
    private final boolean broken;

    public ClaimingMap(boolean broken) {
        this.broken = broken;
    }

    @Override
    public boolean remove(Object key, Object value) {
        if (!broken) {
            return delegate.remove(key, value);
        }
        if (!Objects.equals(delegate.get(key), value)) {
            return false;
        }
        pause();
        delegate.remove(key); // its answer ignored: the caller is told it removed whether or not it did
        return true;
    }

    @Override
    public String remove(Object key) {
        if (!broken) {
            return delegate.remove(key);
        }
        String seen = delegate.get(key);
        if (seen == null) {
            return null;
        }
        pause();
        delegate.remove(key); // its answer ignored, as above: every caller that saw the entry gets it back
        return seen;
    }

    private static void pause() {
        try {
            Thread.sleep(2); // the window racing callers all pass, as Geode's did: 6,370 true for 1,000 removals
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public String putIfAbsent(String key, String value) {
        return delegate.putIfAbsent(key, value);
    }

    @Override
    public boolean replace(String key, String oldValue, String newValue) {
        return delegate.replace(key, oldValue, newValue);
    }

    @Override
    public String replace(String key, String value) {
        return delegate.replace(key, value);
    }

    @Override
    public String put(String key, String value) {
        return delegate.put(key, value);
    }

    @Override
    public String get(Object key) {
        return delegate.get(key);
    }

    @Override
    public Set<Map.Entry<String, String>> entrySet() {
        return delegate.entrySet();
    }

    /** A put of the entry and a removal by key: one claim through {@code put} and {@code remove(key)}. */
    public static int putAndRelease(ConcurrentMap<String, String> map) {
        map.put("job", "a");
        return map.remove("job") != null ? 1 : 0;
    }

    /**
     * A claim and release, then one more through {@code compute}: the entry {@code compute} creates
     * is not counted, so a map that took one is judged no more.
     */
    public static int claimComputeAndRelease(ConcurrentMap<String, String> map) {
        int claimed = claimAndRelease(map);
        map.compute("job", (k, v) -> "a");
        return claimed + (map.remove("job", "a") ? 1 : 0);
    }

    /** One claim and release, as the Geode probe's workers make: create the entry if absent, then remove it. */
    public static int claimAndRelease(ConcurrentMap<String, String> map) {
        map.putIfAbsent("job", "a");
        return map.remove("job", "a") ? 1 : 0;
    }
}
