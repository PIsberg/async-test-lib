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

import java.util.Set;

/**
 * Tells the library about every coroutine a woven class launches, so one still active once the
 * test's teardown has run is reported with nothing recorded ({@code UNSTRUCTURED_COROUTINE_LEAK},
 * #2193).
 *
 * <p>A Kotlin {@code launch} or {@code async}, on {@code GlobalScope} or any other scope, compiles to
 * an {@code INVOKESTATIC} of {@code kotlinx.coroutines.BuildersKt}: {@code launch} or
 * {@code async}, or their {@code $default} bridges when an argument is left out, returning the
 * coroutine's {@code Job} or {@code Deferred}. Right after each such call this inserts a {@code DUP}
 * of what it returned, an {@code LDC} of the call site (class, method and line), and one
 * {@code INVOKESTATIC} of {@code AgentCoroutineHooks.coroutineLaunched(Object, String)V}. The hook
 * takes exactly what was pushed and leaves nothing, and no branch is added, so frames stay valid and
 * only {@code maxStack} grows. kotlinx is not on the agent's class path, so, as with
 * {@link RunBlockingWeaver}, the call is matched by owner, name and descriptor. kotlin's and
 * kotlinx's own classes are left unwoven: their launches are the library's, not the caller's.
 *
 * <p>{@code Job()} and {@code SupervisorJob()} are not followed: such a job runs nothing itself,
 * stays active until it is completed or cancelled, and every coroutine that runs under it is a
 * {@code launch} or {@code async}, which is.
 */
final class CoroutineLaunchWeaver implements AsmVisitorWrapper {

    /** The internal name of kotlinx's builder facade. */
    static final String OWNER = "kotlinx/coroutines/BuildersKt";

    /** The hook, on the library's {@code AgentCoroutineHooks}. */
    static final String HOOK = "coroutineLaunched";

    private static final String HOOK_DESCRIPTOR = "(Ljava/lang/Object;Ljava/lang/String;)V";
    private static final Set<String> BUILDERS = Set.of("launch", "launch$default", "async", "async$default");
    private static final String RETURNS_JOB = ")Lkotlinx/coroutines/Job;";
    private static final String RETURNS_DEFERRED = ")Lkotlinx/coroutines/Deferred;";

    private final String hookOwner;

    private CoroutineLaunchWeaver(String hookOwner) {
        this.hookOwner = hookOwner;
    }

    /**
     * {@return the weaver, calling the hook on {@code hooks}}
     *
     * @param hooks the class holding the hook; one without it is a version skew between agent and
     *              library, refused here rather than woven into a call that would fail in user code
     */
    static CoroutineLaunchWeaver of(Class<?> hooks) {
        try {
            hooks.getMethod(HOOK, Object.class, String.class);
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException("no " + HOOK + "(Object, String) on " + hooks.getName()
                    + "; agent and library versions disagree", e);
        }
        return new CoroutineLaunchWeaver(Type.getInternalName(hooks));
    }

    /** {@return whether a call starts a coroutine: kotlinx's launch or async, or a $default bridge} */
    static boolean launches(int opcode, String owner, String name, String descriptor) {
        return opcode == Opcodes.INVOKESTATIC && OWNER.equals(owner) && BUILDERS.contains(name)
                && (descriptor.endsWith(RETURNS_JOB) || descriptor.endsWith(RETURNS_DEFERRED));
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
        if (CoroutineCatchWeaver.kotlinOwn(instrumentedType.getInternalName())) {
            return classVisitor;
        }
        String binaryName = instrumentedType.getName();
        return new ClassVisitor(Opcodes.ASM9, classVisitor) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                                             String signature, String[] exceptions) {
                MethodVisitor delegate = super.visitMethod(access, name, descriptor, signature, exceptions);
                return new LaunchVisitor(delegate, hookOwner, binaryName + "." + name);
            }
        };
    }

    /** Follows each launch with the hook call, naming the line it is on. */
    static final class LaunchVisitor extends MethodVisitor {

        private final String hookOwner;
        private final String method;
        private int line = -1;

        LaunchVisitor(MethodVisitor delegate, String hookOwner, String method) {
            super(Opcodes.ASM9, delegate);
            this.hookOwner = hookOwner;
            this.method = method;
        }

        @Override
        public void visitLineNumber(int lineNumber, Label start) {
            line = lineNumber;
            super.visitLineNumber(lineNumber, start);
        }

        @Override
        public void visitMethodInsn(int opcode, String owner, String name, String descriptor,
                                    boolean isInterface) {
            super.visitMethodInsn(opcode, owner, name, descriptor, isInterface);
            if (launches(opcode, owner, name, descriptor)) {
                super.visitInsn(Opcodes.DUP);
                super.visitLdcInsn(line < 0 ? method : method + ":" + line);
                super.visitMethodInsn(Opcodes.INVOKESTATIC, hookOwner, HOOK, HOOK_DESCRIPTOR, false);
            }
        }
    }
}
