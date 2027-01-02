package se.deversity.asynctest;

import org.jspecify.annotations.Nullable;

import java.util.Collection;
import java.util.Iterator;
import java.util.ListIterator;
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.Stream;

import se.deversity.asynctest.diagnostics.HappensBefore;

/**
 * What {@link AgentCollectionHooks} does with each element a walk hands out, so that the walk orders the thread after
 * whoever put the element there, and the iterators it hands out in place of a container's own to do it. Each of those
 * delegates every call, so it behaves as the original does, but it is not the original's class.
 */
final class ReceivingIterators {

    private ReceivingIterators() {
    }

    /**
     * {@return what a walk of {@code container} does with each element before the program sees it, or {@code null} for
     * nothing} A container that orders what passes through it hands each element over by itself (#1294). A plain one
     * does under a lock: an element is taken as a {@code get} would take it, under the locks held when it is handed out
     * (#1752). A view of a plain map is walked for its map, which is what the values were put into.
     */
    static @Nullable Consumer<Object> receiving(@Nullable Object container) {
        if (container == null) {
            return null;
        }
        if (HappensBefore.publishesElements(container)) {
            return element -> AgentCollectionHooks.receive(container, element);
        }
        if (!HappensBefore.holdsAnyLock()) {
            return null;
        }
        Object map = HappensBefore.mapBehind(container);
        return map == null ? element -> AgentCollectionHooks.received(container, element)
                : element -> receivedFromView(map, element);
    }

    /** Receives an element of a view of the plain {@code map}. An entry stands for its value, which the walk reads next. */
    private static void receivedFromView(Object map, @Nullable Object element) {
        AgentCollectionHooks.received(map, element);
        // A JDK map's own entry only: one of the program's may do anything when it is asked.
        if (element instanceof Map.Entry<?, ?> entry && element.getClass().getClassLoader() == null) {
            try {
                AgentCollectionHooks.received(map, entry.getValue());
            } catch (IllegalStateException removed) { // NOPMD EmptyCatchBlock - the entry left its map
                // Map.Entry allows an entry whose mapping was removed to refuse; nothing to receive.
            }
        }
    }

    /** {@return {@code elements}, or an iterator in its place when something is to be done with each of them} */
    static Iterator<Object> receivingIterator(Object container, Iterator<Object> elements) {
        Consumer<Object> receiving = elements == null ? null : receiving(container);
        return receiving == null ? elements : new ReceivingIterator(elements, receiving);
    }

    /** {@return {@code elements}, each received as the pipeline reaches it, on the thread that does (#1294)} */
    static Stream<Object> receivingStream(Collection<Object> receiver,
            Stream<Object> elements) {
        Consumer<Object> receiving = elements == null ? null : receiving(receiver);
        return receiving == null ? elements : elements.peek(receiving);
    }

    /** {@return {@code elements} out of {@code container}, each received, up to the null the collection wrote after its last when {@code reused}} */
    static Object[] handedOut(Collection<?> container, Object[] elements, boolean reused) {
        Consumer<Object> receiving = elements == null ? null : receiving(container);
        if (receiving != null) {
            for (Object element : elements) {
                if (element == null && reused) {
                    break;
                }
                receiving.accept(element);
            }
        }
        return elements;
    }

    /** An iterator that has each element received as it hands it out: a for-each is a read of every element it visits. */
    private static final class ReceivingIterator implements Iterator<Object> {
        private final Iterator<Object> delegate;
        private final Consumer<Object> receiving;

        ReceivingIterator(Iterator<Object> delegate, Consumer<Object> receiving) {
            this.delegate = delegate;
            this.receiving = receiving;
        }

        @Override
        public boolean hasNext() {
            return delegate.hasNext();
        }

        @Override
        public @Nullable Object next() {
            Object element = delegate.next();
            receiving.accept(element);
            return element;
        }

        @Override
        public void remove() {
            delegate.remove();
        }

        @Override
        public void forEachRemaining(Consumer<? super Object> action) {
            delegate.forEachRemaining(receiving.andThen(action));
        }
    }

    /** {@link ReceivingIterator} for a walk that can go back: {@code previous} is a read too (#1294). */
    static final class ReceivingListIterator implements ListIterator<Object> {
        private final Object list;
        private final ListIterator<Object> delegate;
        private final Consumer<Object> receiving;

        ReceivingListIterator(Object list, ListIterator<Object> delegate, Consumer<Object> receiving) {
            this.list = list;
            this.delegate = delegate;
            this.receiving = receiving;
        }

        @Override
        public boolean hasNext() {
            return delegate.hasNext();
        }

        @Override
        public @Nullable Object next() {
            Object element = delegate.next();
            receiving.accept(element);
            return element;
        }

        @Override
        public boolean hasPrevious() {
            return delegate.hasPrevious();
        }

        @Override
        public @Nullable Object previous() {
            Object element = delegate.previous();
            receiving.accept(element);
            return element;
        }

        @Override
        public int nextIndex() {
            return delegate.nextIndex();
        }

        @Override
        public int previousIndex() {
            return delegate.previousIndex();
        }

        @Override
        public void remove() {
            delegate.remove();
        }

        @Override
        public void set(Object element) {
            AgentCollectionHooks.storingGuarded(list, element);
            delegate.set(element);
        }

        @Override
        public void add(Object element) {
            AgentCollectionHooks.storingGuarded(list, element);
            delegate.add(element);
        }

        @Override
        public void forEachRemaining(Consumer<? super Object> action) {
            delegate.forEachRemaining(receiving.andThen(action));
        }
    }
}
