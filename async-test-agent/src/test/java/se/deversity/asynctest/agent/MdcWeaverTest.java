package se.deversity.asynctest.agent;

import net.bytebuddy.jar.asm.Opcodes;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Which call sites {@link MdcWeaver} follows, and how it copies the key for each (#2187). */
class MdcWeaverTest {

    private static final String MDC = "org/slf4j/MDC";
    private static final String S = "Ljava/lang/String;";

    private static int shape(String name, String descriptor) {
        return MdcWeaver.shape(Opcodes.INVOKESTATIC, MDC, name, descriptor);
    }

    @Test
    @DisplayName("get and remove copy the key on top; put and putCloseable the key under the value")
    void keyedCallsCopyTheKey() {
        assertEquals(MdcWeaver.KEY_ON_TOP, shape("get", "(" + S + ")" + S));
        assertEquals(MdcWeaver.KEY_ON_TOP, shape("remove", "(" + S + ")V"));
        assertEquals(MdcWeaver.KEY_UNDER_VALUE, shape("put", "(" + S + S + ")V"));
        assertEquals(MdcWeaver.KEY_UNDER_VALUE,
                shape("putCloseable", "(" + S + S + ")Lorg/slf4j/MDC$MDCCloseable;"));
    }

    @Test
    @DisplayName("clear and setContextMap replace the whole map and copy nothing")
    void wholeMapCalls() {
        assertEquals(MdcWeaver.WHOLE_MAP, shape("clear", "()V"));
        assertEquals(MdcWeaver.WHOLE_MAP, shape("setContextMap", "(Ljava/util/Map;)V"));
    }

    @Test
    @DisplayName("other MDC calls, other owners and non-static calls are left alone")
    void othersAreNotMatched() {
        assertEquals(MdcWeaver.NONE, shape("getCopyOfContextMap", "()Ljava/util/Map;"));
        assertEquals(MdcWeaver.NONE, shape("pushByKey", "(" + S + S + ")V"));
        assertEquals(MdcWeaver.NONE, MdcWeaver.shape(Opcodes.INVOKESTATIC, "org/slf4j/spi/MDCAdapter",
                "get", "(" + S + ")" + S));
        assertEquals(MdcWeaver.NONE, MdcWeaver.shape(Opcodes.INVOKEVIRTUAL, MDC, "get", "(" + S + ")" + S));
    }
}
