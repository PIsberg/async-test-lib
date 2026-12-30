package com.example.agentfixture;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;

/** Tasks that work with a plugin's class loader (#2326): one leaves it on its thread, the others do not. */
public final class PluginTasks {

    /** The class loader of a plugin. */
    private static final class PluginLoader extends ClassLoader {
        PluginLoader() {
            super("reports", PluginTasks.class.getClassLoader());
        }
    }

    private static final ClassLoader PLUGIN = new PluginLoader();

    private PluginTasks() { }

    /** The bug, on the calling thread: whoever runs next on it has the plugin's class loader. */
    public static String render() {
        Thread.currentThread().setContextClassLoader(PLUGIN);
        return PLUGIN.getName();
    }

    /** The same work, and the thread is left as it was. */
    public static String renderAndPutBack() {
        Thread thread = Thread.currentThread();
        ClassLoader before = thread.getContextClassLoader();
        thread.setContextClassLoader(PLUGIN);
        try {
            return PLUGIN.getName();
        } finally {
            thread.setContextClassLoader(before);
        }
    }

    public static String renderedOn(ExecutorService pool) throws InterruptedException, ExecutionException {
        return pool.submit(PluginTasks::render).get();
    }

    public static String renderedAndPutBackOn(ExecutorService pool) throws InterruptedException, ExecutionException {
        return pool.submit(PluginTasks::renderAndPutBack).get();
    }
}
