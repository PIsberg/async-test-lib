package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** State per object that keeps no object alive. */
class WeakInstancesTest {

    private final WeakInstances<String> states = new WeakInstances<>();

    @Test
    @DisplayName("equal objects have a state each")
    void byReference() {
        ArrayList<String> one = new ArrayList<>();
        ArrayList<String> other = new ArrayList<>();
        assertNull(states.get(one));
        assertEquals("one", states.computeIfAbsent(one, () -> "one"));
        assertEquals("other", states.computeIfAbsent(other, () -> "other"));
        one.add("changes its hashCode");
        assertEquals("one", states.computeIfAbsent(one, () -> "again"));
        states.clear();
        assertNull(states.get(one));
    }

    @Test
    @DisplayName("a state can be replaced and forgotten")
    void replacedAndForgotten() {
        ArrayList<String> one = new ArrayList<>();
        ArrayList<String> other = new ArrayList<>();
        states.put(one, "first");
        states.put(one, "second");
        states.put(other, "other");
        one.add("changes its hashCode");
        assertEquals("second", states.get(one));
        assertEquals("second", states.remove(one));
        assertNull(states.get(one));
        assertNull(states.remove(one));
        assertEquals("other", states.get(other));
    }

    @Test
    @DisplayName("a state goes only when it is the expected one, and joins the one there is")
    void expectedAndJoined() {
        ArrayList<String> one = new ArrayList<>();
        ArrayList<String> other = new ArrayList<>();
        states.merge(one, "a", String::concat);
        states.merge(one, "b", String::concat);
        one.add("changes its hashCode");
        assertEquals("ab", states.get(one));
        assertFalse(states.remove(one, "a"));
        assertFalse(states.remove(other, "ab"));
        assertTrue(states.remove(one, "ab"));
        assertTrue(states.isEmpty());
        assertNull(states.putIfAbsent(one, "c"));
        assertEquals("c", states.putIfAbsent(one, "d"));
        assertEquals("c", states.get(one));
    }

    @Test
    @DisplayName("the objects that have a state are listed, but not one that was collected")
    void listed() throws InterruptedException {
        ArrayList<String> one = new ArrayList<>();
        ArrayList<String> other = new ArrayList<>();
        states.put(one, "one");
        states.put(other, "other");
        states.put(new Object(), "gone");
        for (int i = 0; i < 100 && states.instances().size() > 2; i++) {
            System.gc();
            Thread.sleep(10);
        }
        assertEquals(2, states.instances().size());
        assertTrue(states.instances().stream().anyMatch(each -> each == one) && states.instances().stream().anyMatch(each -> each == other));
    }

    @Test
    @DisplayName("the state of a collected object goes when another is made or given")
    void collected() throws InterruptedException {
        states.computeIfAbsent(new Object(), () -> "gone");
        states.put(new Object(), "gone");
        for (int i = 0; i < 100 && states.values().contains("gone"); i++) {
            System.gc();
            Thread.sleep(10);
            states.computeIfAbsent(new Object(), () -> "next");
        }
        assertTrue(!states.values().contains("gone"), "dropped");
        for (int i = 0; i < 100 && states.values().contains("next"); i++) {
            System.gc();
            Thread.sleep(10);
            states.put(new Object(), "given");
        }
        assertTrue(!states.values().contains("next"), "dropped");
    }

    @Test
    @DisplayName("the state of a collected object goes when another is only looked up")
    void collectedWhileReading() throws InterruptedException {
        Object kept = new Object();
        states.put(kept, "kept");
        states.put(new Object(), "gone");
        for (int i = 0; i < 100 && states.values().contains("gone"); i++) {
            System.gc();
            Thread.sleep(10);
            assertEquals("kept", states.get(kept));
        }
        assertTrue(!states.values().contains("gone"), "dropped");
    }
}
