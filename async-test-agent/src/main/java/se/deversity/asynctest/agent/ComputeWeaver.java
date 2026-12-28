package se.deversity.asynctest.agent;

import net.bytebuddy.asm.AsmVisitorWrapper;
import net.bytebuddy.description.field.FieldDescription;
import net.bytebuddy.description.field.FieldList;
import net.bytebuddy.description.method.MethodList;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.implementation.Implementation;
import net.bytebuddy.jar.asm.ClassVisitor;
import net.bytebuddy.jar.asm.ClassWriter;
import net.bytebuddy.jar.asm.Label;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import net.bytebuddy.jar.asm.Type;
import net.bytebuddy.pool.TypePool;

import java.util.Collection;
import java.util.Set;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinTask;
import java.util.concurrent.RecursiveAction;
import java.util.concurrent.RecursiveTask;

/**
 * Brackets the {@code compute()} of each {@code RecursiveTask} and {@code RecursiveAction} a woven class declares, so the
 * thread that runs it works for the run that forked it (#2290), and the {@code exec()} of each other {@code ForkJoinTask} (#2293).
 *
 * <p>A pool, and a thread that joins, run the very object the program forked, so it cannot be wrapped as an executor's task
 * is. The woven {@code fork} leaves its hand-over with the task, and this weaver inserts {@code ALOAD 0; INVOKESTATIC
 * computeStarting(ForkJoinTask)V} at the entry of {@code compute()} and {@code INVOKESTATIC computeEnded()V} before each
 * return. An {@code exec()} says by what it returns whether the task is done, so there it is {@code DUP; INVOKESTATIC
 * execEnded(Z)V} before each.
 *
 * <p>A task may take another's out of a queue and run that itself, which orders it after whoever put it there. The calls that
 * do so are protected, so only a task or a pool makes one: after each, {@code DUP; INVOKESTATIC polled(ForkJoinTask)V}. The
 * {@code drainTasksTo} of a pool is called with a collection that does so before it adds to the program's: {@code DUP2;
 * INVOKESTATIC collecting(Object, Collection)Collection; SWAP; POP} before the call, or for {@code ForkJoinPool}'s own by
 * {@code super} just {@code INVOKESTATIC collecting(Collection)Collection}.
 *
 * <p>It is the one weaver that adds an exception handler. A {@code compute()} that throws fails its task and not its
 * thread, which goes on to run others' tasks and must not do so for this run. The handler covers the whole body, comes
 * last in the table, so the method's own are asked first, and calls {@code computeEnded} before it throws on what it
 * caught. Its frame is written here, with no local and the one {@code Throwable} on the stack, which is right whatever
 * the body has in its locals, so nothing has to be computed or loaded for it.
 *
 * <p>It goes first in the list of weavers: what the others put into the method is then inside its bracket.
 */
final class ComputeWeaver implements AsmVisitorWrapper {

    static final String STARTING = "computeStarting";
    static final String ENDED = "computeEnded";
    static final String EXEC_ENDED = "execEnded";
    static final String STARTING_DESCRIPTOR = "(Ljava/util/concurrent/ForkJoinTask;)V";
    static final String POLLED = "polled";

    /** What takes a task out of a pool's queue: static methods of {@code ForkJoinTask}, and the last is a pool's own too. */
    private static final Set<String> POLLS = Set.of("pollTask", "pollNextLocalTask", "pollSubmission");
    private static final String POLL_DESCRIPTOR = "()Ljava/util/concurrent/ForkJoinTask;";

    /** The method of a pool that takes all it can, into a collection, and the hook that answers the one to call it with. */
    private static final String DRAIN = "drainTasksTo";
    private static final String DRAIN_DESCRIPTOR = "(Ljava/util/Collection;)I";
    private static final String COLLECTING = "collecting";
    private static final String COLLECTING_BY_DESCRIPTOR = "(Ljava/util/Collection;Ljava/lang/Class;)Ljava/util/Collection;";
    private static final String COLLECTING_OF_POOL_DESCRIPTOR = "(Ljava/lang/Object;Ljava/util/Collection;)Ljava/util/Collection;";

    private static final Object[] NOTHING = {};
    private static final Object[] ONE_THROWABLE = {"java/lang/Throwable"};

    private final String hookOwner;

    private ComputeWeaver(String hookOwner) {
        this.hookOwner = hookOwner;
    }

    /**
     * {@return the weaver, calling the hooks on {@code hooks}}
     *
     * @param hooks the class holding the hooks, resolved in the weaving class loader; one missing either is a version
     *              skew between agent and library, refused here rather than woven into a call that fails in user code
     */
    static ComputeWeaver of(Class<?> hooks) {
        try {
            hooks.getMethod(STARTING, ForkJoinTask.class);
            hooks.getMethod(ENDED);
            hooks.getMethod(EXEC_ENDED, boolean.class);
            hooks.getMethod(POLLED, ForkJoinTask.class);
            hooks.getMethod(COLLECTING, Collection.class, Class.class);
            hooks.getMethod(COLLECTING, Object.class, Collection.class);
            return new ComputeWeaver(Type.getInternalName(hooks));
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException("no compute hooks on " + hooks.getName()
                    + "; agent and library versions disagree", e);
        }
    }

    /** {@return whether {@code type} is a task whose {@code compute()} the JDK calls; one that cannot be resolved is not} */
    static boolean isRecursive(TypeDescription type) {
        return isOneOf(type, RecursiveTask.class, RecursiveAction.class);
    }

    /** {@return whether {@code type} is a task or a pool, the only classes that may call what takes a task out of a queue} */
    static boolean mayPoll(TypeDescription type) {
        return isOneOf(type, ForkJoinTask.class, ForkJoinPool.class);
    }

    private static boolean isOneOf(TypeDescription type, Class<?> one, Class<?> other) {
        try {
            return !type.isInterface() && (type.isAssignableTo(one) || type.isAssignableTo(other));
        } catch (RuntimeException | LinkageError unresolvable) { // NOPMD - an unresolvable type is left alone
            return false;
        }
    }

    @Override
    public int mergeWriter(int flags) {
        return flags | ClassWriter.COMPUTE_MAXS;
    }

    @Override
    public int mergeReader(int flags) {
        return flags;
    }

    @Override
    public ClassVisitor wrap(TypeDescription instrumentedType,
                             ClassVisitor classVisitor,
                             Implementation.Context implementationContext,
                             TypePool typePool,
                             FieldList<FieldDescription.InDefinedShape> fields,
                             MethodList<?> methods,
                             int writerFlags,
                             int readerFlags) {
        if (!mayPoll(instrumentedType)) {
            return classVisitor;
        }
        boolean recursive = isRecursive(instrumentedType);
        boolean task = isOneOf(instrumentedType, ForkJoinTask.class, ForkJoinTask.class);
        return new ClassVisitor(Opcodes.ASM9, classVisitor) {
            private boolean hasFrames;
            private boolean loadsClasses;

            @Override
            public void visit(int version, int access, String name, String signature, String superName, String[] interfaces) {
                hasFrames = (version & 0xFFFF) >= Opcodes.V1_6;
                loadsClasses = (version & 0xFFFF) >= Opcodes.V1_5;
                super.visit(version, access, name, signature, superName, interfaces);
            }

            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                                             String signature, String[] exceptions) {
                MethodVisitor polls = new Polls(super.visitMethod(access, name, descriptor, signature, exceptions), hookOwner,
                        loadsClasses);
                if ((access & (Opcodes.ACC_STATIC | Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE | Opcodes.ACC_BRIDGE)) != 0) {
                    return polls;
                }
                boolean exec = task && "exec".equals(name) && "()Z".equals(descriptor);
                return exec || (recursive && "compute".equals(name) && descriptor.startsWith("()"))
                        ? new Bracket(polls, hookOwner, hasFrames, exec) : polls;
            }
        };
    }

    /** Tells the library of each task the method takes out of a queue. */
    private static final class Polls extends MethodVisitor {

        private final String hookOwner;
        private final boolean loadsClasses;
        private int deeper;

        /** @param loadsClasses whether the class file is of a version that has constants for classes */
        Polls(MethodVisitor delegate, String hookOwner, boolean loadsClasses) {
            super(Opcodes.ASM9, delegate);
            this.hookOwner = hookOwner;
            this.loadsClasses = loadsClasses;
        }

        @Override
        public void visitMethodInsn(int opcode, String owner, String name, String descriptor, boolean isInterface) {
            if (DRAIN.equals(name) && DRAIN_DESCRIPTOR.equals(descriptor)) {
                if (opcode == Opcodes.INVOKEVIRTUAL) {
                    deeper = 2;
                    super.visitInsn(Opcodes.DUP2);
                    super.visitMethodInsn(Opcodes.INVOKESTATIC, hookOwner, COLLECTING, COLLECTING_OF_POOL_DESCRIPTOR, false);
                    super.visitInsn(Opcodes.SWAP);
                    super.visitInsn(Opcodes.POP);
                } else if (opcode == Opcodes.INVOKESPECIAL && loadsClasses) {
                    deeper = Math.max(deeper, 1);
                    super.visitLdcInsn(Type.getObjectType(owner));
                    super.visitMethodInsn(Opcodes.INVOKESTATIC, hookOwner, COLLECTING, COLLECTING_BY_DESCRIPTOR, false);
                }
            }
            super.visitMethodInsn(opcode, owner, name, descriptor, isInterface);
            if (POLLS.contains(name) && POLL_DESCRIPTOR.equals(descriptor)) {
                deeper = Math.max(deeper, 1);
                super.visitInsn(Opcodes.DUP);
                super.visitMethodInsn(Opcodes.INVOKESTATIC, hookOwner, POLLED, STARTING_DESCRIPTOR, false);
            }
        }

        @Override
        public void visitMaxs(int maxStack, int maxLocals) {
            super.visitMaxs(maxStack + deeper, maxLocals);
        }
    }

    /** Puts the hooks around one {@code compute()} or {@code exec()}. */
    private static final class Bracket extends MethodVisitor {

        private final String hookOwner;
        private final boolean hasFrames;
        private final boolean saysWhetherDone;
        private final Label start = new Label();
        private boolean expanded;

        /** @param saysWhetherDone whether it is an {@code exec()}, which returns that */
        Bracket(MethodVisitor delegate, String hookOwner, boolean hasFrames, boolean saysWhetherDone) {
            super(Opcodes.ASM9, delegate);
            this.hookOwner = hookOwner;
            this.hasFrames = hasFrames;
            this.saysWhetherDone = saysWhetherDone;
        }

        @Override
        public void visitCode() {
            super.visitCode();
            super.visitVarInsn(Opcodes.ALOAD, 0);
            super.visitMethodInsn(Opcodes.INVOKESTATIC, hookOwner, STARTING, STARTING_DESCRIPTOR, false);
            super.visitLabel(start);
        }

        @Override
        public void visitFrame(int type, int numLocal, Object[] local, int numStack, Object[] stack) {
            expanded |= type == Opcodes.F_NEW;
            super.visitFrame(type, numLocal, local, numStack, stack);
        }

        @Override
        public void visitInsn(int opcode) {
            if (opcode == Opcodes.IRETURN && saysWhetherDone) {
                super.visitInsn(Opcodes.DUP);
                super.visitMethodInsn(Opcodes.INVOKESTATIC, hookOwner, EXEC_ENDED, "(Z)V", false);
            } else if (opcode >= Opcodes.IRETURN && opcode <= Opcodes.RETURN) {
                ended();
            }
            super.visitInsn(opcode);
        }

        @Override
        public void visitMaxs(int maxStack, int maxLocals) {
            Label caught = new Label();
            super.visitTryCatchBlock(start, caught, caught, null);
            super.visitLabel(caught);
            if (hasFrames) {
                super.visitFrame(expanded ? Opcodes.F_NEW : Opcodes.F_FULL, 0, NOTHING, 1, ONE_THROWABLE);
            }
            ended();
            super.visitInsn(Opcodes.ATHROW);
            // An empty body has none, and the handler starts with one; an exec() has its answer there twice.
            super.visitMaxs(Math.max(maxStack, 1) + (saysWhetherDone ? 1 : 0), maxLocals);
        }

        private void ended() {
            super.visitMethodInsn(Opcodes.INVOKESTATIC, hookOwner, ENDED, "()V", false);
        }
    }
}
