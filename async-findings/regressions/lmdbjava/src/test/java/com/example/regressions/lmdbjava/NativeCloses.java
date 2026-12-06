package com.example.regressions.lmdbjava;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;

import org.lmdbjava.Env;
import sun.misc.Unsafe;

/**
 * Counts the native {@code mdb_env_close} calls each {@link Env} makes, the way the probe of
 * async-findings report 132 did: lmdbjava calls LMDB through the static {@code Library.LIB}, and
 * this replaces it with a proxy that counts per environment handle and forwards everything else.
 *
 * <p>Only the first {@code mdb_env_close} of a handle reaches LMDB. The second one frees the
 * environment again, which the C documentation forbids and which may crash the test JVM, so the
 * proxy counts it and swallows it. The count is what the defect is: above 1 means two
 * {@code Env.close()} calls both got past the {@code closed} guard.
 */
final class NativeCloses {

    private static final Map<Object, Integer> CLOSES = Collections.synchronizedMap(new IdentityHashMap<>());
    private static final Field PTR;

    static {
        try {
            Class<?> library = Class.forName("org.lmdbjava.Library");
            Class<?> lmdb = Class.forName("org.lmdbjava.Library$Lmdb");
            Field lib = library.getDeclaredField("LIB");
            lib.setAccessible(true);
            Object real = lib.get(null);
            InvocationHandler counting = (proxy, method, args) -> {
                if (method.getName().equals("mdb_env_close") && CLOSES.merge(args[0], 1, Integer::sum) > 1) {
                    return null;
                }
                try {
                    return method.invoke(real, args);
                } catch (InvocationTargetException e) {
                    throw e.getCause();
                }
            };
            Object proxy = Proxy.newProxyInstance(lmdb.getClassLoader(), new Class<?>[] {lmdb}, counting);
            // LIB is static final, so reflection cannot set it; Unsafe can. This runs before any
            // Env exists, so no compiled code has folded the old value in.
            Field theUnsafe = Unsafe.class.getDeclaredField("theUnsafe");
            theUnsafe.setAccessible(true);
            Unsafe unsafe = (Unsafe) theUnsafe.get(null);
            unsafe.putObjectVolatile(unsafe.staticFieldBase(lib), unsafe.staticFieldOffset(lib), proxy);
            if (lib.get(null) != proxy) {
                throw new IllegalStateException("Library.LIB was not replaced");
            }
            PTR = Env.class.getDeclaredField("ptr");
            PTR.setAccessible(true);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private NativeCloses() { /* static helpers */ }

    /** Installs the counting proxy; call before the first Env is opened. */
    static void install() {
        // the static initializer does the work
    }

    /** How many times {@code env} has called {@code mdb_env_close}, swallowed calls included. */
    static int of(Env<?> env) {
        try {
            return CLOSES.getOrDefault(PTR.get(env), 0);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }
}
