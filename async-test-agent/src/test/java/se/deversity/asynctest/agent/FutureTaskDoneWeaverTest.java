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
import java.util.concurrent.FutureTask;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** {@link FutureTaskDoneWeaver} puts its hook first in a {@code FutureTask} subclass's {@code done()}, and nowhere else (#1307). */
class FutureTaskDoneWeaverTest {

    /** A task with a {@code done()} of its own, and a method that only looks like one. */
    public static class Telling extends FutureTask<Integer> {
        public int told;

        public Telling() {
            super(() -> 1);
        }

        @Override
        protected void done() {
            super.done();
        }

        public void done(int times) {
            super.run();
        }
    }

    /** Not a task: its {@code done()} is left alone. */
    public static final class NotATask {
        public void done() {
            toString();
        }
    }

    private static List<String> callsIn(Class<?> type, String descriptor) {
        byte[] woven = new ByteBuddy().redefine(type)
                .visit(FutureTaskDoneWeaver.of(AgentConcurrencyUtilHooks.class)).make().getBytes();
        List<String> calls = new ArrayList<>();
        new ClassReader(woven).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String desc, String signature, String[] exceptions) {
                if (!"done".equals(name) || !descriptor.equals(desc)) {
                    return null;
                }
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitMethodInsn(int opcode, String owner, String called, String desc, boolean isInterface) {
                        calls.add(called);
                    }
                };
            }
        }, 0);
        return calls;
    }

    @Test
    void doneSaysFirstThatTheTaskIsDone() {
        assertEquals(List.of("futureTaskDone", "done"), callsIn(Telling.class, "()V"));
    }

    @Test
    void otherMethodsAndOtherClassesAreLeftAlone() {
        assertEquals(List.of("run"), callsIn(Telling.class, "(I)V"));
        assertEquals(List.of("toString"), callsIn(NotATask.class, "()V"));
    }

    @Test
    void aLibraryWithoutTheHookIsRefused() {
        assertThrows(IllegalStateException.class, () -> FutureTaskDoneWeaver.of(Object.class));
    }
}
