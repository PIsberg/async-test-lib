package se.deversity.asynctest.agent;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Finds the field reads that only wait: those in a loop that does nothing but look, such as
 * {@code while (serving != ticket) Thread.onSpinWait();} (#2292).
 *
 * <p>What such a read finds decides one thing, whether the loop goes round again, and the read of the next round takes
 * its place. So no store is built on a read that found an old value, and the write that ended the wait is no change
 * between a check and its use. A write that lands after the last of the reads and before the thread's own store is one,
 * and that store and the write are unordered then.
 *
 * <p>A loop is the instructions from the target of a jump back to the jump. It only looks when none of them stores into a
 * field or an array, takes or lets go of a monitor, or calls anything but what a wait is made of: {@link #isPartOfAWait}. A
 * call into the program may act on what the loop found, and a read in a method the loop calls is not found here. Both
 * leave the read as it was, which can report an access and never hide one.
 */
final class WaitingReadAnalysis {

    /** Calls that let time pass, look at the clock, or ask or restore the caller's own interrupt. */
    private static final Set<String> WAITING_CALLS = Set.of(
            "java/lang/Thread.onSpinWait", "java/lang/Thread.yield", "java/lang/Thread.sleep",
            "java/lang/Thread.currentThread", "java/lang/Thread.interrupted", "java/lang/Thread.isInterrupted",
            "java/lang/Thread.interrupt",
            "java/lang/System.nanoTime", "java/lang/System.currentTimeMillis",
            "java/util/concurrent/TimeUnit.sleep",
            "java/util/concurrent/locks/LockSupport.park", "java/util/concurrent/locks/LockSupport.parkNanos",
            "java/util/concurrent/locks/LockSupport.parkUntil");

    private WaitingReadAnalysis() { }

    /**
     * {@return by method name and descriptor, the reads that only wait, each by its place among the method's field reads}
     *
     * @param classBytes the class file's bytes, as they are about to be woven
     */
    static Map<String, BitSet> readsByMethod(byte[] classBytes) {
        Map<String, BitSet> waiting = new HashMap<>();
        new ClassReader(classBytes).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
                                             String[] exceptions) {
                return new LoopingMethod(access, name, descriptor, waiting);
            }
        }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return waiting;
    }

    /** {@return whether the instruction reads a field: what the ordinals count} */
    static boolean isFieldRead(int opcode) {
        return opcode == Opcodes.GETFIELD || opcode == Opcodes.GETSTATIC;
    }

    /** Collects a method's instructions, and looks at them only when it reads a field and jumps back. */
    private static final class LoopingMethod extends MethodNode {

        private final Map<String, BitSet> waiting;
        private final Set<Label> passed = new HashSet<>();
        private boolean readsAField;
        private boolean jumpsBack;

        LoopingMethod(int access, String name, String descriptor, Map<String, BitSet> waiting) {
            super(Opcodes.ASM9, access, name, descriptor, null, null);
            this.waiting = waiting;
        }

        @Override
        public void visitLabel(Label label) {
            passed.add(label);
            super.visitLabel(label);
        }

        @Override
        public void visitFieldInsn(int opcode, String owner, String name, String descriptor) {
            readsAField |= isFieldRead(opcode);
            super.visitFieldInsn(opcode, owner, name, descriptor);
        }

        @Override
        public void visitJumpInsn(int opcode, Label label) {
            jumpsBack |= passed.contains(label);
            super.visitJumpInsn(opcode, label);
        }

        @Override
        public void visitEnd() {
            super.visitEnd();
            if (!readsAField || !jumpsBack) {
                return;
            }
            BitSet reads = new BitSet();
            for (int at = 0; at < instructions.size(); at++) {
                if (instructions.get(at) instanceof JumpInsnNode jump && instructions.indexOf(jump.label) < at) {
                    addReadsOfTheLoop(instructions.indexOf(jump.label), at, reads);
                }
            }
            if (!reads.isEmpty()) {
                waiting.put(name + desc, reads);
            }
        }

        /** Adds the reads of the loop between its {@code start} and the jump {@code back} there, if it only looks. */
        private void addReadsOfTheLoop(int start, int back, BitSet reads) {
            for (int at = start; at < back; at++) {
                if (!isPartOfAWait(instructions.get(at))) {
                    return;
                }
            }
            int ordinal = 0;
            for (int at = 0; at < back; at++) {
                if (isFieldRead(instructions.get(at).getOpcode())) {
                    if (at >= start) {
                        reads.set(ordinal);
                    }
                    ordinal++;
                }
            }
        }
    }

    /** {@return whether a loop that only looks may hold the instruction} */
    private static boolean isPartOfAWait(AbstractInsnNode insn) {
        int opcode = insn.getOpcode();
        if (insn instanceof MethodInsnNode call) {
            return WAITING_CALLS.contains(call.owner + '.' + call.name) || isJdkException(call);
        }
        return switch (opcode) {
            case Opcodes.PUTFIELD, Opcodes.PUTSTATIC, Opcodes.IASTORE, Opcodes.LASTORE, Opcodes.FASTORE, Opcodes.DASTORE,
                 Opcodes.AASTORE, Opcodes.BASTORE, Opcodes.CASTORE, Opcodes.SASTORE, Opcodes.MONITORENTER,
                 Opcodes.MONITOREXIT, Opcodes.INVOKEDYNAMIC -> false;
            default -> true;
        };
    }

    /** {@return whether the call makes an exception of the JDK's, with which a wait gives up} */
    private static boolean isJdkException(MethodInsnNode call) {
        return "<init>".equals(call.name) && call.owner.startsWith("java/")
                && (call.owner.endsWith("Exception") || call.owner.endsWith("Error"));
    }
}
