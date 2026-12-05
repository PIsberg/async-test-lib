package com.example.isolated;

import java.util.ArrayList;
import java.util.List;

/**
 * Loaded by {@code IsolatedLoaderChildMain} through a loader whose parent is the platform class
 * loader, so it cannot see the library (#1833). It has every shape a weaver changes: an accessor
 * pair, field reads and writes, a monitor, an array element, a collection call and a constructor.
 */
public class IsolatedBean {

    private int value;
    private final int[] slots = new int[2];
    private final List<String> names = new ArrayList<>();

    public int getValue() {
        return value;
    }

    public void setValue(int value) {
        this.value = value;
    }

    /**
     * {@return 5, after touching every shape above}
     */
    public int run() {
        setValue(3);
        slots[0] = getValue();
        names.add("one");
        synchronized (this) {
            value++;
        }
        return slots[0] + names.size() + value - 3;
    }
}
