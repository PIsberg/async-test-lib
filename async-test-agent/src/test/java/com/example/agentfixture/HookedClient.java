package com.example.agentfixture;

/** A client with a shutdown hook of its own (#2330), which closing it leaves behind or removes. */
public final class HookedClient implements AutoCloseable {

    private static final class Holder {
        /** One for the program: its hook stays, and should. */
        static final HookedClient SHARED = new HookedClient();
    }

    private final Thread hook = new Thread(this::disconnect);
    private volatile boolean connected = true;

    public HookedClient() {
        Runtime.getRuntime().addShutdownHook(hook);
    }

    public static HookedClient shared() {
        return Holder.SHARED;
    }

    private void disconnect() {
        connected = false;
    }

    public boolean isConnected() {
        return connected;
    }

    /** The bug: the JVM still holds the hook, and that this client. */
    public void closeAndForgetTheHook() {
        disconnect();
    }

    @Override
    public void close() {
        disconnect();
        Runtime.getRuntime().removeShutdownHook(hook);
    }
}
