package se.deversity.asynctest.diagnostics;

import org.jspecify.annotations.Nullable;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicReferenceFieldUpdater;

/**
 * A synchronization object's clock, which {@link HappensBefore#release} and {@link HappensBefore#acquire} use, and the
 * separate clocks of its volatile fields, which {@link HappensBefore#releaseVolatile} and the volatile
 * acquires use (#742).
 */
final class SyncClock extends HappensBefore.Clock {

    private static final AtomicReferenceFieldUpdater<SyncClock, FieldClock> FIELDS =
            AtomicReferenceFieldUpdater.newUpdater(SyncClock.class, FieldClock.class, "fields");

    /** The key this clock is stored under, which knows the object while it lives. */
    final IdentityKey.Weak key;

    /** The object's volatile fields used so far, newest first; only ever prepended to. */
    private volatile @Nullable FieldClock fields;

    SyncClock(IdentityKey.Weak key) {
        this.key = key;
    }

    @SuppressWarnings("rawtypes")
    private static final AtomicReferenceFieldUpdater<SyncClock, ConcurrentMap> ELEMENTS =
            AtomicReferenceFieldUpdater.newUpdater(SyncClock.class, ConcurrentMap.class, "elements");

    /**
     * An array's element clocks, by index; {@code null} until the first. Kept apart from
     * {@link #fields}, which is walked on every lookup: an array of N elements made N entries,
     * so reading each element once took time in N squared, 77 s for 80,000 (#1848).
     */
    @SuppressWarnings("rawtypes")
    private volatile @Nullable ConcurrentMap elements;

    /**
     * {@return whether {@code field} names an array element} An element's clock is kept under its
     * index ({@code ReferenceSlots.element}), and no field name starts with a digit or a minus.
     */
    private static boolean isElement(String field) {
        if (field.isEmpty()) {
            return false;
        }
        char first = field.charAt(0);
        return (first >= '0' && first <= '9') || first == '-';
    }

    @SuppressWarnings("unchecked")
    private @Nullable ConcurrentMap<String, FieldClock> elements() {
        return elements;
    }

    /** {@return the clock of {@code field}, or {@code null} while nobody has used it} */
    @Nullable FieldClock find(String field) {
        return find(field, HappensBefore.simpleNameHash(field));
    }

    /** {@link #find(String)} with the field's {@link HappensBefore#simpleNameHash} already known. */
    @Nullable FieldClock find(String field, int hash) {
        if (isElement(field)) {
            ConcurrentMap<String, FieldClock> byIndex = elements();
            return byIndex == null ? null : byIndex.get(field);
        }
        FieldClock head = fields;
        FieldIndex indexed = index;
        FieldClock stop = indexed == null ? null : indexed.head;
        int walked = 0;
        // Up to the indexed part, by identity: the index holds that node and all after it.
        for (FieldClock clock = head; clock != stop && clock != null; clock = clock.next) { // NOPMD CompareObjectsWithEquals
            if (clock.nameHash == hash && HappensBefore.sameField(clock.field, field)) {
                indexIfLong(walked, head);
                return clock;
            }
            walked++;
        }
        indexIfLong(walked, head);
        return indexed == null ? null : indexed.find(field, hash);
    }

    private void indexIfLong(int walked, @Nullable FieldClock head) {
        if (walked >= FieldIndex.FROM && head != null) {
            // Racing builders each publish an index of some head of the same list, and every
            // one is valid: the list is only prepended to, so a walk from any later head
            // reaches it.
            index = new FieldIndex(head);
        }
    }

    /**
     * A hashed copy of {@link #fields} from {@code head} down, built once a lookup has walked
     * {@link FieldIndex#FROM} fields not in it, {@code null} before (#1973). A lock held around a whole
     * library's work collects every field stored under it: ClassGraph's scan put 43 on one,
     * and with {@code fields=true} every plain reference load under the lock looked its field
     * up there, 4.7 billion lookups in 250 s at 11 fields walked each. Built only for a long
     * list, so an object with a few fields pays nothing.
     */
    private volatile @Nullable FieldIndex index;

    /** Open addressing by {@link FieldClock#nameHash}, newest first within a probe run. */
    private static final class FieldIndex {

        /** The list length from which a lookup builds an index. */
        static final int FROM = 8;

        final FieldClock head;

        private final @Nullable FieldClock[] table;

        FieldIndex(FieldClock head) {
            int count = 0;
            for (FieldClock clock = head; clock != null; clock = clock.next) {
                count++;
            }
            FieldClock[] slots = new FieldClock[Integer.highestOneBit(count * 2 + 1) << 1];
            int mask = slots.length - 1;
            // Newest first, as the list is: names sameField accepts share a simple-name hash,
            // so they share a probe run, and the newest is met first there, as in the walk.
            for (FieldClock clock = head; clock != null; clock = clock.next) {
                int slot = mix(clock.nameHash) & mask;
                while (slots[slot] != null) {
                    slot = (slot + 1) & mask;
                }
                slots[slot] = clock;
            }
            this.head = head;
            this.table = slots;
        }

        @Nullable FieldClock find(String field, int hash) {
            int mask = table.length - 1;
            for (int slot = mix(hash) & mask; ; slot = (slot + 1) & mask) {
                FieldClock clock = table[slot];
                if (clock == null) {
                    return null;
                }
                if (clock.nameHash == hash && HappensBefore.sameField(clock.field, field)) {
                    return clock;
                }
            }
        }

        private static int mix(int hash) {
            return hash ^ (hash >>> 16);
        }
    }

    /**
     * {@return the clock of {@code field}, created on first use}
     *
     * <p>Lock-free: the recording threads are the racing threads, and a monitor here would
     * serialize them.
     */
    FieldClock field(String field) {
        if (isElement(field)) {
            return element(field);
        }
        for (;;) {
            FieldClock seen = fields;
            // Reads the head again, which is at least as new as seen: a name found there is
            // the field's clock, and one missing from it is missing from seen too.
            FieldClock found = find(field, HappensBefore.simpleNameHash(field));
            if (found != null) {
                return found;
            }
            FieldClock created = new FieldClock(this, field, seen);
            if (FIELDS.compareAndSet(this, seen, created)) {
                return created;
            }
        }
    }

    /** {@return the clock of the element at {@code index}, created on first use} */
    private FieldClock element(String index) {
        ConcurrentMap<String, FieldClock> byIndex = elements();
        while (byIndex == null) {
            ConcurrentMap<String, FieldClock> fresh = new ConcurrentHashMap<>();
            byIndex = ELEMENTS.compareAndSet(this, null, fresh) ? fresh : elements();
        }
        FieldClock found = byIndex.get(index);
        if (found != null) {
            return found;
        }
        FieldClock created = new FieldClock(this, index, null);
        FieldClock raced = byIndex.putIfAbsent(index, created);
        return raced != null ? raced : created;
    }
}
