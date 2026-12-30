package com.example.agentfixture;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Collections that change while somebody reads them through a live view (#2323), and the correct twins. No change
 * adds or removes an element, so no iterator throws and each finding is the detector's own.
 */
public final class PriceBoard {

    private final List<String> items = new ArrayList<>(List.of("tea", "milk", "honey"));
    private final List<String> listed = Collections.unmodifiableList(items);
    private final List<String> firstTwo = items.subList(0, 2);

    private final Map<String, Integer> prices = new HashMap<>(Map.of("tea", 1, "milk", 2));
    private final Map<String, Integer> priceList = Collections.unmodifiableMap(prices);

    private final List<String> own = new CopyOnWriteArrayList<>(List.of("tea", "milk"));
    private final List<String> listedOwn = Collections.unmodifiableList(own);

    /** The bug: the view is no copy. */
    public String renamedWhileListed(String name) {
        items.set(0, name);
        return listed.get(0);
    }

    /** The same through a part of the list. */
    public String renamedWhileAPartIsRead(String name) {
        items.set(1, name);
        return firstTwo.get(1);
    }

    /** The same with a map. */
    public Integer repricedWhileListed(int price) {
        prices.put("tea", price);
        return priceList.get("tea");
    }

    /** Everybody goes through the one part of the list: a race on that object, which SHARED_COLLECTIONS reports. */
    public String renamedAndReadThroughOnePart(String name) {
        firstTwo.set(1, name);
        return firstTwo.get(1);
    }

    /** One lock for the change and for the read. */
    public String renamedAndListedUnderOneLock(String name) {
        synchronized (items) {
            items.set(0, name);
        }
        synchronized (items) {
            return listed.get(0);
        }
    }

    /** A copy, made under the lock the change takes, is read without it. */
    public int renamedWhileACopyIsRead(String name) {
        List<String> copy;
        synchronized (items) {
            items.set(0, name);
            copy = List.copyOf(items);
        }
        return copy.get(0).length();
    }

    /** The list behind the view is one that may be read while it changes. */
    public String renamedInAListMadeForIt(String name) {
        own.set(0, name);
        return listedOwn.get(0);
    }

    /** Filled first, handed to another thread after that, and left alone from then on. */
    public static int filledAndThenListedElsewhere() throws InterruptedException {
        List<String> filled = new ArrayList<>();
        filled.add("tea");
        filled.add("milk");
        List<String> view = Collections.unmodifiableList(filled);
        int[] seen = new int[1];
        Thread reader = new Thread(() -> seen[0] = view.size());
        reader.start();
        reader.join();
        return seen[0];
    }
}
