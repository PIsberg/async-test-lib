package com.example.unwoven;

import com.example.unwoven.commons.pool2.BaseObjectPool;

/**
 * A hand-written pool's abstract middle class that declares neither {@code borrowObject} nor
 * {@code returnObject}: javac names it as the owner of a call typed by it, and the weaver resolves
 * it to {@code BaseObjectPool} through the type pool (#2121 review).
 *
 * @param <T> the pooled type
 */
public abstract class MidPool<T> extends BaseObjectPool<T> {
}
