package se.deversity.asynctest.agent;

import org.jspecify.annotations.Nullable;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;

import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Finds the field reads whose answer another thread's store cannot spoil (#2292): those that only wait and those that only
 * ask whether a thread is the caller.
 *
 * <p>A read waits in a loop that does nothing but look, such as {@code while (serving != ticket) Thread.onSpinWait();}.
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
 *
 * <p>The other kind is {@code if (owner == Thread.currentThread())}, the question a reentrant lock asks about its owner. The
 * answer is right whatever another thread stores there meanwhile, unless it stores the caller, which the library sees when
 * the store runs. The thread read must go straight into the comparison, and what it is compared with must be the call or a
 * local that is given nothing but its answer.
 */
final class WaitingReadAnalysis {

    private static final String THREAD = "Ljava/lang/Thread;";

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
     * The marked reads of one method, each by its place among the method's field reads.
     *
     * @param waiting    those that only wait, whatever the field; the mark is for a volatile one
     * @param ofItself   those that only ask whether a field names the current thread
     */
    record Reads(BitSet waiting, BitSet ofItself) {
        Reads() {
            this(new BitSet(), new BitSet());
        }
    }

    /**
     * {@return by method name and descriptor, the reads that only wait or only ask for the caller; no entry where there is none}
     *
     * @param classBytes the class file's bytes, as they are about to be woven
     */
    static Map<String, Reads> readsByMethod(byte[] classBytes) {
        Map<String, Reads> marked = new HashMap<>();
        new ClassReader(classBytes).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
                                             String[] exceptions) {
                return new LookingMethod(access, name, descriptor, marked);
            }
        }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return marked;
    }

    /** {@return whether the instruction reads a field: what the ordinals count} */
    static boolean isFieldRead(int opcode) {
        return opcode == Opcodes.GETFIELD || opcode == Opcodes.GETSTATIC;
    }

    /** Collects a method's instructions, and looks at them only when it reads a field and jumps back or compares references. */
    private static final class LookingMethod extends MethodNode {

        private final Map<String, Reads> marked;
        private final Set<Label> passed = new HashSet<>();
        private boolean readsAField;
        private boolean readsAThread;
        private boolean jumpsBack;
        private boolean comparesReferences;

        LookingMethod(int access, String name, String descriptor, Map<String, Reads> marked) {
            super(Opcodes.ASM9, access, name, descriptor, null, null);
            this.marked = marked;
        }

        @Override
        public void visitLabel(Label label) {
            passed.add(label);
            super.visitLabel(label);
        }

        @Override
        public void visitFieldInsn(int opcode, String owner, String name, String descriptor) {
            readsAField |= isFieldRead(opcode);
            readsAThread |= isFieldRead(opcode) && THREAD.equals(descriptor);
            super.visitFieldInsn(opcode, owner, name, descriptor);
        }

        @Override
        public void visitJumpInsn(int opcode, Label label) {
            jumpsBack |= passed.contains(label);
            comparesReferences |= isReferenceComparison(opcode);
            super.visitJumpInsn(opcode, label);
        }

        @Override
        public void visitEnd() {
            super.visitEnd();
            if (!(readsAField && jumpsBack) && !(readsAThread && comparesReferences)) {
                return;
            }
            Reads reads = new Reads();
            for (int at = 0; at < instructions.size(); at++) {
                if (!(instructions.get(at) instanceof JumpInsnNode jump)) {
                    continue;
                }
                if (instructions.indexOf(jump.label) < at) {
                    addReadsOfTheLoop(instructions.indexOf(jump.label), at, reads.waiting);
                }
                if (isReferenceComparison(jump.getOpcode())) {
                    AbstractInsnNode read = threadComparedWithTheCaller(jump);
                    if (read != null) {
                        reads.ofItself.set(ordinalOf(read));
                    }
                }
            }
            if (!reads.waiting.isEmpty() || !reads.ofItself.isEmpty()) {
                marked.put(name + desc, reads);
            }
        }

        private int ordinalOf(AbstractInsnNode read) {
            int ordinal = 0;
            for (AbstractInsnNode insn = read.getPrevious(); insn != null; insn = insn.getPrevious()) {
                if (isFieldRead(insn.getOpcode())) {
                    ordinal++;
                }
            }
            return ordinal;
        }

        /**
         * {@return the read of a thread field that {@code comparison} compares with the current thread, else {@code null}}
         *
         * <p>Goes back over the instructions that push the two operands. Whatever else is found there, a label included, at
         * which another way in could bring another operand, makes it no such question.
         */
        private @Nullable AbstractInsnNode threadComparedWithTheCaller(AbstractInsnNode comparison) {
            AbstractInsnNode second = comparison.getPrevious();
            if (second == null) {
                return null;
            }
            if (isTheCaller(second)) {
                return isThreadRead(second.getPrevious()) ? second.getPrevious() : null;
            }
            if (!isThreadRead(second)) {
                return null;
            }
            AbstractInsnNode pushed = second;
            while (pushed != null && pushed.getOpcode() == Opcodes.GETFIELD) {
                pushed = pushed.getPrevious(); // to where the object comes from that the field is read of
            }
            if (pushed == null || (pushed.getOpcode() != Opcodes.ALOAD && pushed.getOpcode() != Opcodes.GETSTATIC)) {
                return null;
            }
            return isTheCaller(pushed.getPrevious()) ? second : null;
        }

        /** {@return whether the instruction pushes the current thread: the call, or a local that never holds anything else} */
        private boolean isTheCaller(@Nullable AbstractInsnNode insn) {
            if (isCurrentThreadCall(insn)) {
                return true;
            }
            if (!(insn instanceof VarInsnNode load) || load.getOpcode() != Opcodes.ALOAD) {
                return false;
            }
            boolean given = false;
            for (AbstractInsnNode at : instructions) {
                if (at instanceof VarInsnNode store && store.var == load.var && store.getOpcode() == Opcodes.ASTORE) {
                    if (!isCurrentThreadCall(store.getPrevious())) {
                        return false;
                    }
                    given = true;
                }
            }
            // A parameter starts with what the calling method passed.
            int parameters = (Type.getArgumentsAndReturnSizes(desc) >> 2) - ((access & Opcodes.ACC_STATIC) != 0 ? 1 : 0);
            return given && load.var >= parameters;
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

    private static boolean isReferenceComparison(int opcode) {
        return opcode == Opcodes.IF_ACMPEQ || opcode == Opcodes.IF_ACMPNE;
    }

    private static boolean isThreadRead(@Nullable AbstractInsnNode insn) {
        return insn instanceof FieldInsnNode field && isFieldRead(field.getOpcode()) && THREAD.equals(field.desc);
    }

    private static boolean isCurrentThreadCall(@Nullable AbstractInsnNode insn) {
        return insn instanceof MethodInsnNode call && "java/lang/Thread".equals(call.owner) && "currentThread".equals(call.name);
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
