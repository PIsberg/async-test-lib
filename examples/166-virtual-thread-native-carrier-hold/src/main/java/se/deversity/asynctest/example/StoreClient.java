package se.deversity.asynctest.example;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Reads values from an embedded native store (a JNI or FFM binding such as RocksDB or SQLite).
 *
 * <p>{@link #getDirect} makes the native call on the calling thread. Called from a virtual thread,
 * a call that blocks in the kernel never parks, so it holds its carrier for the whole call; with as
 * many such calls as carriers, every other virtual thread waits. {@link #get} hands the call to a
 * small pool of platform threads and waits for the result, which parks the virtual thread and gives
 * its carrier back.
 */
public final class StoreClient implements AutoCloseable {

    /** The native binding: each call may block in native code. */
    public interface NativeStore {
        byte[] get(String key);
    }

    /** Told around each native call, so a test can watch. */
    public interface Probe {
        Probe NONE = new Probe() { };

        default void enter(String call) { }

        default void exit(String call) { }
    }

    private final NativeStore store;
    private final Probe probe;
    private final ExecutorService nativePool;

    public StoreClient(NativeStore store, Probe probe, int nativeThreads) {
        this.store = store;
        this.probe = probe;
        this.nativePool = Executors.newFixedThreadPool(nativeThreads);
    }

    private byte[] call(String key) {
        probe.enter("store_get");
        try {
            return store.get(key);
        } finally {
            probe.exit("store_get");
        }
    }

    /** The shipped read: the native call runs on the caller's thread, virtual or not. */
    public byte[] getDirect(String key) {
        return call(key);
    }

    /** The fix: a platform pool thread makes the native call; the caller parks until it returns. */
    public byte[] get(String key) {
        try {
            return nativePool.submit(() -> call(key)).get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted reading " + key, e);
        } catch (ExecutionException e) {
            throw new IllegalStateException("reading " + key, e.getCause());
        }
    }

    @Override
    public void close() {
        nativePool.shutdown();
    }
}
