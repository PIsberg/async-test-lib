package se.deversity.asynctest.agent;

import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every {@code borrowObject} form {@link PoolHandOffWeaver#isPoolCall} recognises has a copy of the
 * pool to put under it (#2058). The two are kept in step by hand; a form added to one alone would
 * weave a stack the verifier rejects, which leaves a retransformed class unwoven with no finding.
 */
class PoolHandOffWeaverTest {

    private static final String POOL = "org/apache/commons/pool2/impl/GenericObjectPool";

    @Test
    void everyRecognisedBorrowHasACopyUnderItsArguments() {
        for (String descriptor : List.of("()Ljava/lang/Object;", "(Ljava/time/Duration;)Ljava/lang/Object;",
                "(J)Ljava/lang/Object;")) {
            assertTrue(PoolHandOffWeaver.isPoolCall(Opcodes.INVOKEVIRTUAL, POOL, "borrowObject", descriptor, false),
                    descriptor + " is a borrow");
            assertDoesNotThrow(() -> PoolHandOffWeaver.copyPoolUnderBorrowArguments(
                    new MethodVisitor(Opcodes.ASM9) { }, descriptor), descriptor);
        }
    }

    @Test
    void aBorrowFormWithNoCopyIsRefusedRatherThanWovenWrong() {
        String keyed = "(Ljava/lang/Object;)Ljava/lang/Object;";
        assertTrue(!PoolHandOffWeaver.isPoolCall(Opcodes.INVOKEVIRTUAL, POOL, "borrowObject", keyed, false),
                "a keyed borrow is not recognised");
        assertThrows(IllegalArgumentException.class, () -> PoolHandOffWeaver.copyPoolUnderBorrowArguments(
                new MethodVisitor(Opcodes.ASM9) { }, keyed));
    }
}
