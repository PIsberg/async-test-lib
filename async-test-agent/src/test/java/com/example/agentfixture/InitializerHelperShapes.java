package com.example.agentfixture;

import java.util.ArrayList;
import java.util.List;

/**
 * One private method per answer to "does only the static initializer reach it?" (#1616), for
 * {@code CollectionAccessWeaverInitializerHelpersTest}.
 */
public final class InitializerHelperShapes {

    private static final List<String> NAMES = new ArrayList<>();
    private static final Runnable LATER;

    static {
        fill(3);
        alsoAtRunTime("x");
        handedOut();
        LATER = InitializerHelperShapes::handedOut;
    }

    private InitializerHelperShapes() {
    }

    /** Reached only from the initializer: spared. */
    private static void fill(int count) {
        for (int i = 0; i < count; i++) {
            add("n" + i);
        }
    }

    /** Reached only through {@link #fill}, and from itself: spared. */
    private static void add(String name) {
        if (name.isEmpty()) {
            add("empty");
            return;
        }
        NAMES.add(name);
    }

    /** Called by the initializer and by a public method, so it runs during a test: woven. */
    private static void alsoAtRunTime(String name) {
        NAMES.add(name);
    }

    /** Called by the initializer, but also handed out as a method reference, so anyone may call it: woven. */
    private static void handedOut() {
        NAMES.add("later");
    }

    /** Never called: nothing reaches it from the initializer, woven. */
    private static void unused() {
        NAMES.add("unused");
    }

    public static void atRunTime() {
        alsoAtRunTime("y");
        LATER.run();
    }
}
