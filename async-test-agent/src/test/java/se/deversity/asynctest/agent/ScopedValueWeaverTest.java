package se.deversity.asynctest.agent;

import net.bytebuddy.jar.asm.Opcodes;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Which call sites {@link ScopedValueWeaver} follows, and where each finds the scoped value (#2187). */
class ScopedValueWeaverTest {

    private static final String SV = "java/lang/ScopedValue";
    private static final String O = "Ljava/lang/Object;";

    @Test
    @DisplayName("get and isBound copy the receiver on top; orElse and orElseThrow the one under the argument")
    void reads() {
        assertEquals(ScopedValueWeaver.READ_ON_TOP, ScopedValueWeaver.shape(Opcodes.INVOKEVIRTUAL, SV, "get", "()" + O));
        assertEquals(ScopedValueWeaver.READ_ON_TOP, ScopedValueWeaver.shape(Opcodes.INVOKEVIRTUAL, SV, "isBound", "()Z"));
        assertEquals(ScopedValueWeaver.READ_UNDER_ARGUMENT,
                ScopedValueWeaver.shape(Opcodes.INVOKEVIRTUAL, SV, "orElse", "(" + O + ")" + O));
        assertEquals(ScopedValueWeaver.READ_UNDER_ARGUMENT,
                ScopedValueWeaver.shape(Opcodes.INVOKEVIRTUAL, SV, "orElseThrow", "(Ljava/util/function/Supplier;)" + O));
    }

    @Test
    @DisplayName("the static where and the carrier's where bind the scoped value under its value")
    void bindings() {
        assertEquals(ScopedValueWeaver.BOUND_UNDER_VALUE, ScopedValueWeaver.shape(Opcodes.INVOKESTATIC, SV, "where",
                "(L" + SV + ";" + O + ")L" + SV + "$Carrier;"));
        assertEquals(ScopedValueWeaver.BOUND_UNDER_VALUE, ScopedValueWeaver.shape(Opcodes.INVOKEVIRTUAL,
                SV + "$Carrier", "where", "(L" + SV + ";" + O + ")L" + SV + "$Carrier;"));
    }

    @Test
    @DisplayName("other calls, owners and opcodes are left alone")
    void others() {
        assertEquals(ScopedValueWeaver.NONE, ScopedValueWeaver.shape(Opcodes.INVOKESTATIC, SV, "newInstance", "()L" + SV + ";"));
        assertEquals(ScopedValueWeaver.NONE, ScopedValueWeaver.shape(Opcodes.INVOKEVIRTUAL, SV + "$Carrier", "run",
                "(Ljava/lang/Runnable;)V"));
        assertEquals(ScopedValueWeaver.NONE, ScopedValueWeaver.shape(Opcodes.INVOKEVIRTUAL, "java/lang/ThreadLocal", "get", "()" + O));
        assertEquals(ScopedValueWeaver.NONE, ScopedValueWeaver.shape(Opcodes.INVOKESTATIC, SV, "get", "()" + O));
    }
}
