package se.deversity.asynctest.agent;

import net.bytebuddy.ByteBuddy;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import se.deversity.asynctest.AgentConcurrencyUtilHooks;

import java.util.ArrayList;
import java.util.List;
import java.util.TimerTask;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * {@link TimerTaskWeaver} brackets a {@code TimerTask} subclass's {@code run()} with the start hook
 * at its entry and the end hook before each return, and leaves every other method and class alone
 * (#1351).
 */
class TimerTaskWeaverTest {

    /** A task with two returns, so each gets the end hook. */
    public static final class TwoReturns extends TimerTask {
        public boolean early;
        public int runs;

        @Override
        public void run() {
            runs++;
            if (early) {
                return;
            }
            runs++;
        }

        public void notRun() {
            runs--;
        }
    }

    /** Not a task: its run() is left alone. */
    public static final class NotATask implements Runnable {
        @Override
        public void run() {
            // nothing
        }
    }

    private static List<String> callsIn(Class<?> type, String method) {
        byte[] woven = new ByteBuddy().redefine(type)
                .visit(TimerTaskWeaver.of(AgentConcurrencyUtilHooks.class)).make().getBytes();
        List<String> calls = new ArrayList<>();
        new ClassReader(woven).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
                                             String[] exceptions) {
                if (!method.equals(name)) {
                    return null;
                }
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitMethodInsn(int opcode, String owner, String hook, String desc,
                                                boolean isInterface) {
                        if (hook.startsWith("timerTask")) {
                            calls.add(hook);
                        }
                    }

                    @Override
                    public void visitInsn(int opcode) {
                        if (opcode == Opcodes.RETURN) {
                            calls.add("RETURN");
                        }
                    }
                };
            }
        }, 0);
        return calls;
    }

    @Test
    void aTasksRunStartsWithTheStartHookAndEndsEachReturnWithTheEndHook() {
        assertEquals(List.of("timerTaskStarting", "timerTaskEnded", "RETURN", "timerTaskEnded", "RETURN"),
                callsIn(TwoReturns.class, "run"));
    }

    @Test
    void otherMethodsAndOtherClassesAreLeftAlone() {
        assertEquals(List.of("RETURN"), callsIn(TwoReturns.class, "notRun"));
        assertEquals(List.of("RETURN"), callsIn(NotATask.class, "run"));
    }

    @Test
    void aLibraryWithoutTheHooksIsRefused() {
        assertThrows(IllegalStateException.class, () -> TimerTaskWeaver.of(Object.class));
    }
}
