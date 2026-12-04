package com.example.agentfixture;

/**
 * A pool of one object whose take and put-back run in a helper of another class, called from
 * inside the pool's {@code synchronized} block (#1754). The helper's class has no lock and no
 * {@code synchronized}, so nothing in it shows that a lock is held.
 */
public class MonitorGuardedHelperPoolBean {

    /** A pooled object. */
    public static class Item {
        public int uses;
    }

    /** The helper: one slot, read and written by whoever calls it, under whatever lock they hold. */
    public static class Slot {
        private Item item = new Item();

        /** {@return the item, leaving the slot empty} */
        public Item take() {
            Item taken = item;
            item = null;
            return taken;
        }

        /** Puts {@code returned} back in the slot. */
        public void put(Item returned) {
            item = returned;
        }

        /** {@return the item, leaving it in the slot} */
        public Item peek() {
            return item;
        }
    }

    private final Slot slot = new Slot();

    /** {@return the uses} Takes the item through the helper under this pool's monitor. */
    public int use() {
        Item item;
        synchronized (this) {
            item = slot.take();
        }
        int uses = ++item.uses;
        synchronized (this) {
            slot.put(item);
        }
        return uses;
    }

    /** {@return the uses} Broken: reads the item through the helper under no lock. */
    public int useWithoutTheMonitor() {
        return ++slot.peek().uses;
    }
}
