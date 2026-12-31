package se.deversity.asynctest.diagnostics;

import org.jspecify.annotations.Nullable;

/** Which object pools {@link HappensBefore} takes at their word: those whose lending goes through a lock of their own (#1983, #2121). */
final class TrustedPools {

    /**
     * Whether a class is, or extends, commons-pool2's {@code GenericObjectPool},
     * {@code GenericKeyedObjectPool} or {@code SoftReferenceObjectPool}, matched by the tail of the
     * name so a shaded copy counts (#1983, #2121), and so does Tomcat's repackaged copy,
     * {@code org.apache.tomcat.dbcp.pool2.impl}, which has no {@code commons} segment (#2140).
     *
     * <p>The generic pools keep their idle objects in a {@code LinkedBlockingDeque}, one per key for
     * the keyed pool, and the soft reference pool lends and takes back in {@code synchronized}
     * methods, so a returned object reaches the next borrower through a lock, which orders the
     * hand-off. The answer is
     * computed once per class; a lookup after that allocates nothing.
     */
    private static final ClassValue<Boolean> POOLS = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            for (Class<?> c = type; c != null; c = c.getSuperclass()) {
                if (isPoolClassName(c.getName())) {
                    return Boolean.TRUE;
                }
            }
            return Boolean.FALSE;
        }
    };

    private static final ClassValue<Boolean> LENDERS = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            for (Class<?> c = type; c != null; c = c.getSuperclass()) {
                if (isPoolClassName(c.getName())) {
                    return Boolean.TRUE;
                }
                try {
                    for (java.lang.reflect.Method method : c.getDeclaredMethods()) {
                        String name = method.getName();
                        if ("borrowObject".equals(name) || "returnObject".equals(name)) {
                            return Boolean.FALSE;
                        }
                    }
                } catch (SecurityException | LinkageError unreadable) {
                    return Boolean.FALSE; // a class whose methods cannot be read is no confirmed pool
                }
            }
            return Boolean.FALSE;
        }
    };

    private TrustedPools() { }

    /** {@return whether {@code type} is one of the pools, or extends one} */
    static boolean isPool(Class<?> type) {
        return POOLS.get(type);
    }

    /** {@return whether {@code pool} lends as one of the pools does} See {@link HappensBefore#lendsAsAPool}. */
    static boolean lends(@Nullable Object pool) {
        return pool != null && LENDERS.get(pool.getClass());
    }

    /**
     * {@return whether {@code name} is one of the commons-pool2 pools whose lending this class
     * trusts}, by the tail of the name, so shaded and repackaged copies count; also asks whether a
     * stack frame is inside such a pool's own call (PooledObjectUseAfterReturnDetector, #2183)
     *
     * @param name a binary class name
     */
    static boolean isPoolClassName(String name) {
        return name.endsWith(".pool2.impl.GenericObjectPool")
                || name.endsWith(".pool2.impl.GenericKeyedObjectPool")
                || name.endsWith(".pool2.impl.SoftReferenceObjectPool");
    }
}
