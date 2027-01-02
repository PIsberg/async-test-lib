package se.deversity.asynctest.agent;

import net.bytebuddy.asm.AsmVisitorWrapper;
import net.bytebuddy.description.field.FieldDescription;
import net.bytebuddy.description.field.FieldList;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.method.MethodList;
import net.bytebuddy.description.type.TypeDefinition;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.implementation.Implementation;
import net.bytebuddy.jar.asm.ClassVisitor;
import net.bytebuddy.jar.asm.ClassWriter;
import net.bytebuddy.jar.asm.Handle;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import net.bytebuddy.jar.asm.Type;
import net.bytebuddy.pool.TypePool;
import org.jspecify.annotations.Nullable;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.LinkedTransferQueue;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;

/**
 * Hands a {@code ThreadPoolExecutor} subclass's {@code beforeExecute} and {@code afterExecute}, and
 * a {@code RejectedExecutionHandler}'s {@code rejectedExecution}, the task the caller gave rather
 * than the wrapper a woven {@code execute} queues around it (#1173).
 *
 * <p>A woven {@code execute} wraps a task for a {@code ThreadPoolExecutor} inside a run, so the task
 * starts ordered after the call and its thread is attributed to the run. A pool whose own methods
 * are handed the task would see the wrapper, so the library leaves such a pool's tasks alone. At the
 * entry of each of these three methods, in a woven class, this weaver inserts
 * {@code ALOAD task; INVOKESTATIC poolTask(Runnable)Runnable; ASTORE task}: the hook returns the
 * task the wrapper holds, or its argument unchanged, and the method then runs as written. The
 * parameter keeps its type, so frames stay valid and only maxStack grows. A handler then also says which pool it is, by
 * {@code ALOAD pool; INVOKESTATIC refusing(ThreadPoolExecutor)}: if that is shut down, the handler was called for it (#2290).
 *
 * <p>The weaver also reports each class it rewrites to the library ({@code poolTaskOverrideWoven}),
 * which only then counts these overrides as seeing no wrapper. A class outside {@code includes=},
 * or one whose report fails, is never reported, and its pool stays unwrapped: the direction that
 * cannot report correct code. The {@code decorateTask} of a {@code ScheduledThreadPoolExecutor} subclass, which is asked for
 * the future of each task, gets the same entry, and a report of its own ({@code decorateTaskWoven}, #2294).
 *
 * <p>A handler written as a lambda or a method reference has a hidden class no agent sees (#1238), so
 * it is followed from the class that makes it. Every method there whose last two parameters are the
 * task and the pool gets the same entry, after whatever the lambda captures. Where an
 * {@code INVOKEDYNAMIC} makes a {@code RejectedExecutionHandler} out of such a method, a {@code DUP}
 * and a call of {@code rejectionHandlerMade(Object)} tell the library about that handler. Only a
 * method of the same class that nothing can override counts, since only then is the body that runs
 * the one rewritten here; a reference to another class's method is left alone.
 *
 * <p>A subclass with an {@code execute}, {@code remove}, {@code shutdown}, {@code shutdownNow} or {@code close} of its own is
 * handed the caller's task and passes it on with a super call (#1238), or shuts the pool down with one (#2290), and any of its
 * methods may ask how the pool stands with one ({@code isShutdown}, {@code isTerminating}, {@code isTerminated}, #2294). Each such
 * {@code INVOKESPECIAL} becomes an {@code LDC} of the super method as a method handle and an {@code INVOKESTATIC} of the hook that
 * performs it, named {@code super} and the method ({@code superExecute}, {@code superIsShutdown}): the hook takes what
 * the call took plus the handle and returns what it returned, so nothing around it changes. Before each {@code RETURN} of a
 * {@code terminated()} of its own go an {@code ALOAD 0} and an {@code INVOKESTATIC} of {@code poolTerminating(ThreadPoolExecutor)},
 * since the pool says that it has ended only once that is over (#2294). The class is
 * reported first ({@code poolSuperCallsWoven}). A super call that reaches another class's override is
 * left as it is, since that class makes the call that reaches the pool. A class file older than Java 7
 * cannot hold a method handle and is left alone.
 *
 * <p>An eager pool puts a refused task into its queue itself, through a queue class of its own (#2229).
 * A super call of {@code offer} or {@code put} in a subclass of one of the JDK's first-in-first-out
 * queues is rewritten the same way, so that task goes in wrapped. In a method that reads a pool's
 * queue, each later cast or {@code instanceof} to a class the library's view of that queue is not gets
 * a call of {@code queueBehindView(Object)} before it, which puts the queue itself in the view's place.
 * So does one in any other method to a class with {@code Queue} or {@code Deque} in its name.
 */
final class PoolTaskWeaver implements AsmVisitorWrapper {

    /** The hook inserted at each method's entry. */
    static final String HOOK = "poolTask";
    static final String HOOK_DESCRIPTOR = "(Ljava/lang/Runnable;)Ljava/lang/Runnable;";

    /** The library method told of each rewritten class. */
    static final String REPORT = "poolTaskOverrideWoven";

    private static final String DECORATE = "decorateTask";
    private static final String CALLABLE_HOOK_DESCRIPTOR = "(Ljava/util/concurrent/Callable;)Ljava/util/concurrent/Callable;";

    /** The library method told of each scheduler whose {@code decorateTask} is rewritten (#2294). */
    static final String DECORATOR_REPORT = "decorateTaskWoven";

    /** The hook told of each handler made from a rewritten method of the class making it (#1238). */
    static final String HANDLER_HOOK = "rejectionHandlerMade";
    private static final String HANDLER_HOOK_DESCRIPTOR = "(Ljava/lang/Object;)V";

    /** The library method told of each pool whose super calls are rewritten (#1238). */
    static final String SUPER_REPORT = "poolSuperCallsWoven";

    private static final String HANDLER = "java/util/concurrent/RejectedExecutionHandler";

    private static final String POOL = "Ljava/util/concurrent/ThreadPoolExecutor;";
    private static final String QUEUE = "Ljava/util/concurrent/BlockingQueue;";
    private static final String HANDLE = "Ljava/lang/invoke/MethodHandle;";

    /** The queues a pool's wrappers may go into (#2227); the library keeps the same list. */
    private static final List<Class<?>> QUEUES = List.of(LinkedBlockingQueue.class, ArrayBlockingQueue.class,
            SynchronousQueue.class, LinkedTransferQueue.class, LinkedBlockingDeque.class);

    /** What reads a pool's queue, before and after the substitution that gives a view of it. */
    private static final Set<String> QUEUE_READS = Set.of("getQueue", "poolQueue");

    /** The hook that gives the queue behind that view, before a cast the view would fail. */
    static final String VIEW_HOOK = "queueBehindView";
    private static final String VIEW_HOOK_DESCRIPTOR = "(Ljava/lang/Object;)Ljava/lang/Object;";

    /** The hook a rejection handler starts with, given the pool; in a library that has {@link #SUPER_REPORT}. */
    static final String REFUSING_HOOK = "refusing";
    private static final String REFUSING_HOOK_DESCRIPTOR = "(Ljava/util/concurrent/ThreadPoolExecutor;)V";

    /** The hook a pool's own {@code terminated()} ends with, given the pool (#2294); in a library that has {@link #SUPER_REPORT}. */
    static final String TERMINATING_HOOK = "poolTerminating";
    private static final String TERMINATING_HOOK_DESCRIPTOR = "(" + POOL + ")V";

    /** The types the library's view of a queue is itself: a cast to one keeps the view. */
    private static final Set<String> VIEW_TYPES = Set.of("java/util/concurrent/BlockingQueue", "java/util/Queue",
            "java/util/AbstractQueue", "java/util/AbstractCollection", "java/util/Collection",
            "java/lang/Iterable", "java/lang/Object");

    /**
     * A pool or queue method whose super call is performed by a hook, which also takes the method as a
     * handle.
     *
     * @param receiver the descriptor of the type the hook takes the receiver as
     */
    record SuperCall(String receiver, String name, String descriptor, String hook) {

        /** {@return whether it shuts the pool down} */
        boolean ends() {
            return name.startsWith("shutdown") || "close".equals(name);
        }

        String hookDescriptor() {
            return "(" + receiver + descriptor.substring(1, descriptor.indexOf(')')) + HANDLE
                    + descriptor.substring(descriptor.indexOf(')'));
        }
    }

    /**
     * The pool methods that take a queued task or return queued tasks, end the pool or say how it stands (#2294), and the queue
     * methods that take a task.
     */
    static final List<SuperCall> SUPER_CALLS = List.of(
            new SuperCall(POOL, "execute", "(Ljava/lang/Runnable;)V", "superExecute"),
            new SuperCall(POOL, "remove", "(Ljava/lang/Runnable;)Z", "superRemove"),
            new SuperCall(POOL, "shutdownNow", "()Ljava/util/List;", "superShutdownNow"),
            new SuperCall(POOL, "shutdown", "()V", "superShutdown"),
            new SuperCall(POOL, "close", "()V", "superClose"),
            new SuperCall(POOL, "isShutdown", "()Z", "superIsShutdown"),
            new SuperCall(POOL, "isTerminating", "()Z", "superIsTerminating"),
            new SuperCall(POOL, "isTerminated", "()Z", "superIsTerminated"),
            new SuperCall(QUEUE, "offer", "(Ljava/lang/Object;)Z", "superQueueOffer"),
            new SuperCall(QUEUE, "offer", "(Ljava/lang/Object;JLjava/util/concurrent/TimeUnit;)Z", "superQueueOffer"),
            new SuperCall(QUEUE, "put", "(Ljava/lang/Object;)V", "superQueuePut"));

    /** How the descriptor of a method that can stand for {@code rejectedExecution} ends. */
    private static final String HANDLED = "Ljava/lang/Runnable;Ljava/util/concurrent/ThreadPoolExecutor;)V";

    /** One rewritten method: its name, descriptor, the local holding the task, and the descriptor of its {@link #HOOK}. */
    record Site(String name, String descriptor, int slot, String hookDescriptor) {

        Site(String name, String descriptor, int slot) {
            this(name, descriptor, slot, HOOK_DESCRIPTOR);
        }
    }

    /** The methods of a {@code ThreadPoolExecutor} subclass the pool hands each task. */
    static final List<Site> POOL_SITES = List.of(
            new Site("beforeExecute", "(Ljava/lang/Thread;Ljava/lang/Runnable;)V", 2),
            new Site("afterExecute", "(Ljava/lang/Runnable;Ljava/lang/Throwable;)V", 1));

    private static final String DECORATED = "Ljava/util/concurrent/RunnableScheduledFuture;";

    /** The methods a {@code ScheduledThreadPoolExecutor} subclass is asked with for the future of each task (#2294). */
    static final List<Site> SCHEDULER_SITES = List.of(
            new Site(DECORATE, "(Ljava/lang/Runnable;" + DECORATED + ")" + DECORATED, 1),
            new Site(DECORATE, "(Ljava/util/concurrent/Callable;" + DECORATED + ")" + DECORATED, 1, CALLABLE_HOOK_DESCRIPTOR));

    /** The method of a {@code RejectedExecutionHandler} the pool hands a refused task. */
    static final List<Site> HANDLER_SITES = List.of(
            new Site("rejectedExecution", "(Ljava/lang/Runnable;Ljava/util/concurrent/ThreadPoolExecutor;)V", 1));

    private final String hookOwner;
    private final Method report;

    /** Whether the hooks have {@link #HANDLER_HOOK}; a library from before #1238 does not. */
    private final boolean marksHandlers;

    /** Told of each pool whose super calls are rewritten; {@code null} when the library is older than that. */
    private final @Nullable Method superReport;

    /** Told of each scheduler whose {@code decorateTask} is rewritten; {@code null} when the library is older than that. */
    private final @Nullable Method decoratorReport;

    private PoolTaskWeaver(String hookOwner, Method report, boolean marksHandlers, @Nullable Method superReport,
                           @Nullable Method decoratorReport) {
        this.decoratorReport = decoratorReport;
        this.hookOwner = hookOwner;
        this.report = report;
        this.marksHandlers = marksHandlers;
        this.superReport = superReport;
    }

    /**
     * {@return the weaver, calling the hooks on {@code hooks}}
     *
     * @param hooks the class holding the hooks, resolved in the weaving class loader; one missing
     *              either is a version skew between agent and library, refused here rather than
     *              woven into a call that would fail inside user code; one without
     *              {@code rejectionHandlerMade(Object)} is an older library, whose lambda handlers stay
     *              as they were
     */
    static PoolTaskWeaver of(Class<?> hooks) {
        try {
            hooks.getMethod(HOOK, Runnable.class);
            return new PoolTaskWeaver(Type.getInternalName(hooks), hooks.getMethod(REPORT, String.class),
                    marksHandlers(hooks), laterReport(hooks, SUPER_REPORT), laterReport(hooks, DECORATOR_REPORT));
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException("no pool task hooks on " + hooks.getName()
                    + "; agent and library versions disagree", e);
        }
    }

    private static boolean marksHandlers(Class<?> hooks) {
        try {
            hooks.getMethod(HANDLER_HOOK, Object.class);
            return true;
        } catch (NoSuchMethodException olderLibrary) {
            return false;
        }
    }

    private static @Nullable Method laterReport(Class<?> hooks, String name) {
        try {
            return hooks.getMethod(name, String.class);
        } catch (NoSuchMethodException olderLibrary) {
            return null;
        }
    }

    /**
     * {@return the rewritten form of a super call {@code type} makes, or {@code null} when it is no call
     * of {@link #SUPER_CALLS} or reaches a method another subclass declares}
     */
    static @Nullable SuperCall superCall(TypeDescription type, String owner, String name, String descriptor) {
        if (owner.equals(type.getInternalName())) {
            return null;
        }
        for (SuperCall call : SUPER_CALLS) {
            if (call.name().equals(name) && call.descriptor().equals(descriptor)) {
                return reachesTheJdk(type, call) ? call : null;
            }
        }
        return null;
    }

    /** {@return whether the call reaches the pool's or the queue's own method, with no override between} */
    private static boolean reachesTheJdk(TypeDescription type, SuperCall call) {
        try {
            TypeDefinition above = type.getSuperClass();
            while (above != null && !(POOL.equals(call.receiver())
                    ? above.represents(ThreadPoolExecutor.class) : isOneOfTheQueues(above))) {
                if (call.ends() && above.represents(ScheduledThreadPoolExecutor.class)) {
                    return true; // which passes it on to the pool's, and queues nothing by it
                }
                for (MethodDescription.InDefinedShape method : above.asErasure().getDeclaredMethods()) {
                    if (method.getInternalName().equals(call.name())
                            && method.getDescriptor().equals(call.descriptor())) {
                        return false;
                    }
                }
                above = above.getSuperClass();
            }
            return above != null;
        } catch (RuntimeException | LinkageError unresolvable) { // NOPMD - an unresolvable type is left alone
            return false;
        }
    }

    /** {@return whether a cast to {@code type} may be of a pool's queue that another method read}, by its name */
    private static boolean namedAQueue(String type) {
        return type.contains("Queue") || type.contains("Deque");
    }

    private static boolean isOneOfTheQueues(TypeDefinition type) {
        TypeDescription erased = type.asErasure(); // extends LinkedBlockingQueue<Runnable>, not the raw type
        return QUEUES.stream().anyMatch(erased::represents);
    }

    /**
     * {@return the site a method is when a lambda or a method reference may make a rejection handler of
     * it, or {@code null}} The task is the last parameter but one, after what the lambda captures.
     */
    static @Nullable Site handlerBody(int access, String name, String descriptor) {
        if (!descriptor.endsWith(HANDLED) || name.startsWith("<")
                || (access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0) {
            return null;
        }
        Type[] parameters = Type.getArgumentTypes(descriptor);
        int slot = (access & Opcodes.ACC_STATIC) != 0 ? 0 : 1;
        for (int i = 0; i < parameters.length - 2; i++) {
            slot += parameters[i].getSize();
        }
        return new Site(name, descriptor, slot);
    }

    /**
     * {@return whether an {@code INVOKEDYNAMIC} makes a rejection handler whose body is a method
     * {@link #handlerBody} rewrites in {@code type} itself, and that no subclass can override}
     */
    static boolean makesAHandlerOf(TypeDescription type, String name, String descriptor,
                                   Handle bootstrap, Object... arguments) {
        if (!"rejectedExecution".equals(name)
                || !"java/lang/invoke/LambdaMetafactory".equals(bootstrap.getOwner())
                || !HANDLER.equals(Type.getReturnType(descriptor).getInternalName())
                || arguments.length < 2 || !(arguments[1] instanceof Handle body)
                || !body.getOwner().equals(type.getInternalName())) {
            return false;
        }
        try {
            for (MethodDescription.InDefinedShape method : type.getDeclaredMethods()) {
                if (method.getInternalName().equals(body.getName())
                        && method.getDescriptor().equals(body.getDesc())) {
                    return handlerBody(method.getModifiers(), body.getName(), body.getDesc()) != null
                            && (method.isPrivate() || method.isStatic() || method.isFinal() || type.isFinal());
                }
            }
            return false;
        } catch (RuntimeException | LinkageError unresolvable) { // NOPMD - an unresolvable type is left alone
            return false;
        }
    }

    /**
     * {@return the site a method of a class is, or {@code null}}
     *
     * @param pool    whether the class is a {@code ThreadPoolExecutor} subclass
     * @param handler whether it is a {@code RejectedExecutionHandler}
     */
    static @Nullable Site site(boolean pool, boolean handler, int access, String name, String descriptor) {
        if ((access & (Opcodes.ACC_STATIC | Opcodes.ACC_ABSTRACT)) != 0) {
            return null;
        }
        Site site = pool ? among(POOL_SITES, name, descriptor) : null;
        return site == null && handler ? among(HANDLER_SITES, name, descriptor) : site;
    }

    /** {@return the site a method of a {@code ScheduledThreadPoolExecutor} subclass is, or {@code null}} */
    static @Nullable Site decorator(int access, String name, String descriptor) {
        return (access & (Opcodes.ACC_STATIC | Opcodes.ACC_ABSTRACT)) != 0 ? null : among(SCHEDULER_SITES, name, descriptor);
    }

    private static @Nullable Site among(List<Site> sites, String name, String descriptor) {
        for (Site site : sites) {
            if (site.name().equals(name) && site.descriptor().equals(descriptor)) {
                return site;
            }
        }
        return null;
    }

    /** {@return whether {@code type} is a concrete subtype of {@code of}; one that cannot be resolved is not} */
    private static boolean isA(TypeDescription type, Class<?> of) {
        try {
            return !type.isInterface() && !type.represents(of) && type.isAssignableTo(of);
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
        boolean pool = isA(instrumentedType, ThreadPoolExecutor.class);
        boolean handler = isA(instrumentedType, RejectedExecutionHandler.class);
        boolean scheduler = pool && decoratorReport != null && isA(instrumentedType, ScheduledThreadPoolExecutor.class);
        boolean queue = superReport != null && QUEUES.stream().anyMatch(of -> isA(instrumentedType, of));
        if (!pool && !handler && !marksHandlers) {
            return classVisitor;
        }
        String className = instrumentedType.getName();
        return new ClassVisitor(Opcodes.ASM9, classVisitor) {
            private boolean reported;
            private boolean superCalls;

            @Override
            public void visit(int version, int access, String name, String signature,
                              String superName, String[] interfaces) {
                Method told = superReport;
                if ((pool || queue) && told != null && (version & 0xFFFF) >= Opcodes.V1_7) {
                    superCalls = true;
                    if (pool) {
                        report(told, className);
                    }
                }
                super.visit(version, access, name, signature, superName, interfaces);
            }

            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                                             String signature, String[] exceptions) {
                MethodVisitor delegate = super.visitMethod(access, name, descriptor, signature, exceptions);
                Site decorator = scheduler ? decorator(access, name, descriptor) : null;
                Site override = decorator != null ? decorator : site(pool, handler, access, name, descriptor);
                Site site = override != null || !marksHandlers ? override : handlerBody(access, name, descriptor);
                boolean terminated = pool && superReport != null && "terminated".equals(name) && "()V".equals(descriptor)
                        && (access & (Opcodes.ACC_STATIC | Opcodes.ACC_ABSTRACT)) == 0;
                return new MethodVisitor(Opcodes.ASM9, delegate) {
                    // Whether a pool's queue was read above, in the order of the code.
                    private boolean queueRead;

                    @Override
                    public void visitInsn(int opcode) {
                        if (terminated && opcode == Opcodes.RETURN) {
                            super.visitVarInsn(Opcodes.ALOAD, 0);
                            super.visitMethodInsn(Opcodes.INVOKESTATIC, hookOwner, TERMINATING_HOOK,
                                    TERMINATING_HOOK_DESCRIPTOR, false);
                        }
                        super.visitInsn(opcode);
                    }

                    @Override
                    public void visitTypeInsn(int opcode, String type) {
                        if ((opcode == Opcodes.CHECKCAST || opcode == Opcodes.INSTANCEOF)
                                && (queueRead || (superReport != null && namedAQueue(type)))
                                && !VIEW_TYPES.contains(type)) {
                            super.visitMethodInsn(Opcodes.INVOKESTATIC, hookOwner, VIEW_HOOK,
                                    VIEW_HOOK_DESCRIPTOR, false);
                        }
                        super.visitTypeInsn(opcode, type);
                    }

                    @Override
                    public void visitMethodInsn(int opcode, String owner, String method, String type,
                                                boolean isInterface) {
                        if (superReport != null && QUEUE_READS.contains(method) && type.endsWith(")" + QUEUE)) {
                            queueRead = true;
                        }
                        SuperCall call = superCalls && opcode == Opcodes.INVOKESPECIAL
                                ? superCall(instrumentedType, owner, method, type) : null;
                        if (call == null) {
                            super.visitMethodInsn(opcode, owner, method, type, isInterface);
                            return;
                        }
                        super.visitLdcInsn(new Handle(Opcodes.H_INVOKESPECIAL, owner, method, type, false));
                        super.visitMethodInsn(Opcodes.INVOKESTATIC, hookOwner, call.hook(),
                                call.hookDescriptor(), false);
                    }

                    @Override
                    public void visitInvokeDynamicInsn(String linked, String type, Handle bootstrap,
                                                       Object... arguments) {
                        super.visitInvokeDynamicInsn(linked, type, bootstrap, arguments);
                        if (marksHandlers && makesAHandlerOf(instrumentedType, linked, type, bootstrap, arguments)) {
                            super.visitInsn(Opcodes.DUP);
                            super.visitMethodInsn(Opcodes.INVOKESTATIC, hookOwner, HANDLER_HOOK,
                                    HANDLER_HOOK_DESCRIPTOR, false);
                        }
                    }

                    @Override
                    public void visitCode() {
                        super.visitCode();
                        if (site == null) {
                            return;
                        }
                        super.visitVarInsn(Opcodes.ALOAD, site.slot());
                        super.visitMethodInsn(Opcodes.INVOKESTATIC, hookOwner, HOOK, site.hookDescriptor(), false);
                        super.visitVarInsn(Opcodes.ASTORE, site.slot());
                        if (superReport != null && site.descriptor().endsWith(HANDLED)) {
                            super.visitVarInsn(Opcodes.ALOAD, site.slot() + 1);
                            super.visitMethodInsn(Opcodes.INVOKESTATIC, hookOwner, REFUSING_HOOK, REFUSING_HOOK_DESCRIPTOR, false);
                        }
                        Method decorated = decoratorReport;
                        if (decorator != null && decorated != null) {
                            report(decorated, className); // of both forms: each is rewritten, or neither
                        } else if (override != null && !reported) {
                            reported = true;
                            report(report, className);
                        }
                    }
                };
            }
        };
    }

    /** Tells the library {@code className} was rewritten; silently, since weaving must never throw. */
    private static void report(Method told, String className) {
        try {
            told.invoke(null, className);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) { // NOPMD - unreported keeps the pool unwrapped
            // The pool then stays unwrapped, as before #1173.
        }
    }
}
