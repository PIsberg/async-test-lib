package se.deversity.asynctest;

import org.jspecify.annotations.Nullable;

import java.util.Iterator;
import java.util.Objects;

/**
 * The iterators {@link AgentCollectionHooks} hands out in place of a container's own, so that a walk orders the thread
 * after whoever put each element there. Each delegates every call.
 */
final class ReceivingIterators {

    private ReceivingIterators() {
    }

    /**
     * An iterator over a container that orders its elements, acquiring each as it hands it out
     * (#1294): a for-each is a read of every element it visits.
     */
    static final class ReceivingIterator implements Iterator<Object> {
        private final Object container;
        private final Iterator<Object> delegate;

        ReceivingIterator(Object container, Iterator<Object> delegate) {
            this.container = container;
            this.delegate = delegate;
        }

        @Override
        public boolean hasNext() {
            return delegate.hasNext();
        }

        @Override
        public @Nullable Object next() {
            Object element = delegate.next();
            AgentCollectionHooks.receive(container, element);
            return element;
        }

        @Override
        public void remove() {
            delegate.remove();
        }

        @Override
        public void forEachRemaining(java.util.function.Consumer<? super Object> action) {
            Objects.requireNonNull(action);
            delegate.forEachRemaining(element -> {
                AgentCollectionHooks.receive(container, element);
                action.accept(element);
            });
        }
    }

    /**
     * The iterator of a plain container walked under a lock (#1752): each element it hands out is
     * taken as a {@code get} would take it, under the locks held when {@code next} is called. It
     * delegates every call, so it behaves as the original does, but it is not the original's class.
     */
    static final class GuardedIterator implements Iterator<Object> {
        private final Object container;
        private final Iterator<Object> delegate;

        GuardedIterator(Object container, Iterator<Object> delegate) {
            this.container = container;
            this.delegate = delegate;
        }

        @Override
        public boolean hasNext() {
            return delegate.hasNext();
        }

        @Override
        public @Nullable Object next() {
            return AgentCollectionHooks.received(container, delegate.next());
        }

        @Override
        public void remove() {
            delegate.remove();
        }

        @Override
        public void forEachRemaining(java.util.function.Consumer<? super Object> action) {
            Objects.requireNonNull(action);
            delegate.forEachRemaining(element -> action.accept(AgentCollectionHooks.received(container, element)));
        }
    }

    /** {@link ReceivingIterator} for a walk that can go back: {@code previous} is a read too (#1294). */
    static final class ReceivingListIterator implements java.util.ListIterator<Object> {
        private final java.util.ListIterator<Object> delegate;

        ReceivingListIterator(java.util.ListIterator<Object> delegate) {
            this.delegate = delegate;
        }

        @Override
        public boolean hasNext() {
            return delegate.hasNext();
        }

        @Override
        public @Nullable Object next() {
            Object element = delegate.next();
            AgentCollectionHooks.receive(element);
            return element;
        }

        @Override
        public boolean hasPrevious() {
            return delegate.hasPrevious();
        }

        @Override
        public @Nullable Object previous() {
            Object element = delegate.previous();
            AgentCollectionHooks.receive(element);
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
            delegate.set(element);
        }

        @Override
        public void add(Object element) {
            delegate.add(element);
        }

        @Override
        public void forEachRemaining(java.util.function.Consumer<? super Object> action) {
            Objects.requireNonNull(action);
            delegate.forEachRemaining(element -> {
                AgentCollectionHooks.receive(element);
                action.accept(element);
            });
        }
    }
}
