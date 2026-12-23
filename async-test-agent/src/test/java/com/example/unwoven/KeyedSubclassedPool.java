package com.example.unwoven;

import com.example.unwoven.commons.pool2.impl.GenericKeyedObjectPool;

/**
 * A keyed pool subclass under a name of its own (#2121 review).
 *
 * @param <K> the key type
 * @param <T> the pooled type
 */
public class KeyedSubclassedPool<K, T> extends GenericKeyedObjectPool<K, T> {
}
