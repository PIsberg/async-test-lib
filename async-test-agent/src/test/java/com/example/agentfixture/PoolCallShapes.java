package com.example.agentfixture;

import com.example.unwoven.MidPool;
import com.example.unwoven.commons.pool2.KeyedObjectPool;
import com.example.unwoven.commons.pool2.ObjectPool;
import com.example.unwoven.commons.pool2.impl.GenericObjectPool;

/**
 * One method per shape of pool call site, for a test to weave and read back which hooks each
 * calls (#2121 review). Never run: the bytes are all that matter.
 */
public final class PoolCallShapes {

    private PoolCallShapes() {
    }

    /** An {@code INVOKEINTERFACE} on {@code ObjectPool}. */
    public static void viaInterface(ObjectPool<Object> pool) {
        pool.returnObject(pool.borrowObject());
    }

    /** An {@code INVOKEINTERFACE} on {@code KeyedObjectPool}. */
    public static void viaKeyedInterface(KeyedObjectPool<String, Object> pool) {
        pool.returnObject("k", pool.borrowObject("k"));
    }

    /** An {@code INVOKEVIRTUAL} owned by a {@code BaseObjectPool} subclass, resolved through the type pool. */
    public static void viaBaseSubclass(MidPool<Object> pool) {
        pool.returnObject(pool.borrowObject());
    }

    /** A pool whose method calls its superclass's borrow and return, an {@code INVOKESPECIAL} each. */
    public static final class SuperCalls extends GenericObjectPool<Object> {
        /** Borrows and returns through {@code super}. */
        public void viaSuper() {
            super.returnObject(super.borrowObject());
        }
    }

    /** A pool warmed while its holder initializes, as a singleton does; what is returned there is borrowed later. */
    public static final class WarmedInAnInitializer {
        static final GenericObjectPool<Object> POOL = new GenericObjectPool<>();

        static {
            POOL.returnObject(POOL.borrowObject());
        }

        private WarmedInAnInitializer() {
        }
    }

    /** An {@code INVOKEVIRTUAL} on the concrete pool, trusted by its name. */
    public static void viaClass(GenericObjectPool<Object> pool) {
        pool.returnObject(pool.borrowObject());
    }
}
