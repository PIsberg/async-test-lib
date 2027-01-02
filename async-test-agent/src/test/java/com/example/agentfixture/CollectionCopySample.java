package com.example.agentfixture;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.function.UnaryOperator;

/** The shapes javac gives a copy of a collection, each of which has to verify once it is woven (#2374). */
public class CollectionCopySample extends ArrayList<Object> {

    private static final long serialVersionUID = 1L;

    /** Copied by the static initializer, whose calls are left alone. */
    static final List<Object> TABLE = new ArrayList<>(List.of("table"));

    public CollectionCopySample(Collection<?> source) {
        super(source);
    }

    /** Hands a copy to the constructor above. */
    public CollectionCopySample(Object[] source) {
        this(new ArrayList<>(List.of(source)));
    }

    public static Object plain(Collection<?> source) {
        return new ArrayList<>(source);
    }

    public static Object map(Map<?, ?> source) {
        return new HashMap<>(source);
    }

    public static Object sorted(SortedSet<?> source) {
        return new TreeSet<>(source);
    }

    public static Object ofAClass(PriorityQueue<?> source) {
        return new PriorityQueue<>(source);
    }

    public static Object copyOf(Collection<?> source) {
        return List.copyOf(source);
    }

    public static void dropped(Collection<?> source) {
        new ArrayList<>(source);
        List.copyOf(source);
    }

    public static Object nested(Collection<?> source) {
        return new ArrayList<>(new HashSet<>(source));
    }

    public static Object withABranchInItsArguments(Collection<?> source, boolean fallBack) {
        return new ArrayList<>(fallBack ? new ArrayList<>() : source);
    }

    /** A long and a double lie under the new object on the stack. */
    public static String amongTwoSlotValues(Collection<?> source, long before, double after) {
        return before + after + String.valueOf(new ArrayList<>(source)) + before;
    }

    /** Copied by the static initializer through a reference it does not keep, and left alone as the one above. */
    static final Object USED = Optional.of(List.of("used")).map(ArrayList::new).get();

    /** A reference kept by the static initializer and called by whoever comes later (#2376). */
    static final Function<Collection<Object>, List<Object>> KEPT = ArrayList::new;

    public static Object byAKeptReference(Collection<Object> source) {
        return KEPT.apply(source);
    }

    public static Object byReference(Collection<Object> source) {
        Function<Collection<Object>, Object> copy = HashSet::new;
        return copy.apply(source);
    }

    public static Object byCopyOfReference(Collection<Object> source) {
        UnaryOperator<Collection<Object>> copy = List::copyOf;
        return copy.apply(source);
    }

    /** A reference whose copy nobody is given. */
    public static Object byReferenceForNothing(Collection<Object> source) {
        Consumer<Collection<Object>> copy = ArrayList::new;
        copy.accept(source);
        return source;
    }

    /** Takes a capacity and no source. */
    public static Object byReferenceWithACapacity(int capacity) {
        IntFunction<List<Object>> sized = ArrayList::new;
        return sized.apply(capacity);
    }

    /** Takes no source, so it is no copy. */
    public static Object withACapacity() {
        return new ArrayList<>(16);
    }

    public static Object orElse(Collection<?> source, Object otherwise) {
        try {
            return new ArrayList<>(source);
        } catch (NullPointerException none) {
            return otherwise;
        }
    }
}
