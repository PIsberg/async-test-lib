package se.deversity.asynctest.agent;

import net.bytebuddy.asm.AsmVisitorWrapper;
import net.bytebuddy.jar.asm.ClassWriter;
import net.bytebuddy.jar.asm.Handle;
import net.bytebuddy.jar.asm.Label;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import net.bytebuddy.matcher.ElementMatchers;
import org.jspecify.annotations.Nullable;

/**
 * Tells the library which instance a {@code synchronized (owner.field)} monitor was read from, in
 * the agent's default mode (#1976).
 *
 * <p>{@link FieldAccessWeaver} weaves this monitor entry whenever it runs, which is with
 * {@code fields=true}, {@code collections=true} or {@code arrays=true} (#793). The default mode
 * weaves only accessors, so {@code SynchronizedNonFinalDetector} heard nothing there, and tinylog's
 * {@code RollingFileWriter}, which synchronizes on a writer field it replaces at every rollover,
 * was reported only with {@code fields=true}. This weaves that one shape and nothing else, and the
 * agent applies it only where {@code FieldAccessWeaver} does not run, so no entry is woven twice.
 *
 * <p>javac compiles {@code synchronized (owner.field)} to {@code ALOAD owner; GETFIELD; DUP; ASTORE}
 * before the {@code MONITORENTER}. Where the four come in a row, with no label between and the
 * {@code ASTORE} into another local than the owner's, the entry is preceded by a {@code DUP} of the
 * monitor, an {@code ALOAD} of the owner's local, an {@code LDC} of the field and a call of
 * {@code AgentMonitorHooks.monitorFieldEntered}, which consumes the three: the sequence
 * {@code FieldAccessWeaver} inserts. Nothing between the {@code ALOAD} and the entry wrote that
 * local or could be jumped to, so it still holds the owner. Stack-neutral and branch-free, so
 * frames stay valid and only {@code maxStack} grows. Constructors are not visited, since before
 * the superclass call the owner may be an uninitialised {@code this} no call may take; the field
 * is named by the class the instruction names, not by a superclass that declares it.
 */
final class MonitorFieldWeaver {

    /** Internal name of the class holding the hook. */
    private static final String MONITOR_HOOKS = "se/deversity/asynctest/AgentMonitorHooks";

    /** The weaving, for every declared method of a matched type; {@code maxStack} recomputed. */
    static final AsmVisitorWrapper INSTANCE = new AsmVisitorWrapper.ForDeclaredMethods()
            .writerFlags(ClassWriter.COMPUTE_MAXS)
            .method(ElementMatchers.any(),
                    (type, method, delegate, context, pool, writerFlags, readerFlags) -> new Entries(delegate));

    private MonitorFieldWeaver() {
    }

    /** {@return the field as the hook names it, {@code "Service.lock"}, from its owner's internal name} */
    static String fieldKey(String owner, String name) {
        String simple = owner.substring(owner.lastIndexOf('/') + 1);
        return simple.substring(simple.lastIndexOf('$') + 1) + '.' + name;
    }

    /**
     * Emits the hook call before a matched {@code MONITORENTER}: the monitor, the owner reloaded
     * from {@code ownerLocal} and {@code field}, consumed by a void call, so the entry still finds
     * its monitor (#793).
     */
    static void enteringFieldMonitor(MethodVisitor target, int ownerLocal, String field) {
        target.visitInsn(Opcodes.DUP);
        target.visitVarInsn(Opcodes.ALOAD, ownerLocal);
        target.visitLdcInsn(field);
        target.visitMethodInsn(Opcodes.INVOKESTATIC, MONITOR_HOOKS, "monitorFieldEntered",
                "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/String;)V", false);
    }

    /**
     * Matches the shape one instruction at a time: {@link #step} counts how much of it the
     * instructions just visited are, and every other visit, a label above all, ends a match.
     */
    private static final class Entries extends MethodVisitor {
        private int step;
        private int ownerLocal = -1;
        private @Nullable String field;

        Entries(MethodVisitor delegate) {
            super(Opcodes.ASM9, delegate);
        }

        @Override
        public void visitVarInsn(int opcode, int varIndex) {
            if (opcode == Opcodes.ALOAD) {
                step = 1;
                ownerLocal = varIndex;
            } else {
                step = opcode == Opcodes.ASTORE && step == 3 && varIndex != ownerLocal ? 4 : 0;
            }
            super.visitVarInsn(opcode, varIndex);
        }

        @Override
        public void visitFieldInsn(int opcode, String owner, String name, String descriptor) {
            boolean reference = descriptor.charAt(0) == 'L' || descriptor.charAt(0) == '[';
            step = opcode == Opcodes.GETFIELD && step == 1 && reference ? 2 : 0;
            field = step == 2 ? fieldKey(owner, name) : field;
            super.visitFieldInsn(opcode, owner, name, descriptor);
        }

        @Override
        public void visitInsn(int opcode) {
            if (opcode == Opcodes.MONITORENTER && step == 4 && field != null) {
                enteringFieldMonitor(mv, ownerLocal, field);
            }
            step = opcode == Opcodes.DUP && step == 2 ? 3 : 0;
            super.visitInsn(opcode);
        }

        // Every other visit can sit between two instructions of the shape, so each ends a match.

        @Override
        public void visitLabel(Label label) {
            step = 0;
            super.visitLabel(label);
        }

        @Override
        public void visitFrame(int type, int numLocal, Object @Nullable [] local, int numStack,
                               Object @Nullable [] stack) {
            step = 0;
            super.visitFrame(type, numLocal, local, numStack, stack);
        }

        @Override
        public void visitIntInsn(int opcode, int operand) {
            step = 0;
            super.visitIntInsn(opcode, operand);
        }

        @Override
        public void visitTypeInsn(int opcode, String type) {
            step = 0;
            super.visitTypeInsn(opcode, type);
        }

        @Override
        public void visitMethodInsn(int opcode, String owner, String name, String descriptor,
                                    boolean isInterface) {
            step = 0;
            super.visitMethodInsn(opcode, owner, name, descriptor, isInterface);
        }

        @Override
        public void visitInvokeDynamicInsn(String name, String descriptor, Handle bootstrap,
                                           Object... arguments) {
            step = 0;
            super.visitInvokeDynamicInsn(name, descriptor, bootstrap, arguments);
        }

        @Override
        public void visitJumpInsn(int opcode, Label label) {
            step = 0;
            super.visitJumpInsn(opcode, label);
        }

        @Override
        public void visitLdcInsn(Object value) {
            step = 0;
            super.visitLdcInsn(value);
        }

        @Override
        public void visitIincInsn(int varIndex, int increment) {
            step = 0;
            super.visitIincInsn(varIndex, increment);
        }

        @Override
        public void visitTableSwitchInsn(int min, int max, Label dflt, Label... labels) {
            step = 0;
            super.visitTableSwitchInsn(min, max, dflt, labels);
        }

        @Override
        public void visitLookupSwitchInsn(Label dflt, int[] keys, Label[] labels) {
            step = 0;
            super.visitLookupSwitchInsn(dflt, keys, labels);
        }

        @Override
        public void visitMultiANewArrayInsn(String descriptor, int numDimensions) {
            step = 0;
            super.visitMultiANewArrayInsn(descriptor, numDimensions);
        }
    }
}
