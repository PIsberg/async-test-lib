package com.example.agentfixture;

import java.util.PrimitiveIterator;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.DelayQueue;
import java.util.concurrent.Delayed;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinTask;

/** Overrides of JDK methods that narrow a type, to which javac adds a bridge that calls them. */
public final class NarrowedOverrides {

    private NarrowedOverrides() {
    }

    /** Counts what it is given. */
    public static class CountingPool extends ForkJoinPool {
        public int submitted;

        public CountingPool() {
            super(1);
        }

        @Override
        public <T> ForkJoinTask<T> submit(Callable<T> task) {
            submitted++;
            return super.submit(task);
        }
    }

    /** Takes and returns an {@code E}, which is a {@code Delayed}. */
    public static class CountingQueue<E extends Delayed> extends DelayQueue<E> {
        public int put;

        @Override
        public void put(E added) {
            put++;
            super.put(added);
        }

        @Override
        public E poll() {
            return super.poll();
        }
    }

    /** Hands out its own kind of key set. */
    public static class KeyedMap extends ConcurrentHashMap<String, String> {
        private static final long serialVersionUID = 1L;

        @Override
        public KeySetView<String, String> keySet() {
            return super.keySet();
        }
    }

    /** Counts from one. */
    public static class Numbers implements PrimitiveIterator.OfInt {
        private int last;

        @Override
        public boolean hasNext() {
            return true;
        }

        @Override
        public int nextInt() {
            return ++last;
        }

        @Override
        public Integer next() {
            return nextInt();
        }
    }
}
