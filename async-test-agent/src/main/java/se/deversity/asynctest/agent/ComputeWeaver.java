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
import org.jspecify.annotations.Nullable;

import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountedCompleter;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinTask;
import java.util.concurrent.RecursiveAction;
import java.util.concurrent.RecursiveTask;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import se.deversity.asynctest.agent.CollectionAccessWeaver.Entry;

/**
 * Brackets the {@code compute()} of each {@code RecursiveTask} and {@code RecursiveAction} a woven class declares, so the
 * thread that runs it works for the run that forked it (#2290), and that of each {@code CountedCompleter} and the
 * {@code exec()} of each other {@code ForkJoinTask} (#2293).
 *
 * <p>A pool, and a thread that joins, run the very object the program forked, so it cannot be wrapped as an executor's task
 * is. The woven {@code fork} leaves its hand-over with the task, and this weaver inserts {@code ALOAD 0; INVOKESTATIC
 * computeStarting(ForkJoinTask)V} at the entry of {@code compute()} and {@code INVOKESTATIC computeEnded()V} before each
 * return. An {@code exec()} says by what it returns whether the task is done, so there it is {@code DUP; INVOKESTATIC
 * execEnded(Z)V} before each. The {@code compute()} of a {@code CountedCompleter} leaves the task to be completed by whoever
 * finds nothing pending, so {@code INVOKESTATIC partEnded()V} stands there.
 *
 * <p>What the JDK calls right before it makes a task done is bracketed the same way: {@code ALOAD 0; INVOKESTATIC
 * completionStarting(CountedCompleter)V} at the entry of an {@code onCompletion(CountedCompleter)}, {@code resultStarting
 * (ForkJoinTask)V} at that of a {@code setRawResult}, and {@code settled()V} at the end of either. A {@code getRawResult},
 * which a {@code join} calls before it returns, has {@code ALOAD 0; INVOKESTATIC resultAsked(ForkJoinTask)V} at its entry.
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
    static final String PART_ENDED = "partEnded";
    static final String COMPLETION_STARTING = "completionStarting";
    static final String RESULT_STARTING = "resultStarting";
    static final String SETTLED = "settled";
    static final String RESULT_ASKED = "resultAsked";
    static final String POLLED = "polled";

    /** The descriptor of a {@code CountedCompleter}'s {@code onCompletion}, and of the hook at its entry. */
    private static final String COMPLETION_DESCRIPTOR = "(Ljava/util/concurrent/CountedCompleter;)V";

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

    /**
     * The fork/join table (#2290), whose calls {@link CollectionAccessWeaver} replaces: what hands a {@code ForkJoinTask} over, what
     * counts a {@code CountedCompleter} down (#2293), and what finds one done.
     *
     * <p>The task cannot be wrapped as an executor's is, so the hand-over is left with it and this class brackets
     * the {@code compute()} or {@code exec()} that takes it. An adapted task has neither in a class of the program, so what
     * it runs is wrapped where it is made (#2293). {@code get}, {@code isDone} and {@code cancel} are the {@code Future} rows of the
     * coordination table. javac names the program's own class as the owner of most of these calls, the static
     * {@code invokeAll} included.
     */
    static final List<Entry> CALLS = List.of(
            Entry.call(ForkJoinTask.class, "fork", "fork"),
            Entry.call(ForkJoinTask.class, "join", "join"),
            Entry.call(ForkJoinTask.class, "quietlyJoin", "quietlyJoin"),
            Entry.call(ForkJoinTask.class, "quietlyJoin", "quietlyJoin", long.class, TimeUnit.class),
            Entry.call(ForkJoinTask.class, "quietlyJoinUninterruptibly", "quietlyJoinUninterruptibly",
                    long.class, TimeUnit.class),
            Entry.call(ForkJoinTask.class, "invoke", "invoke"),
            Entry.call(ForkJoinTask.class, "quietlyInvoke", "quietlyInvoke"),
            Entry.staticCall(ForkJoinTask.class, "invokeAll", "invokeAll", ForkJoinTask.class, ForkJoinTask.class),
            Entry.staticCall(ForkJoinTask.class, "invokeAll", "invokeAll", ForkJoinTask[].class),
            Entry.staticCall(ForkJoinTask.class, "invokeAll", "invokeAll", Collection.class),
            Entry.call(ForkJoinTask.class, "isCompletedNormally", "isCompletedNormally"),
            Entry.call(ForkJoinTask.class, "isCompletedAbnormally", "isCompletedAbnormally"),
            Entry.call(ForkJoinTask.class, "getException", "getException"),
            Entry.call(ForkJoinTask.class, "complete", "complete", Object.class),
            Entry.call(ForkJoinTask.class, "completeExceptionally", "completeExceptionally", Throwable.class),
            Entry.call(ForkJoinTask.class, "quietlyComplete", "quietlyComplete"),
            Entry.staticCall(ForkJoinTask.class, "helpQuiesce", "helpQuiesce"),
            Entry.call(CountedCompleter.class, "tryComplete", "tryComplete"),
            Entry.call(CountedCompleter.class, "propagateCompletion", "propagateCompletion"),
            Entry.call(CountedCompleter.class, "firstComplete", "firstComplete"),
            Entry.call(CountedCompleter.class, "nextComplete", "nextComplete"),
            Entry.call(CountedCompleter.class, "quietlyCompleteRoot", "quietlyCompleteRoot"),
            Entry.call(CountedCompleter.class, "getPendingCount", "getPendingCount"),
            Entry.call(CountedCompleter.class, "decrementPendingCountUnlessZero", "decrementPendingCountUnlessZero"),
            Entry.call(CountedCompleter.class, "addToPendingCount", "addToPendingCount", int.class),
            Entry.call(CountedCompleter.class, "compareAndSetPendingCount", "compareAndSetPendingCount", int.class, int.class),
            Entry.call(CountedCompleter.class, "helpComplete", "helpComplete", int.class),
            Entry.staticCall(ForkJoinTask.class, "adapt", "adapt", Runnable.class),
            Entry.staticCall(ForkJoinTask.class, "adapt", "adapt", Runnable.class, Object.class),
            Entry.staticCall(ForkJoinTask.class, "adapt", "adapt", Callable.class),
            Entry.staticCall(ForkJoinTask.class, "adaptInterruptible", "adaptInterruptible", Callable.class),
            // JDK 22 and later. Matched by descriptor, so on an older one no call site has it.
            Entry.staticCall(ForkJoinTask.class, "adaptInterruptible", "adaptInterruptible", Runnable.class),
            Entry.staticCall(ForkJoinTask.class, "adaptInterruptible", "adaptInterruptible", Runnable.class, Object.class),
            Entry.call(ForkJoinPool.class, "awaitQuiescence", "awaitQuiescence", long.class, TimeUnit.class),
            Entry.call(ForkJoinPool.class, "isQuiescent", "isQuiescent"),
            Entry.call(ForkJoinPool.class, "invoke", "poolInvoke", ForkJoinTask.class),
            Entry.call(ForkJoinPool.class, "submit", "poolSubmit", ForkJoinTask.class),
            Entry.call(ForkJoinPool.class, "lazySubmit", "poolLazySubmit", ForkJoinTask.class),
            Entry.call(ForkJoinPool.class, "externalSubmit", "poolExternalSubmit", ForkJoinTask.class),
            Entry.call(ForkJoinPool.class, "execute", "poolExecute", ForkJoinTask.class));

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
            hooks.getMethod(PART_ENDED);
            hooks.getMethod(COMPLETION_STARTING, CountedCompleter.class);
            hooks.getMethod(RESULT_STARTING, ForkJoinTask.class);
            hooks.getMethod(SETTLED);
            hooks.getMethod(RESULT_ASKED, ForkJoinTask.class);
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
        boolean completer = isOneOf(instrumentedType, CountedCompleter.class, CountedCompleter.class);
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
                if (task && "getRawResult".equals(name) && descriptor.startsWith("()")) {
                    return new Asked(polls, hookOwner);
                }
                Around around = around(name, descriptor);
                return around == null ? polls : new Bracket(polls, hookOwner, hasFrames, around);
            }

            private @Nullable Around around(String name, String descriptor) {
                return switch (name) {
                    case "exec" -> task && "()Z".equals(descriptor) ? Around.EXEC : null;
                    case "compute" -> recursive && descriptor.startsWith("()") ? Around.COMPUTE
                            : completer && "()V".equals(descriptor) ? Around.PART : null;
                    case "onCompletion" -> completer && COMPLETION_DESCRIPTOR.equals(descriptor) ? Around.COMPLETION : null;
                    case "setRawResult" -> task && ONE_REFERENCE.matcher(descriptor).matches() ? Around.RESULT : null;
                    default -> null;
                };
            }
        };
    }

    /** The descriptor of a method that takes one object and returns nothing, as {@code setRawResult} does whatever the result is. */
    private static final Pattern ONE_REFERENCE = Pattern.compile("\\((L[^;]+;|\\[+(L[^;]+;|[A-Z]))\\)V");

    /** What is put around a method: the hook at its entry, given the task, and the ones where it returns and where it throws. */
    private enum Around {
        COMPUTE(STARTING, STARTING_DESCRIPTOR, ENDED, ENDED),
        /** An {@code exec()}, whose hook at a return is given the answer. */
        EXEC(STARTING, STARTING_DESCRIPTOR, EXEC_ENDED, ENDED),
        /** The {@code compute()} of a {@code CountedCompleter}. */
        PART(STARTING, STARTING_DESCRIPTOR, PART_ENDED, ENDED),
        COMPLETION(COMPLETION_STARTING, COMPLETION_DESCRIPTOR, SETTLED, SETTLED),
        RESULT(RESULT_STARTING, STARTING_DESCRIPTOR, SETTLED, SETTLED);

        private final String starting;
        private final String startingDescriptor;
        private final String returned;
        private final String thrown;

        Around(String starting, String startingDescriptor, String returned, String thrown) {
            this.starting = starting;
            this.startingDescriptor = startingDescriptor;
            this.returned = returned;
            this.thrown = thrown;
        }
    }

    /** Tells the library that a task is asked for its result, before it reads that from where it keeps it. */
    private static final class Asked extends MethodVisitor {

        private final String hookOwner;

        Asked(MethodVisitor delegate, String hookOwner) {
            super(Opcodes.ASM9, delegate);
            this.hookOwner = hookOwner;
        }

        @Override
        public void visitCode() {
            super.visitCode();
            super.visitVarInsn(Opcodes.ALOAD, 0);
            super.visitMethodInsn(Opcodes.INVOKESTATIC, hookOwner, RESULT_ASKED, STARTING_DESCRIPTOR, false);
        }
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

    /** Puts the hooks around one method. */
    private static final class Bracket extends MethodVisitor {

        private final String hookOwner;
        private final boolean hasFrames;
        private final Around around;
        private final Label start = new Label();
        private boolean expanded;

        Bracket(MethodVisitor delegate, String hookOwner, boolean hasFrames, Around around) {
            super(Opcodes.ASM9, delegate);
            this.hookOwner = hookOwner;
            this.hasFrames = hasFrames;
            this.around = around;
        }

        @Override
        public void visitCode() {
            super.visitCode();
            super.visitVarInsn(Opcodes.ALOAD, 0);
            super.visitMethodInsn(Opcodes.INVOKESTATIC, hookOwner, around.starting, around.startingDescriptor, false);
            super.visitLabel(start);
        }

        @Override
        public void visitFrame(int type, int numLocal, Object[] local, int numStack, Object[] stack) {
            expanded |= type == Opcodes.F_NEW;
            super.visitFrame(type, numLocal, local, numStack, stack);
        }

        @Override
        public void visitInsn(int opcode) {
            if (opcode == Opcodes.IRETURN && around == Around.EXEC) {
                super.visitInsn(Opcodes.DUP);
                super.visitMethodInsn(Opcodes.INVOKESTATIC, hookOwner, around.returned, "(Z)V", false);
            } else if (opcode >= Opcodes.IRETURN && opcode <= Opcodes.RETURN) {
                super.visitMethodInsn(Opcodes.INVOKESTATIC, hookOwner, around.returned, "()V", false);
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
            super.visitMethodInsn(Opcodes.INVOKESTATIC, hookOwner, around.thrown, "()V", false);
            super.visitInsn(Opcodes.ATHROW);
            // An empty body has none, and the handler starts with one; an exec() has its answer there twice.
            super.visitMaxs(Math.max(maxStack, 1) + (around == Around.EXEC ? 1 : 0), maxLocals);
        }
    }
}
