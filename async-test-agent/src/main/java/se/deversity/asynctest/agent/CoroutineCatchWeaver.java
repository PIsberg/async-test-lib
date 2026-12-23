package se.deversity.asynctest.agent;

import net.bytebuddy.asm.AsmVisitorWrapper;
import net.bytebuddy.description.field.FieldDescription;
import net.bytebuddy.description.field.FieldList;
import net.bytebuddy.description.method.MethodList;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.implementation.Implementation;
import net.bytebuddy.jar.asm.ClassVisitor;
import net.bytebuddy.jar.asm.ClassWriter;
import net.bytebuddy.jar.asm.Handle;
import net.bytebuddy.jar.asm.Label;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import net.bytebuddy.jar.asm.Type;
import net.bytebuddy.pool.TypePool;

import java.util.HashSet;
import java.util.Set;

/**
 * Tells the library what each handler of a suspend function or lambda caught, so a coroutine that
 * catches its own cancellation and goes on is reported with nothing recorded
 * ({@code COROUTINE_CANCELLATION_SWALLOWING}, #2192).
 *
 * <p>A method is suspend-shaped when it is a coroutine lambda's {@code invokeSuspend(Object)} or
 * its last parameter is a {@code kotlin.coroutines.Continuation}, which is what kotlinc compiles a
 * suspend function to, and a Java lambda handed to {@code runBlocking} or {@code launch} is too. In
 * such a method, a handler whose type can hold a {@code CancellationException}
 * ({@code CancellationException}, {@code IllegalStateException}, {@code RuntimeException},
 * {@code Exception} or {@code Throwable}) gets, right after its frame, a {@code DUP} of what it
 * caught, an {@code LDC} of the class and method it is in, and one {@code INVOKESTATIC} of
 * {@code AgentCoroutineHooks.coroutineCaught(Throwable, String)V}. The hook takes exactly what was
 * pushed and leaves nothing, and no branch is added, so frames stay
 * valid and only {@code maxStack} grows. A {@code finally} handler, which rethrows, is left alone,
 * and so is a handler of any other type. {@code runCatching} is inline, so its {@code Throwable}
 * handler is compiled into the suspend function that calls it and is woven with it.
 *
 * <p>Whether the cancellation was swallowed is settled by the coroutine step it was caught in,
 * which {@link CoroutineStepWeaver} weaves, so this runs with {@code fields=true} too. kotlin's and
 * kotlinx's own classes are left unwoven: their handlers hand a caught cancellation on through a
 * result or a resumption rather than a throw, and are not the user's code.
 */
final class CoroutineCatchWeaver implements AsmVisitorWrapper {

    /** The library class the inserted call lands in. */
    static final String HOOKS = "se.deversity.asynctest.AgentCoroutineHooks";

    /** Takes what a handler caught, and the class and method it is in. */
    static final String HOOK = "coroutineCaught";

    private static final String HOOK_DESCRIPTOR = "(Ljava/lang/Throwable;Ljava/lang/String;)V";
    private static final String CONTINUATION_PARAMETER = "Lkotlin/coroutines/Continuation;)";
    private static final String INVOKE_SUSPEND = "invokeSuspend";
    private static final String INVOKE_SUSPEND_DESCRIPTOR = "(Ljava/lang/Object;)Ljava/lang/Object;";

    /** The handler types a {@code CancellationException} can land in. */
    private static final Set<String> CATCHING = Set.of(
            "java/util/concurrent/CancellationException",
            "java/lang/IllegalStateException",
            "java/lang/RuntimeException",
            "java/lang/Exception",
            "java/lang/Throwable");

    private final String hookOwner;

    private CoroutineCatchWeaver(String hookOwner) {
        this.hookOwner = hookOwner;
    }

    /**
     * {@return the weaver, calling the hook on {@code hooks}}
     *
     * @param hooks the class holding the hook; one without it is a version skew between agent and
     *              library, refused here rather than woven into a call that would fail in user code
     */
    static CoroutineCatchWeaver of(Class<?> hooks) {
        try {
            hooks.getMethod(HOOK, Throwable.class, String.class);
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException("no " + HOOK + "(Throwable, String) on " + hooks.getName()
                    + "; agent and library versions disagree", e);
        }
        return new CoroutineCatchWeaver(Type.getInternalName(hooks));
    }

    /** {@return whether a method of a woven class is suspend-shaped: its handlers are woven} */
    static boolean suspendShaped(String name, String descriptor) {
        return (INVOKE_SUSPEND.equals(name) && INVOKE_SUSPEND_DESCRIPTOR.equals(descriptor))
                || descriptor.contains(CONTINUATION_PARAMETER);
    }

    /** {@return whether a handler of {@code type}, {@code null} for a finally, is woven} */
    static boolean catching(String type) {
        return type != null && CATCHING.contains(type);
    }

    /** {@return whether a class is kotlin's or kotlinx's own, left unwoven} */
    static boolean kotlinOwn(String internalName) {
        return internalName.startsWith("kotlin/") || internalName.startsWith("kotlinx/");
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
        if (kotlinOwn(instrumentedType.getInternalName())) {
            return classVisitor;
        }
        String binaryName = instrumentedType.getName();
        return new ClassVisitor(Opcodes.ASM9, classVisitor) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                                             String signature, String[] exceptions) {
                MethodVisitor delegate = super.visitMethod(access, name, descriptor, signature, exceptions);
                if (delegate == null || !suspendShaped(name, descriptor)) {
                    return delegate;
                }
                return new HandlerVisitor(delegate, hookOwner, binaryName + "." + name);
            }
        };
    }

    /**
     * Inserts the hook call before the first instruction of each woven handler. A class reader
     * visits every try-catch block before the code, and at each offset the label, then its line
     * number and frame, then the instruction, so the call lands after the handler's frame.
     */
    static final class HandlerVisitor extends MethodVisitor {

        private final String hookOwner;
        private final String where;
        private final Set<Label> handlers = new HashSet<>();
        private boolean atHandler;

        HandlerVisitor(MethodVisitor delegate, String hookOwner, String where) {
            super(Opcodes.ASM9, delegate);
            this.hookOwner = hookOwner;
            this.where = where;
        }

        @Override
        public void visitTryCatchBlock(Label start, Label end, Label handler, String type) {
            if (catching(type)) {
                handlers.add(handler);
            }
            super.visitTryCatchBlock(start, end, handler, type);
        }

        @Override
        public void visitLabel(Label label) {
            super.visitLabel(label);
            if (handlers.contains(label)) {
                atHandler = true;
            }
        }

        /** Emits the hook call when the instruction about to be visited starts a woven handler. */
        private void beforeInstruction() {
            if (atHandler) {
                atHandler = false;
                super.visitInsn(Opcodes.DUP);
                super.visitLdcInsn(where);
                super.visitMethodInsn(Opcodes.INVOKESTATIC, hookOwner, HOOK, HOOK_DESCRIPTOR, false);
            }
        }

        @Override
        public void visitInsn(int opcode) {
            beforeInstruction();
            super.visitInsn(opcode);
        }

        @Override
        public void visitIntInsn(int opcode, int operand) {
            beforeInstruction();
            super.visitIntInsn(opcode, operand);
        }

        @Override
        public void visitVarInsn(int opcode, int varIndex) {
            beforeInstruction();
            super.visitVarInsn(opcode, varIndex);
        }

        @Override
        public void visitTypeInsn(int opcode, String type) {
            beforeInstruction();
            super.visitTypeInsn(opcode, type);
        }

        @Override
        public void visitFieldInsn(int opcode, String owner, String name, String descriptor) {
            beforeInstruction();
            super.visitFieldInsn(opcode, owner, name, descriptor);
        }

        @Override
        public void visitMethodInsn(int opcode, String owner, String name, String descriptor,
                                    boolean isInterface) {
            beforeInstruction();
            super.visitMethodInsn(opcode, owner, name, descriptor, isInterface);
        }

        @Override
        public void visitInvokeDynamicInsn(String name, String descriptor, Handle bootstrapMethodHandle,
                                           Object... bootstrapMethodArguments) {
            beforeInstruction();
            super.visitInvokeDynamicInsn(name, descriptor, bootstrapMethodHandle, bootstrapMethodArguments);
        }

        @Override
        public void visitJumpInsn(int opcode, Label label) {
            beforeInstruction();
            super.visitJumpInsn(opcode, label);
        }

        @Override
        public void visitLdcInsn(Object value) {
            beforeInstruction();
            super.visitLdcInsn(value);
        }

        @Override
        public void visitIincInsn(int varIndex, int increment) {
            beforeInstruction();
            super.visitIincInsn(varIndex, increment);
        }

        @Override
        public void visitTableSwitchInsn(int min, int max, Label dflt, Label... labels) {
            beforeInstruction();
            super.visitTableSwitchInsn(min, max, dflt, labels);
        }

        @Override
        public void visitLookupSwitchInsn(Label dflt, int[] keys, Label[] labels) {
            beforeInstruction();
            super.visitLookupSwitchInsn(dflt, keys, labels);
        }

        @Override
        public void visitMultiANewArrayInsn(String descriptor, int numDimensions) {
            beforeInstruction();
            super.visitMultiANewArrayInsn(descriptor, numDimensions);
        }
    }
}
