package se.deversity.asynctest.example;

import java.util.function.Supplier;

/**
 * Runs the work of a plugin with the plugin's class loader as the context class loader of the thread.
 *
 * <p>{@link #runAndForget} leaves the thread like that. {@link #run} is the fix: it puts the old class loader
 * back, also when the plugin throws.
 */
public final class PluginRunner {

    private final ClassLoader plugin;

    public PluginRunner(ClassLoader plugin) {
        this.plugin = plugin;
    }

    /** The bug: the thread keeps the plugin's class loader, and whoever uses the thread next has it too. */
    public <T> T runAndForget(Supplier<T> work) {
        Thread.currentThread().setContextClassLoader(plugin);
        return work.get();
    }

    /** The fix. */
    public <T> T run(Supplier<T> work) {
        Thread thread = Thread.currentThread();
        ClassLoader before = thread.getContextClassLoader();
        thread.setContextClassLoader(plugin);
        try {
            return work.get();
        } finally {
            thread.setContextClassLoader(before);
        }
    }
}
