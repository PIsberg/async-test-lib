package se.deversity.asynctest.example;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A buffer outside the heap, to be freed by a {@link java.lang.ref.Cleaner} when nobody uses it any more.
 *
 * <p>{@link #leakingAction} reads the fields of the buffer, so the action holds the buffer and never runs.
 * {@link #action} is the fix: a record with the memory and the address.
 */
public final class NativeBuffer {

    /** Stands in for memory outside the heap: which addresses are taken. */
    public static final class Memory {
        private final AtomicLong next = new AtomicLong(1);
        private final Set<Long> taken = ConcurrentHashMap.newKeySet();

        long allocate() {
            long address = next.getAndIncrement();
            taken.add(address);
            return address;
        }

        void free(long address) {
            taken.remove(address);
        }

        /** {@return whether the memory at {@code address} is still taken} */
        public boolean isTaken(long address) {
            return taken.contains(address);
        }
    }

    private record Freeing(Memory memory, long address) implements Runnable {
        @Override
        public void run() {
            memory.free(address);
        }
    }

    private final Memory memory;
    private final long address;

    public NativeBuffer(Memory memory) {
        this.memory = memory;
        this.address = memory.allocate();
    }

    public long address() {
        return address;
    }

    /** The bug: both names are fields, so the lambda holds this buffer. */
    public Runnable leakingAction() {
        return () -> memory.free(address);
    }

    /** The fix. */
    public Runnable action() {
        return new Freeing(memory, address);
    }
}
