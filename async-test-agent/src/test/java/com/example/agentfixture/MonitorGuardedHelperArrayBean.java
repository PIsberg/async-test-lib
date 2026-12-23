package com.example.agentfixture;

/**
 * An array pool whose take and put-back run in a helper of another class, called from inside the
 * pool's {@code synchronized} block (#1815): the array form of {@link MonitorGuardedHelperPoolBean}.
 * The helper's class has no lock and no {@code synchronized}, so nothing in it shows that a lock is
 * held.
 */
public class MonitorGuardedHelperArrayBean {

    /** A pooled object. */
    public static class Item {
        public int uses;
    }

    /** The helper: its slots are read and written under whatever lock the caller holds. */
    public static class Slots {
        private final Item[] items = {new Item(), null};

        /** {@return the first item, leaving its slot empty} */
        public Item take() {
            Item taken = items[0];
            items[0] = null;
            return taken;
        }

        /** Puts {@code returned} back in the first slot. */
        public void put(Item returned) {
            items[0] = returned;
        }

        /** {@return the first item, leaving it in its slot} */
        public Item peek() {
            return items[0];
        }
    }

    private final Slots slots = new Slots();

    /** {@return the uses} Takes the item through the helper under this pool's monitor. */
    public int use() {
        Item item;
        synchronized (this) {
            item = slots.take();
        }
        int uses = ++item.uses;
        synchronized (this) {
            slots.put(item);
        }
        return uses;
    }

    /** {@return the uses} Broken: reads the item through the helper under no lock. */
    public int useWithoutTheMonitor() {
        return ++slots.peek().uses;
    }
}
