package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
    @DisplayName("the state of a collected object goes when another is made")
    void collected() throws InterruptedException {
        states.computeIfAbsent(new Object(), () -> "gone");
        for (int i = 0; i < 100 && states.values().contains("gone"); i++) {
            System.gc();
            Thread.sleep(10);
            states.computeIfAbsent(new Object(), () -> "next");
        }
        assertTrue(!states.values().contains("gone"), "dropped");
    }
}
