package com.example.unwoven;

import com.example.unwoven.commons.pool2.impl.GenericObjectPool;

/**
 * A pool subclass under a name of its own, as Jedis's {@code JedisPool} extends
 * {@code GenericObjectPool} through {@code Pool}: javac names this class as the owner of a
 * {@code borrowObject} or {@code returnObject} typed by it, so the weaver has to resolve the
 * superclass to recognise the call (#2121).
 *
 * @param <T> the pooled type
 */
public class SubclassedPool<T> extends GenericObjectPool<T> {
}
