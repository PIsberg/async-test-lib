package se.deversity.asynctest.telemetry;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A {@code VarHandle} over a field the class inherits throws {@code InternalError} from
 * {@code describeConstable()}, which is an {@code Error} and escaped a {@code catch (RuntimeException)}
 * into the woven application (#1979, Disruptor's {@code Sequence}).
 */
class ReferenceSlotsInheritedFieldTest {

    static class Base {
        protected long value;
    }

    static class Derived extends Base {
    }

    @Test
    @DisplayName("a handle on an inherited field is unresolved, not an Error thrown into the caller (#1979)")
    void anInheritedFieldHandleIsOnlyUnresolved() throws Exception {
        VarHandle inherited = MethodHandles.lookup().findVarHandle(Derived.class, "value", long.class);

        // JDK 21 and 25 throw InternalError from describeConstable() here (so the answer is
        // unresolved); later JDKs describe it. Either is right: only an Error escaping is not.
        String described = assertDoesNotThrow(() -> ReferenceSlots.describe(inherited));
        assertTrue(described.isEmpty() || described.endsWith(".value"), described);
        assertDoesNotThrow(() -> ReferenceSlots.fieldOf(inherited));
    }

    @Test
    @DisplayName("a handle on a declared field still names it, so the fix does not blind the lookup")
    void aDeclaredFieldHandleStillNamesItsField() throws Exception {
        VarHandle declared = MethodHandles.lookup().findVarHandle(Base.class, "value", long.class);

        assertEquals(Base.class.getName() + ".value", ReferenceSlots.describe(declared));
    }
}
