package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Pins what {@link ABAProblemDetector} takes a value that came back for (#817, #1325, #1326). */
class SwappedValuesTest {

    private static class Node {
        Node next;
        Object payload;

        Node(Node next) {
            this.next = next;
        }
    }

    private record Name(String first, Integer second) { }

    private record Holder(Object held) { }

    private enum State { IDLE, BUSY { } }

    private static Node chain(int length, Node end) {
        Node head = end;
        for (int i = 0; i < length; i++) {
            head = new Node(head);
        }
        return head;
    }

    @Test
    void aValueWithNothingToChangeCarriesNoState() {
        assertFalse(SwappedValues.canCarryState(null));
        assertFalse(SwappedValues.canCarryState("text"));
        assertFalse(SwappedValues.canCarryState(BigInteger.TEN));
        assertFalse(SwappedValues.canCarryState(State.BUSY), "a constant with a body is one object too");
        assertFalse(SwappedValues.canCarryState(new Name("a", 1)));
        assertFalse(SwappedValues.canCarryState(new Holder(null)));
    }

    @Test
    void aValueThatReachesSomethingMutableCarriesState() {
        assertTrue(SwappedValues.canCarryState(new Node(null)));
        assertTrue(SwappedValues.canCarryState(new int[1]));
        assertTrue(SwappedValues.canCarryState(new Holder(new int[1])));
        assertTrue(SwappedValues.canCarryState(new Holder(new Holder(new Node(null)))));
        assertTrue(SwappedValues.canCarryState(new Holder(List.of("a"))),
                "a JDK collection's fields cannot be opened, so it may hold anything");
    }

    @Test
    void finalFieldsAreFollowedThreeDeep() {
        Object deep = new Node(null);
        for (int i = 0; i < 4; i++) {
            deep = new Holder(deep);
        }
        assertFalse(SwappedValues.canCarryState(deep));
    }

    @Test
    void aPushedNodeLeadsToTheHeadItWasPushedOver() {
        Node head = new Node(null);
        assertTrue(SwappedValues.leadsTo(new Node(head), head));
        assertTrue(SwappedValues.leadsTo(chain(8, head), head), "eight nodes pushed at once");
        assertFalse(SwappedValues.leadsTo(chain(9, head), head), "past the batch it follows");
        assertFalse(SwappedValues.leadsTo(head, head));
        assertFalse(SwappedValues.leadsTo(null, head));
        assertFalse(SwappedValues.leadsTo(new Node(null), head));
        assertFalse(SwappedValues.leadsTo("other", head), "a value of another kind has no link to it");
    }

    @Test
    void aNodeHoldsWhatAFieldOfItNames() throws IllegalAccessException {
        Node next = new Node(null);
        assertTrue(SwappedValues.holds(new Node(next), next));
        assertFalse(SwappedValues.holds(new Node(next), new Node(null)));
        assertFalse(SwappedValues.holds(new Node(null), null), "an empty link names nothing");
    }

    @Test
    void onlyFieldsThatCanBeReadAreCompared() {
        assertEquals(2, SwappedValues.MUTABLE_FIELDS.get(Node.class).fields().length);
        assertEquals(0, SwappedValues.MUTABLE_FIELDS.get(Name.class).fields().length);
        assertFalse(SwappedValues.MUTABLE_FIELDS.get(int[].class).readable(), "elements are no fields");
        assertFalse(SwappedValues.MUTABLE_FIELDS.get(java.util.ArrayList.class).readable());
        assertFalse(SwappedValues.REFERENCE_FIELDS.get(java.util.ArrayList.class).readable());
    }
}
