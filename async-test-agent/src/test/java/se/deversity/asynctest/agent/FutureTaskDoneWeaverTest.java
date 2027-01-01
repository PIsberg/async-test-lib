package se.deversity.asynctest.agent;

import net.bytebuddy.ByteBuddy;
import net.bytebuddy.ClassFileVersion;
import net.bytebuddy.description.modifier.Visibility;
import net.bytebuddy.dynamic.DynamicType;
import net.bytebuddy.implementation.MethodCall;
import net.bytebuddy.implementation.SuperMethodCall;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import se.deversity.asynctest.AgentFutureTaskHooks;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinWorkerThread;
import java.util.concurrent.FutureTask;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * {@link FutureTaskDoneWeaver} puts its hook first in a {@code FutureTask} subclass's {@code done()} (#1307), and has hooks
 * perform the calls by which such a class, or a {@code Thread} subclass, makes a task done (#2299), and no others.
 */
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

    /** A task that settles itself, or another. */
    public static class Settling extends FutureTask<Integer> {
        public Settling() {
            super(() -> 1);
        }

        public void done(int value) {
            set(value);
            super.set(value);
        }

        public void done(Throwable thrown) {
            setException(thrown);
            super.setException(thrown);
        }

        public void done(Settling other) {
            other.set(1);
            other.run();
            run();
            super.runAndReset();
            runAndReset();
        }
    }

    /** A thread, which may have been constructed around a task. */
    public static class Working extends Thread {
        public void done(int times) {
            super.run();
            run();
        }
    }

    /** A thread that takes its tasks from a pool. */
    public static class InAPool extends ForkJoinWorkerThread {
        protected InAPool(ForkJoinPool pool) {
            super(pool);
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

        public void done(int value) {
            set(value);
        }

        public void set(Object value) {
            toString();
        }
    }

    private static List<String> callsIn(Class<?> type, String descriptor) {
        return callsIn(new ByteBuddy().redefine(type), descriptor);
    }

    /** {@return a task with a {@code done()} and a {@code done(int)} that runs it, in a class file of {@code version}} */
    private static DynamicType.Builder<?> compiledFor(ClassFileVersion version) throws NoSuchMethodException {
        return new ByteBuddy(version).subclass(Telling.class)
                .defineMethod("done", void.class, Visibility.PUBLIC).intercept(SuperMethodCall.INSTANCE)
                .defineMethod("done", void.class, Visibility.PUBLIC).withParameters(int.class)
                .intercept(MethodCall.invoke(FutureTask.class.getMethod("run")).onSuper());
    }

    private static List<String> callsIn(DynamicType.Builder<?> type, String descriptor) {
        byte[] woven = type.visit(FutureTaskDoneWeaver.of(AgentFutureTaskHooks.class)).make().getBytes();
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
        assertEquals(List.of("toString"), callsIn(NotATask.class, "()V"));
        assertEquals(List.of("valueOf", "set"), callsIn(NotATask.class, "(I)V"));
        assertEquals(List.of("run"), callsIn(InAPool.class, "(I)V"));
    }

    @Test
    void aCallThatMayMakeATaskDoneIsPerformedByAHook() {
        assertEquals(List.of("superTaskRun"), callsIn(Telling.class, "(I)V"));
        assertEquals(List.of("valueOf", "taskSet", "valueOf", "taskSet"), callsIn(Settling.class, "(I)V"));
        assertEquals(List.of("taskSetException", "taskSetException"), callsIn(Settling.class, "(Ljava/lang/Throwable;)V"));
        assertEquals(List.of("superThreadRun", "run"), callsIn(Working.class, "(I)V"));
    }

    /** A task that says why it is cancelled, and asks another. */
    public static class Closing extends FutureTask<Integer> {
        public Closing() {
            super(() -> 1);
        }

        public void done(int times) {
            super.cancel(times > 0);
            cancel(true);
        }
    }

    /** A thread that says why it is interrupted, and interrupts another. */
    public static class Leaving extends Thread {
        public void done(int times) {
            super.interrupt();
            interrupt();
        }
    }

    /** One of a pool, which may do the same. */
    public static class LeavingAPool extends ForkJoinWorkerThread {
        protected LeavingAPool(ForkJoinPool pool) {
            super(pool);
        }

        public void done(int times) {
            super.interrupt();
        }
    }

    /** A task with an {@code interrupt()} of the program's own, which is no thread's. */
    public static class Interruptible extends FutureTask<Integer> {
        public Interruptible() {
            super(() -> 1);
        }

        public void interrupt() {
            cancel(true);
        }
    }

    /** Calls it. */
    public static class InterruptibleToo extends Interruptible {
        public void done(int times) {
            super.interrupt();
        }
    }

    @Test
    void aSuperCallOfAnOwnCancelOrInterruptIsHeard() {
        assertEquals(List.of("interrupt"), callsIn(InterruptibleToo.class, "(I)V"), "no thread");
        assertEquals(List.of("superTaskCancel", "cancel"), callsIn(Closing.class, "(I)V"));
        assertEquals(List.of("superThreadInterrupt", "interrupt", "interrupt"), callsIn(Leaving.class, "(I)V"));
        assertEquals(List.of("superThreadInterrupt", "interrupt"), callsIn(LeavingAPool.class, "(I)V"));
    }

    @Test
    void aCallOnAnotherTaskCountsAndARunOfItselfIsSomebodyElsesRow() {
        assertEquals(List.of("valueOf", "taskSet", "run", "run", "taskRunAndReset", "taskRunAndReset"),
                callsIn(Settling.class, "(L" + Settling.class.getName().replace('.', '/') + ";)V"));
    }

    @Test
    void aClassFileThatCannotHoldAMethodHandleKeepsItsCalls() throws NoSuchMethodException {
        assertEquals(List.of("superTaskRun"), callsIn(compiledFor(ClassFileVersion.JAVA_V7), "(I)V"));
        assertEquals(List.of("run"), callsIn(compiledFor(ClassFileVersion.JAVA_V6), "(I)V"));
        assertEquals(List.of("futureTaskDone", "done"), callsIn(compiledFor(ClassFileVersion.JAVA_V6), "()V"));
    }

    @Test
    void aLibraryWithoutTheHookIsRefused() {
        assertThrows(IllegalStateException.class, () -> FutureTaskDoneWeaver.of(Object.class));
    }
}
