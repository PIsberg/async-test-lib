package com.example.agentfixture;

import java.util.Collections;
import java.util.Map;
import java.util.Set;

/** Keeps its state in a {@code Collections.newSetFromMap} set, as safe as the map it is given (#1690). */
public class SetFromMapBean {

    private final Set<Object> entries;

    /** @param backing the empty map the set is built on */
    public SetFromMapBean(Map<Object, Boolean> backing) {
        entries = Collections.newSetFromMap(backing);
    }

    /** Writes and reads the set with no lock. @param entry the entry */
    public void record(Object entry) {
        entries.add(entry);
        entries.contains(entry);
    }
}
