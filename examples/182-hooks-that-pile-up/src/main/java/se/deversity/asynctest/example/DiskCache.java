package se.deversity.asynctest.example;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A cache that writes its entries out when it is closed, and when the JVM ends with it still open.
 *
 * <p>{@link #closeAndForgetTheHook} leaves its shutdown hook registered, and the JVM keeps the cache for it.
 * {@link #close} removes the hook.
 */
public final class DiskCache implements AutoCloseable {

    /** Where hooks go: the JVM, or a test's own call around it. */
    public interface Hooks {

        void add(Thread hook);

        void remove(Thread hook);

        Hooks OF_THE_JVM = new Hooks() {
            @Override
            public void add(Thread hook) {
                Runtime.getRuntime().addShutdownHook(hook);
            }

            @Override
            public void remove(Thread hook) {
                Runtime.getRuntime().removeShutdownHook(hook);
            }
        };
    }

    private final Map<String, byte[]> entries = new ConcurrentHashMap<>();
    private final Hooks hooks;
    private final Thread hook;

    public DiskCache(Hooks hooks) {
        this.hooks = hooks;
        this.hook = new Thread(this::flush, "flush-cache");
        hooks.add(hook);
    }

    public void put(String key, byte[] value) {
        entries.put(key, value);
    }

    /** What the hook does too. It must not remove the hook: that throws once the JVM is ending. */
    private void flush() {
        entries.clear(); // written to disk, in a real one
    }

    /** The bug: the cache is closed, and the JVM still holds it. */
    public void closeAndForgetTheHook() {
        flush();
    }

    /** The fix. */
    @Override
    public void close() {
        flush();
        hooks.remove(hook);
    }
}
