package com.example.agentfixture;

import java.util.AbstractSet;
import java.util.Collections;
import java.util.Iterator;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * Rooms of members kept as live sets in a {@code ConcurrentMap}, joined and left the way
 * netty-socketio 2.0.14's {@code Namespace} does (#1955), and the same rooms done with
 * {@code compute} and {@code computeIfPresent}.
 *
 * <p>{@link #join} adds to the set it read and reads the room back, retrying when the set it added
 * to is no longer the one mapped. {@link #leave} removes the member, and when the set looks empty
 * drops the room with {@code remove(room, Collections.emptySet())}. A join that adds after that
 * emptiness check and reads the room back before the removal is lost: its set leaves the map with
 * the member in it.
 */
public final class RoomMapBean {

    private final ConcurrentMap<String, Set<String>> rooms = new ConcurrentHashMap<>();

    /** Joins as netty-socketio does: get or putIfAbsent a set, add, and read the room back. */
    public void join(String room, String member) {
        join(room, member, () -> { });
    }

    /** {@link #join(String, String)}, running {@code afterAdd} between each add and its read-back. */
    public void join(String room, String member, Runnable afterAdd) {
        while (true) {
            Set<String> members = rooms.get(room);
            if (members == null) {
                Set<String> fresh = ConcurrentHashMap.newKeySet();
                Set<String> present = rooms.putIfAbsent(room, fresh);
                members = present != null ? present : fresh;
            }
            members.add(member);
            afterAdd.run();
            if (members == rooms.get(room)) {
                return;
            }
        }
    }

    /**
     * Joins without reading the room back (#2101): get or putIfAbsent a set, add, and return. An add
     * that lands after a leave compared the set with an empty one is lost, and nothing ever looks.
     */
    public void joinWithoutRecheck(String room, String member) {
        Set<String> members = rooms.get(room);
        if (members == null) {
            Set<String> fresh = ConcurrentHashMap.newKeySet();
            Set<String> present = rooms.putIfAbsent(room, fresh);
            members = present != null ? present : fresh;
        }
        members.add(member);
    }

    /**
     * Leaves as netty-socketio does. {@code insideTheRemoval} runs where the real race lands: inside
     * {@code remove(room, empty)}, after the map compared the live set with the empty one and before
     * it unlinks the entry. The comparison value stands in for {@code Collections.emptySet()}, equal
     * to it and to every empty set, and runs the window once it has answered.
     */
    public void leave(String room, String member, Runnable insideTheRemoval) {
        Set<String> members = rooms.get(room);
        if (members == null) {
            return;
        }
        members.remove(member);
        if (members.isEmpty()) {
            rooms.remove(room, new EmptyThenWindow(insideTheRemoval));
        }
    }

    /** An empty set whose {@code equals} runs a window after it compared. */
    private static final class EmptyThenWindow extends AbstractSet<String> {
        private final Runnable window;

        EmptyThenWindow(Runnable window) {
            this.window = window;
        }

        @Override
        public Iterator<String> iterator() {
            return Collections.emptyIterator();
        }

        @Override
        public int size() {
            return 0;
        }

        @Override
        public boolean equals(Object o) {
            boolean equal = super.equals(o);
            if (equal) {
                window.run();
            }
            return equal;
        }

        @Override
        public int hashCode() {
            return 0;
        }
    }

    /** Joins under the entry's lock, creating the set when the room is new. */
    public void joinAtomically(String room, String member) {
        rooms.compute(room, (k, members) -> {
            Set<String> set = members != null ? members : ConcurrentHashMap.newKeySet();
            set.add(member);
            return set;
        });
    }

    /** Leaves under the entry's lock, dropping the room when it is empty. */
    public void leaveAtomically(String room, String member) {
        rooms.computeIfPresent(room, (k, members) -> {
            members.remove(member);
            return members.isEmpty() ? null : members;
        });
    }

    /** {@return whether {@code member} is in the room the map holds} */
    public boolean member(String room, String member) {
        Set<String> members = rooms.get(room);
        return members != null && members.contains(member);
    }
}
