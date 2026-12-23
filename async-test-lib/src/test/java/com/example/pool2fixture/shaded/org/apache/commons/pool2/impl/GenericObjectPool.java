package com.example.pool2fixture.shaded.org.apache.commons.pool2.impl;

/**
 * A class named like a shaded commons-pool2 {@code GenericObjectPool}, which
 * {@code HappensBefore.publishesElements} recognises by the tail of its name (#1983).
 */
public class GenericObjectPool {

    /** A pool subclass, as Jedis's {@code JedisPool} is one through {@code Pool}. */
    public static final class Subclass extends GenericObjectPool {
    }
}
