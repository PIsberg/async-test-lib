package se.deversity.asynctest.agent;

import net.bytebuddy.jar.asm.Opcodes;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Which {@code VarHandle} calls are linked by the agent, by how javac declares them (#1317). */
class HandleCallsTest {

    private static boolean linked(String name, String descriptor) {
        return HandleCalls.isLinked(Opcodes.INVOKEVIRTUAL, "java/lang/invoke/VarHandle", name, descriptor);
    }

    @Test
    @DisplayName("a number, a char or a flag is followed on a static field, a field and an element")
    void aNumberIsFollowed() {
        for (String type : new String[] {"Z", "B", "S", "C", "I", "J", "F", "D", "Ljava/lang/Integer;", "Ljava/lang/Boolean;"}) {
            assertTrue(linked("getAcquire", "()" + type), type);
            assertTrue(linked("setRelease", "(LBox;" + type + ")V"), type);
            assertTrue(linked("compareAndSet", "([II" + type + type + ")Z"), type);
        }
    }

    @Test
    @DisplayName("a call is left alone that orders nothing, that names no one type, or whose coordinates are of another kind")
    void anyOtherIsLeftAlone() {
        assertFalse(linked("get", "(LBox;)I"), "a plain read");
        assertFalse(linked("getAcquire", "(LBox;)Ljava/lang/Object;"), "a reference");
        assertFalse(linked("getVolatile", "(LBox;)V"), "a read of nothing");
        assertFalse(linked("compareAndSet", "(LBox;IJ)Z"), "two types");
        assertFalse(linked("compareAndSet", "(LBox;ILjava/lang/Integer;)Z"), "a box and what it holds");
        assertFalse(linked("setRelease", "(LSegment;JI)V"), "an offset into a segment");
        assertFalse(linked("setRelease", "(LSegment;III)V"), "three coordinates");
        assertFalse(linked("setRelease", "(II)V"), "an index into nothing");
        assertFalse(linked("setRelease", "()V"), "no value");
        assertFalse(HandleCalls.isLinked(Opcodes.INVOKEVIRTUAL, "Own", "setRelease", "(LBox;I)V"), "a class of its own");
        assertFalse(HandleCalls.isLinked(Opcodes.INVOKESTATIC, "java/lang/invoke/VarHandle", "setRelease", "(LBox;I)V"), "static");
    }
}
