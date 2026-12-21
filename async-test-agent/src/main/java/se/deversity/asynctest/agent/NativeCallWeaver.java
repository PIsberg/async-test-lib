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
import net.bytebuddy.jar.asm.Label;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import net.bytebuddy.jar.asm.Type;
import net.bytebuddy.matcher.ElementMatchers;
import net.bytebuddy.pool.TypePool;

import java.lang.invoke.CallSite;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Times every native call a woven class makes, for {@code VIRTUAL_THREAD_NATIVE_CARRIER_HOLD}
 * (#2195): a virtual thread blocked in native code keeps its carrier, and nothing in the JVM says so.
 *
 * <p>Two rewrites, both stack-neutral and branch-free:
 * <ul>
 *   <li><b>FFM.</b> Right after an {@code INVOKEINTERFACE} of {@code java.lang.foreign.Linker}'s
 *       {@code downcallHandle}, either overload, it inserts an {@code LDC} of the call site and one
 *       {@code INVOKESTATIC} of {@code AgentNativeHooks.downcall(MethodHandle, String)MethodHandle},
 *       which takes the handle and pushes it back wrapped: same type, every call through it timed,
 *       wherever the caller keeps it. {@code java.lang.foreign} is matched by name: the agent targets
 *       Java 21, where it is a preview API.</li>
 *   <li><b>JNI.</b> A call to a method declared {@code native} becomes an {@code invokedynamic} of
 *       the same name and type, the receiver first for an instance method, whose bootstrap,
 *       {@code AgentNativeHooks.nativeCall}, gets the method as a constant method handle, resolved
 *       with the woven class's own access, and links it wrapped. The stack is what the call
 *       consumed and pushed. A method is native when the class itself declares it so, or, for
 *       another class, when its class file, read through the type pool, does, or when the first
 *       superclass outside the JDK that declares it does, as resolution finds it: a virtual call that
 *       dispatches to a native override is not seen. Calls to the JDK's own native methods
 *       ({@code java.}, {@code jdk.}, {@code sun.}, {@code com.sun.} except JNA's
 *       {@code com.sun.jna.}) are left alone: they are fast ({@code System.nanoTime},
 *       {@code arraycopy}) and hot, and the JDK's blocking ones are not called from user code. A
 *       class file older than Java 7 cannot hold an {@code invokedynamic} and keeps its calls.</li>
 * </ul>
 * The wrapper, built in the library, brackets the call with an enter and an exit in a
 * {@code finally} (a {@code MethodHandles.tryFinally}), so a call that throws still ends its hold,
 * and no exception handler is added to the woven method.
 */
final class NativeCallWeaver implements AsmVisitorWrapper {

    /** The FFM linker, by internal name. */
    static final String LINKER = "java/lang/foreign/Linker";

    /** {@code downcallHandle(MemorySegment, FunctionDescriptor, Linker.Option...)}. */
    static final String DOWNCALL_AT = "(Ljava/lang/foreign/MemorySegment;Ljava/lang/foreign/FunctionDescriptor;"
            + "[Ljava/lang/foreign/Linker$Option;)Ljava/lang/invoke/MethodHandle;";

    /** {@code downcallHandle(FunctionDescriptor, Linker.Option...)}: the address is the handle's first argument. */
    static final String DOWNCALL_ANY = "(Ljava/lang/foreign/FunctionDescriptor;"
            + "[Ljava/lang/foreign/Linker$Option;)Ljava/lang/invoke/MethodHandle;";

    /** The library's hook class, by name: the agent does not depend on the library. */
    static final String HOOKS = "se.deversity.asynctest.AgentNativeHooks";

    static final String DOWNCALL_HOOK = "downcall";
    static final String DOWNCALL_HOOK_DESCRIPTOR =
            "(Ljava/lang/invoke/MethodHandle;Ljava/lang/String;)Ljava/lang/invoke/MethodHandle;";
    static final String BOOTSTRAP = "nativeCall";
    static final String BOOTSTRAP_DESCRIPTOR = "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;"
            + "Ljava/lang/invoke/MethodType;Ljava/lang/invoke/MethodHandle;Ljava/lang/String;)"
            + "Ljava/lang/invoke/CallSite;";

    private final String hookOwner;

    private NativeCallWeaver(String hookOwner) {
        this.hookOwner = hookOwner;
    }

    /**
     * {@return the weaver, calling the hooks on {@code hooks}}
     *
     * @param hooks the class holding the hooks; one without them is a version skew between agent and
     *              library, refused here rather than woven into a call that would fail in user code
     */
    static NativeCallWeaver of(Class<?> hooks) {
        try {
            hooks.getMethod(DOWNCALL_HOOK, MethodHandle.class, String.class);
            if (!CallSite.class.isAssignableFrom(hooks.getMethod(BOOTSTRAP, MethodHandles.Lookup.class,
                    String.class, MethodType.class, MethodHandle.class, String.class).getReturnType())) {
                throw new IllegalStateException(BOOTSTRAP + " on " + hooks.getName() + " does not return a CallSite");
            }
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException("no " + DOWNCALL_HOOK + " or " + BOOTSTRAP + " on " + hooks.getName()
                    + "; agent and library versions disagree", e);
        }
        return new NativeCallWeaver(Type.getInternalName(hooks));
    }

    /** {@return whether a call makes an FFM downcall handle} */
    static boolean makesDowncall(int opcode, String owner, String name, String descriptor) {
        return opcode == Opcodes.INVOKEINTERFACE && LINKER.equals(owner) && "downcallHandle".equals(name)
                && (DOWNCALL_AT.equals(descriptor) || DOWNCALL_ANY.equals(descriptor));
    }

    /** {@return whether calls to {@code owner}'s native methods are the JDK's own, and left alone} */
    static boolean jdkOwn(String owner) {
        if (owner.startsWith("com/sun/jna/")) {
            return false;
        }
        return owner.startsWith("java/") || owner.startsWith("jdk/") || owner.startsWith("sun/")
                || owner.startsWith("com/sun/");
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
        String self = instrumentedType.getInternalName();
        NativeLookup natives = new NativeLookup(self, instrumentedType, typePool);
        String binaryName = instrumentedType.getName();
        return new ClassVisitor(Opcodes.ASM9, classVisitor) {
            private boolean indy;

            @Override
            public void visit(int version, int access, String name, String signature, String superName,
                              String[] interfaces) {
                indy = (version & 0xFFFF) >= Opcodes.V1_7;
                super.visit(version, access, name, signature, superName, interfaces);
            }

            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                                             String signature, String[] exceptions) {
                MethodVisitor delegate = super.visitMethod(access, name, descriptor, signature, exceptions);
                return new NativeCallVisitor(delegate, hookOwner, binaryName + "." + name,
                        indy ? natives : null);
            }
        };
    }

    /**
     * Which methods named by a call are native: the woven class's own, or another's from its class
     * file, declared on the class the call names or inherited from a superclass outside the JDK;
     * answered once per method named in the woven class.
     */
    static class NativeLookup {
        private final String self;
        private final TypeDescription selfType;
        private final TypePool typePool;
        private final Map<String, Optional<TypeDescription>> owners = new HashMap<>();
        /** The answer per owner, name and descriptor: one walk per method named, not per call site. */
        private final Map<String, Boolean> answers = new HashMap<>();

        NativeLookup(String self, TypeDescription selfType, TypePool typePool) {
            this.self = self;
            this.selfType = selfType;
            this.typePool = typePool;
        }

        boolean isNative(String owner, String name, String descriptor) {
            if (owner.isEmpty() || owner.charAt(0) == '[' || jdkOwn(owner)) {
                return false;
            }
            TypeDescription type = self.equals(owner) ? selfType
                    : owners.computeIfAbsent(owner, this::describe).orElse(null);
            if (type == null) {
                return false;
            }
            return answers.computeIfAbsent(owner + '.' + name + descriptor, k -> declaredNative(type, name, descriptor));
        }

        private static boolean declaredNative(TypeDescription type, String name, String descriptor) {
            try {
                // The owner a call names may inherit the method without declaring it (#2198 review):
                // javac writes Sub.blocking() for a static native of Base. The first declaration up
                // the superclasses decides, as JVMS 5.4.3.3 resolution does: a private one of a
                // superclass is what the call resolves to and fails on, so it is no native call
                // (#2198 re-review). A JDK superclass ends the walk, as a JDK owner does above.
                boolean owner0 = true;
                for (TypeDescription at = type; at != null; owner0 = false) {
                    MethodList<MethodDescription.InDefinedShape> found = at.getDeclaredMethods()
                            .filter(ElementMatchers.named(name).and(ElementMatchers.hasDescriptor(descriptor)));
                    if (!found.isEmpty()) {
                        MethodDescription m = found.getOnly();
                        return (owner0 || !m.isPrivate()) && m.isNative();
                    }
                    TypeDescription.Generic parent = at.getSuperClass();
                    at = parent == null || jdkOwn(parent.asErasure().getInternalName()) ? null : parent.asErasure();
                }
            } catch (RuntimeException | LinkageError e) { // NOPMD AvoidCatchingGenericException - an unresolvable type is not native
                // A class described by reflection, as retransformation does, throws a LinkageError
                // from getDeclaredMethods when a signature names a missing class (#2198 re-review).
                return false;
            }
            return false;
        }

        private Optional<TypeDescription> describe(String owner) {
            try {
                TypePool.Resolution resolution = typePool.describe(owner.replace('/', '.'));
                return resolution.isResolved() ? Optional.of(resolution.resolve()) : Optional.empty();
            } catch (RuntimeException e) { // NOPMD AvoidCatchingGenericException - a class file that cannot be read keeps its calls
                return Optional.empty();
            }
        }
    }

    /** Wraps each downcall handle made, and turns each native call into a timed {@code invokedynamic}. */
    static final class NativeCallVisitor extends MethodVisitor {

        private final String hookOwner;
        private final String method;
        private final @Nullable NativeLookup natives;
        private int line = -1;

        /**
         * @param natives which calls are native; {@code null} where an {@code invokedynamic} cannot go,
         *                so only downcall handles are wrapped
         */
        NativeCallVisitor(MethodVisitor delegate, String hookOwner, String method, @Nullable NativeLookup natives) {
            super(Opcodes.ASM9, delegate);
            this.hookOwner = hookOwner;
            this.method = method;
            this.natives = natives;
        }

        @Override
        public void visitLineNumber(int lineNumber, Label start) {
            line = lineNumber;
            super.visitLineNumber(lineNumber, start);
        }

        @Override
        public void visitMethodInsn(int opcode, String owner, String name, String descriptor,
                                    boolean isInterface) {
            if (makesDowncall(opcode, owner, name, descriptor)) {
                super.visitMethodInsn(opcode, owner, name, descriptor, isInterface);
                super.visitLdcInsn(line < 0 ? method : method + ":" + line);
                super.visitMethodInsn(Opcodes.INVOKESTATIC, hookOwner, DOWNCALL_HOOK, DOWNCALL_HOOK_DESCRIPTOR, false);
                return;
            }
            int kind = handleKind(opcode, owner);
            if (natives != null && !isInterface && kind != 0 && natives.isNative(owner, name, descriptor)) {
                Handle target = new Handle(kind, owner, name, descriptor, false);
                Handle bootstrap = new Handle(Opcodes.H_INVOKESTATIC, hookOwner, BOOTSTRAP, BOOTSTRAP_DESCRIPTOR, false);
                String type = opcode == Opcodes.INVOKESTATIC ? descriptor : "(L" + owner + ";" + descriptor.substring(1);
                super.visitInvokeDynamicInsn(name, type, bootstrap, target,
                        owner.substring(owner.lastIndexOf('/') + 1) + "." + name);
                return;
            }
            super.visitMethodInsn(opcode, owner, name, descriptor, isInterface);
        }

        /** {@return the method-handle kind for a call, or 0 for one left alone: an interface call, or a super call} */
        private int handleKind(int opcode, String owner) {
            return switch (opcode) {
                case Opcodes.INVOKESTATIC -> Opcodes.H_INVOKESTATIC;
                case Opcodes.INVOKEVIRTUAL -> Opcodes.H_INVOKEVIRTUAL;
                // A private native method of the woven class itself; a super call keeps its call.
                case Opcodes.INVOKESPECIAL ->
                        natives != null && natives.self.equals(owner) ? Opcodes.H_INVOKESPECIAL : 0;
                default -> 0;
            };
        }
    }
}
