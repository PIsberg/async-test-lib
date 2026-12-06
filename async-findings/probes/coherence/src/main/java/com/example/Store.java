package com.example;

import com.tangosol.net.cache.AbstractCacheStore;
import java.util.concurrent.ConcurrentHashMap;

/** Write-behind target that records what Coherence flushed. */
public class Store extends AbstractCacheStore {
    public static final ConcurrentHashMap<Object, Object> DATA = new ConcurrentHashMap<>();
    public Object load(Object k) { return DATA.get(k); }
    public void store(Object k, Object v) { DATA.put(k, v); }
    public void erase(Object k) { DATA.remove(k); }
}
