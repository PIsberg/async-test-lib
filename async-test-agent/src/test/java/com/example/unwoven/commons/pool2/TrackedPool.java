package com.example.unwoven.commons.pool2;

/**
 * A sub-interface of {@link ObjectPool}, which the weaver does not resolve (#2121): a
 * {@code returnObject} typed by it reaches the pool unseen, as a call the agent missed does (#2141).
 *
 * @param <T> the pooled type
 */
public interface TrackedPool<T> extends ObjectPool<T> {
}
