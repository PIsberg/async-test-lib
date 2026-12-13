package com.example.unwoven;

/**
 * A pool two subclasses below {@code GenericObjectPool}, for the weaver's superclass walk (#2121 review).
 *
 * @param <T> the pooled type
 */
public class SubSubclassedPool<T> extends SubclassedPool<T> {
}
