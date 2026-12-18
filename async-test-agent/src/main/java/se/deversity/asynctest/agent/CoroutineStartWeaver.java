package se.deversity.asynctest.agent;

import net.bytebuddy.asm.AsmVisitorWrapper;
import net.bytebuddy.description.field.FieldDescription;
import net.bytebuddy.description.field.FieldList;
import net.bytebuddy.description.method.MethodList;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.implementation.Implementation;
import net.bytebuddy.jar.asm.ClassVisitor;
import net.bytebuddy.jar.asm.ClassWriter;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import net.bytebuddy.jar.asm.Type;
import net.bytebuddy.pool.TypePool;
import org.jspecify.annotations.Nullable;

/**
 * Tells the library of every coroutine kotlinx is about to start, before it is dispatched, so its
 * steps on a shared worker are lent the run that started it (#2205).
 *
 * <p>Each kotlinx builder, {@code launch}, {@code async}, {@code produce}, {@code actor},
 * {@code future}, makes its coroutine and calls {@code AbstractCoroutine.start} on it, and so does
 * the code kotlinx runs on the caller's behalf: {@code launchIn}, {@code shareIn}, the producer of a
 * {@code flowOn}. {@link CoroutineLaunchWeaver} sees a {@code launch} or {@code async} of the
 * caller's own, and only once it has returned, when a worker may have run the first step already.
 * This puts an {@code ALOAD 0} and a call of {@code AgentCoroutineHooks.coroutineStarting(Object)}
 * first in {@code start}: nothing is left on the stack and no branch is added.
 *
 * <p>Applied to that class with {@code fields=true}, whatever {@code includes=} says, as
 * {@link CoroutineStepWeaver} is to kotlin stdlib's. A kotlinx in a named module that cannot read the
 * library is left alone ({@link #reachableFrom}).
 */
final class CoroutineStartWeaver implements AsmVisitorWrapper {

    /** The kotlinx class every built coroutine extends, whose {@code start} dispatches it. */
    static final String ABSTRACT_COROUTINE = "kotlinx.coroutines.AbstractCoroutine";

    /** The hook's name, on {@code se.deversity.asynctest.AgentCoroutineHooks}. */
    static final String HOOK = "coroutineStarting";

    private static final String START = "start";
    private static final String START_DESCRIPTOR = "(Lkotlinx/coroutines/CoroutineStart;";

    private final Class<?> hooks;

    private CoroutineStartWeaver(Class<?> hooks) {
        this.hooks = hooks;
    }

    /**
     * {@return the weaver, calling the hook on {@code hooks}}
     *
     * @param hooks the class holding {@value #HOOK}; one without it is a version skew between agent
     *              and library, refused here rather than woven into every coroutine's start
     */
    static CoroutineStartWeaver of(Class<?> hooks) {
        try {
            hooks.getMethod(HOOK, Object.class);
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException("no " + HOOK + "(Object) on " + hooks.getName()
                    + "; agent and library versions disagree", e);
        }
        return new CoroutineStartWeaver(hooks);
    }

    /** {@return whether {@code kotlinx}, the class's module or {@code null}, can link to the hook} */
    boolean reachableFrom(@Nullable Module kotlinx) {
        return kotlinx == null || kotlinx.canRead(hooks.getModule());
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
        return ABSTRACT_COROUTINE.equals(instrumentedType.getName()) ? visitor(classVisitor) : classVisitor;
    }

    /**
     * {@return a visitor that marks the entry of {@code start(CoroutineStart, ...)}, and changes
     * nothing else}; package-private for the weaver test.
     */
    ClassVisitor visitor(ClassVisitor classVisitor) {
        return new ClassVisitor(Opcodes.ASM9, classVisitor) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                                             String signature, String[] exceptions) {
                MethodVisitor delegate = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (!START.equals(name) || !descriptor.startsWith(START_DESCRIPTOR)
                        || (access & (Opcodes.ACC_STATIC | Opcodes.ACC_ABSTRACT)) != 0) {
                    return delegate;
                }
                return new MethodVisitor(Opcodes.ASM9, delegate) {
                    @Override
                    public void visitCode() {
                        super.visitCode();
                        super.visitVarInsn(Opcodes.ALOAD, 0);
                        super.visitMethodInsn(Opcodes.INVOKESTATIC, Type.getInternalName(hooks), HOOK,
                                "(Ljava/lang/Object;)V", false);
                    }
                };
            }
        };
    }
}
