package se.deversity.asynctest.example;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * A list of items that grows, and two ways to hand it out.
 *
 * <p>{@link #liveItems} wraps the list: the caller cannot change it, and sees every change made to it.
 * {@link #items} is the fix: a copy, made under the lock that {@link #add} takes.
 */
public final class Catalog {

    private final List<String> items = new ArrayList<>();

    public synchronized void add(String item) {
        items.add(item);
    }

    /** The bug: the caller reads the list itself, with no lock. */
    public List<String> liveItems() {
        return Collections.unmodifiableList(items);
    }

    /** The fix: what the caller gets does not change. */
    public synchronized List<String> items() {
        return List.copyOf(items);
    }
}
