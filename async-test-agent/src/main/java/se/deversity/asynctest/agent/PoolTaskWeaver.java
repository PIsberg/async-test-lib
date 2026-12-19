package se.deversity.asynctest.agent;

import net.bytebuddy.asm.AsmVisitorWrapper;
import net.bytebuddy.description.field.FieldDescription;
import net.bytebuddy.description.field.FieldList;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.method.MethodList;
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
import java.util.concurrent.RejectedExecutionHandler;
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
 * parameter keeps its type, so frames stay valid and only maxStack grows.
 *
 * <p>The weaver also reports each class it rewrites to the library ({@code poolTaskOverrideWoven}),
 * which only then counts these overrides as seeing no wrapper. A class outside {@code includes=},
 * or one whose report fails, is never reported, and its pool stays unwrapped: the direction that
 * cannot report correct code.
 *
 * <p>A handler written as a lambda or a method reference has a hidden class no agent sees (#1238), so
 * it is followed from the class that makes it. Every method there whose last two parameters are the
 * task and the pool gets the same entry, after whatever the lambda captures. Where an
 * {@code INVOKEDYNAMIC} makes a {@code RejectedExecutionHandler} out of such a method, a {@code DUP}
 * and a call of {@code rejectionHandlerMade(Object)} tell the library about that handler. Only a
 * method of the same class that nothing can override counts, since only then is the body that runs
 * the one rewritten here; a reference to another class's method is left alone.
 */
final class PoolTaskWeaver implements AsmVisitorWrapper {

    /** The hook inserted at each method's entry. */
    static final String HOOK = "poolTask";
    static final String HOOK_DESCRIPTOR = "(Ljava/lang/Runnable;)Ljava/lang/Runnable;";

    /** The library method told of each rewritten class. */
    static final String REPORT = "poolTaskOverrideWoven";

    /** The hook told of each handler made from a rewritten method of the class making it (#1238). */
    static final String HANDLER_HOOK = "rejectionHandlerMade";
    private static final String HANDLER_HOOK_DESCRIPTOR = "(Ljava/lang/Object;)V";

    private static final String HANDLER = "java/util/concurrent/RejectedExecutionHandler";

    /** How the descriptor of a method that can stand for {@code rejectedExecution} ends. */
    private static final String HANDLED = "Ljava/lang/Runnable;Ljava/util/concurrent/ThreadPoolExecutor;)V";

    /** One rewritten method: its name, descriptor and the local holding the task. */
    record Site(String name, String descriptor, int slot) {
    }

    /** The methods of a {@code ThreadPoolExecutor} subclass the pool hands each task. */
    static final List<Site> POOL_SITES = List.of(
            new Site("beforeExecute", "(Ljava/lang/Thread;Ljava/lang/Runnable;)V", 2),
            new Site("afterExecute", "(Ljava/lang/Runnable;Ljava/lang/Throwable;)V", 1));

    /** The method of a {@code RejectedExecutionHandler} the pool hands a refused task. */
    static final List<Site> HANDLER_SITES = List.of(
            new Site("rejectedExecution", "(Ljava/lang/Runnable;Ljava/util/concurrent/ThreadPoolExecutor;)V", 1));

    private final String hookOwner;
    private final Method report;

    /** Whether the hooks have {@link #HANDLER_HOOK}; a library from before #1238 does not. */
    private final boolean marksHandlers;

    private PoolTaskWeaver(String hookOwner, Method report, boolean marksHandlers) {
        this.hookOwner = hookOwner;
        this.report = report;
        this.marksHandlers = marksHandlers;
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
                    marksHandlers(hooks));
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
    private static boolean makesAHandlerOf(TypeDescription type, String name, String descriptor,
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
        for (Site site : pool ? POOL_SITES : List.<Site>of()) {
            if (site.name().equals(name) && site.descriptor().equals(descriptor)) {
                return site;
            }
        }
        for (Site site : handler ? HANDLER_SITES : List.<Site>of()) {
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
        if (!pool && !handler && !marksHandlers) {
            return classVisitor;
        }
        String className = instrumentedType.getName();
        return new ClassVisitor(Opcodes.ASM9, classVisitor) {
            private boolean reported;

            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                                             String signature, String[] exceptions) {
                MethodVisitor delegate = super.visitMethod(access, name, descriptor, signature, exceptions);
                Site override = site(pool, handler, access, name, descriptor);
                Site site = override != null || !marksHandlers ? override : handlerBody(access, name, descriptor);
                return new MethodVisitor(Opcodes.ASM9, delegate) {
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
                        super.visitMethodInsn(Opcodes.INVOKESTATIC, hookOwner, HOOK, HOOK_DESCRIPTOR, false);
                        super.visitVarInsn(Opcodes.ASTORE, site.slot());
                        if (override != null && !reported) {
                            reported = true;
                            report(className);
                        }
                    }
                };
            }
        };
    }

    /** Tells the library {@code className} was rewritten; silently, since weaving must never throw. */
    private void report(String className) {
        try {
            report.invoke(null, className);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) { // NOPMD - unreported keeps the pool unwrapped
            // The pool then stays unwrapped, as before #1173.
        }
    }
}
