package se.deversity.asynctest.agent;

import net.bytebuddy.jar.asm.Opcodes;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Which methods {@link PoolTaskWeaver} rewrites, and the local each one's task is in (#1173). */
class PoolTaskWeaverTest {

    private static final int PROTECTED = Opcodes.ACC_PROTECTED;

    @Test
    @DisplayName("a pool subclass's beforeExecute and afterExecute, and a handler's rejectedExecution, are rewritten")
    void theThreeMethodsAreSites() {
        PoolTaskWeaver.Site before = PoolTaskWeaver.site(true, false, PROTECTED, "beforeExecute",
                "(Ljava/lang/Thread;Ljava/lang/Runnable;)V");
        assertNotNull(before);
        assertEquals(2, before.slot(), "this, the worker, then the task");
        PoolTaskWeaver.Site after = PoolTaskWeaver.site(true, false, PROTECTED, "afterExecute",
                "(Ljava/lang/Runnable;Ljava/lang/Throwable;)V");
        assertNotNull(after);
        assertEquals(1, after.slot());
        PoolTaskWeaver.Site rejected = PoolTaskWeaver.site(false, true, Opcodes.ACC_PUBLIC, "rejectedExecution",
                "(Ljava/lang/Runnable;Ljava/util/concurrent/ThreadPoolExecutor;)V");
        assertNotNull(rejected);
        assertEquals(1, rejected.slot());
    }

    @Test
    @DisplayName("the same names elsewhere, static, abstract or with another descriptor are left alone")
    void othersAreNotSites() {
        assertNull(PoolTaskWeaver.site(false, true, PROTECTED, "beforeExecute",
                "(Ljava/lang/Thread;Ljava/lang/Runnable;)V"), "a handler's beforeExecute is no pool's");
        assertNull(PoolTaskWeaver.site(true, false, Opcodes.ACC_PUBLIC, "rejectedExecution",
                "(Ljava/lang/Runnable;Ljava/util/concurrent/ThreadPoolExecutor;)V"), "a pool is no handler");
        assertNull(PoolTaskWeaver.site(true, false, PROTECTED | Opcodes.ACC_STATIC, "beforeExecute",
                "(Ljava/lang/Thread;Ljava/lang/Runnable;)V"));
        assertNull(PoolTaskWeaver.site(true, false, PROTECTED | Opcodes.ACC_ABSTRACT, "afterExecute",
                "(Ljava/lang/Runnable;Ljava/lang/Throwable;)V"));
        assertNull(PoolTaskWeaver.site(true, false, PROTECTED, "afterExecute", "(Ljava/lang/Runnable;)V"));
        assertNull(PoolTaskWeaver.site(true, true, PROTECTED, "execute", "(Ljava/lang/Runnable;)V"),
                "an execute override still keeps its pool unwrapped");
    }

    @Test
    @DisplayName("a method a lambda handler may be written as is rewritten at its task, after what it captures (#1238)")
    void lambdaBodiesAreSites() {
        int lambda = Opcodes.ACC_PRIVATE | Opcodes.ACC_SYNTHETIC;
        String handled = "Ljava/lang/Runnable;Ljava/util/concurrent/ThreadPoolExecutor;)V";
        PoolTaskWeaver.Site plain = PoolTaskWeaver.handlerBody(lambda | Opcodes.ACC_STATIC, "lambda$new$0", "(" + handled);
        assertNotNull(plain);
        assertEquals(0, plain.slot(), "static, nothing captured");
        PoolTaskWeaver.Site capturing = PoolTaskWeaver.handlerBody(lambda, "lambda$new$1", "(JLjava/lang/String;" + handled);
        assertNotNull(capturing);
        assertEquals(4, capturing.slot(), "this, a two-slot long and a String come first");
        assertNull(PoolTaskWeaver.handlerBody(Opcodes.ACC_PUBLIC, "<init>", "(" + handled),
                "a constructor's parameters are its caller's, not a pool's");
        assertNull(PoolTaskWeaver.handlerBody(Opcodes.ACC_PUBLIC | Opcodes.ACC_ABSTRACT, "refused", "(" + handled));
        assertNull(PoolTaskWeaver.handlerBody(Opcodes.ACC_PUBLIC | Opcodes.ACC_NATIVE, "refused", "(" + handled));
        assertNull(PoolTaskWeaver.handlerBody(lambda, "lambda$new$2", "(Ljava/lang/Runnable;)V"));
    }

    @Test
    @DisplayName("a hooks class missing a hook is refused as a version skew")
    void missingHooksAreRefused() {
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> PoolTaskWeaver.of(Object.class));
        assertTrue(e.getMessage().contains("agent and library versions disagree"), e.getMessage());
    }
}
