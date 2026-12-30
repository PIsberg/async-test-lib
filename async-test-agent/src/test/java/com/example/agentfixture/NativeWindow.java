package com.example.agentfixture;

import java.lang.ref.Cleaner;
import java.util.concurrent.atomic.AtomicInteger;

/** A window with a handle to free (#2324): the first three actions hold the window, the others do not. */
public final class NativeWindow {

    private static final Cleaner CLEANER = Cleaner.create();

    private static final AtomicInteger FREED = new AtomicInteger();

    private final int handle;

    /** An action whose field is dropped once the window is set up. */
    private static final class Closing implements Runnable {
        private NativeWindow opening;
        private final int handle;

        Closing(NativeWindow opening) {
            this.opening = opening;
            this.handle = opening.handle;
        }

        void opened() {
            opening = null;
        }

        @Override
        public void run() {
            free(handle);
        }
    }

    private NativeWindow(int handle) {
        this.handle = handle;
    }

    private static void free(int handle) {
        FREED.addAndGet(handle);
    }

    private void close() {
        free(handle);
    }

    /** The bug, as a lambda that reads a field. */
    public static void openWithALambda() {
        NativeWindow window = new NativeWindow(1);
        window.registerLambda();
    }

    private void registerLambda() {
        CLEANER.register(this, () -> free(handle));
    }

    /** The bug, as a method reference. */
    public static void openWithAMethodReference() {
        NativeWindow window = new NativeWindow(1);
        CLEANER.register(window, window::close);
    }

    /** The bug, as an inner class. */
    public static void openWithAnInnerClass() {
        new NativeWindow(1).registerInnerClass();
    }

    private void registerInnerClass() {
        CLEANER.register(this, new Runnable() {
            @Override
            public void run() {
                close();
            }
        });
    }

    /** The action holds the number only. */
    public static void openWithTheHandle() {
        NativeWindow window = new NativeWindow(1);
        int handle = window.handle;
        CLEANER.register(window, () -> free(handle));
    }

    /** The action holds the window while it opens, and lets go of it. */
    public static void openAndLetGo() {
        NativeWindow window = new NativeWindow(1);
        Closing closing = new Closing(window);
        CLEANER.register(window, closing);
        closing.opened();
    }
}
