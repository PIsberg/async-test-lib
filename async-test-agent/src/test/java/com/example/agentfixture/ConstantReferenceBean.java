package com.example.agentfixture;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.stream.Stream;

/** Calls a collection through a method reference its static initializer made, as a table of functions does. */
public class ConstantReferenceBean {

    private static final BiConsumer<List<String>, String> ADD = List::add;

    /** Filled through references by its own static initializer, and only read after it. */
    public static final class Names {

        private static final LinkedHashSet<String> ALL =
                Stream.of("one", "two").collect(LinkedHashSet::new, LinkedHashSet::add, LinkedHashSet::addAll);

        private Names() {
        }

        /** {@return whether {@code name} is one of them} */
        public static boolean has(String name) {
            return ALL.contains(name);
        }
    }

    private final List<String> unguarded = new ArrayList<>();
    private final List<String> guarded = new LinkedList<>();

    /** Adds to an {@code ArrayList} under no lock. */
    public void add() {
        ADD.accept(unguarded, "one");
    }

    /** Adds to a {@code LinkedList} under this object's monitor. */
    public synchronized void addUnderTheLock() {
        ADD.accept(guarded, "one");
    }
}
