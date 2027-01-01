package se.deversity.asynctest.diagnostics;

/** Waits where the library's own records are kept: in this package, called from a body's hook. */
public final class RecordsStandIn {

    private RecordsStandIn() {
    }

    /** Waits for {@code monitor} as the records wait for a lock of their own. */
    public static void waitFor(Object monitor) {
        synchronized (monitor) {
            monitor.notifyAll();
        }
    }

    /** Runs code of the user's from the records, as a key's {@code equals} is. */
    public static void call(Runnable usersCode) {
        usersCode.run();
    }
}
