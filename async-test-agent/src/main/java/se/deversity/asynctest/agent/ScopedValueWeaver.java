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

/**
 * Tells the library each time woven code binds or reads a {@code ScopedValue}, so a task handed to
 * an executor that finds its submitter's binding missing is reported with nothing recorded
 * ({@code ASYNC_CONTEXT_PROPAGATION_LOSS}, #2187).
 *
 * <p>The agent and the library target Java 21, where {@code ScopedValue} is a preview API neither
 * can name, so, as with {@link MdcWeaver}, a call is matched by the owner, name and descriptor
 * written at the call site and nothing is substituted. Before each matched call this inserts a copy
 * of the scoped value and one {@code INVOKESTATIC} of a {@code (Object)V} hook that takes it:
 * {@code DUP} for {@code get()} and {@code isBound()}, whose receiver is on top, and {@code DUP2 POP}
 * for {@code orElse}, {@code orElseThrow} and both {@code where} forms, whose scoped value lies under
 * one argument. Each hook takes exactly what was copied and leaves nothing, and no branch is added,
 * so frames stay valid and only {@code maxStack} grows. The call that follows is the original.
 */
final class ScopedValueWeaver implements AsmVisitorWrapper {

    /** The internal name of {@code java.lang.ScopedValue}. */
    static final String OWNER = "java/lang/ScopedValue";

    /** The internal name of {@code java.lang.ScopedValue.Carrier}. */
    static final String CARRIER = "java/lang/ScopedValue$Carrier";

    /** The hook a read lands in, given the scoped value. */
    static final String READ = "scopedValueRead";

    /** The hook a binding lands in, given the scoped value. */
    static final String BOUND = "scopedValueBound";

    /** A call this weaver leaves alone. */
    static final int NONE = -1;
    /** A read whose scoped value is the top of the stack. */
    static final int READ_ON_TOP = 1;
    /** A read whose scoped value lies under one argument. */
    static final int READ_UNDER_ARGUMENT = 2;
    /** A binding whose scoped value lies under its value. */
    static final int BOUND_UNDER_VALUE = 3;

    private static final String HOOK = "(Ljava/lang/Object;)V";
    private static final String GET = "()Ljava/lang/Object;";
    private static final String IS_BOUND = "()Z";
    private static final String OR_ELSE = "(Ljava/lang/Object;)Ljava/lang/Object;";
    private static final String OR_ELSE_THROW = "(Ljava/util/function/Supplier;)Ljava/lang/Object;";
    private static final String WHERE_STATIC = "(Ljava/lang/ScopedValue;Ljava/lang/Object;)Ljava/lang/ScopedValue$Carrier;";

    private final String hookOwner;

    private ScopedValueWeaver(String hookOwner) {
        this.hookOwner = hookOwner;
    }

    /**
     * {@return the weaver, calling the hooks on {@code hooks}}
     *
     * @param hooks the class holding the hooks, resolved in the weaving class loader; one missing
     *              them is a version skew between agent and library, refused here
     */
    static ScopedValueWeaver of(Class<?> hooks) {
        try {
            hooks.getMethod(READ, Object.class);
            hooks.getMethod(BOUND, Object.class);
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException("no ScopedValue hooks on " + hooks.getName()
                    + "; agent and library versions disagree", e);
        }
        return new ScopedValueWeaver(Type.getInternalName(hooks));
    }

    /**
     * {@return how a call site is woven: {@link #NONE}, {@link #READ_ON_TOP},
     * {@link #READ_UNDER_ARGUMENT} or {@link #BOUND_UNDER_VALUE}}
     */
    static int shape(int opcode, String owner, String name, String descriptor) {
        if (opcode == Opcodes.INVOKESTATIC && OWNER.equals(owner)) {
            return "where".equals(name) && WHERE_STATIC.equals(descriptor) ? BOUND_UNDER_VALUE : NONE;
        }
        if (opcode != Opcodes.INVOKEVIRTUAL) {
            return NONE;
        }
        if (CARRIER.equals(owner)) {
            return "where".equals(name) && descriptor.startsWith("(Ljava/lang/ScopedValue;Ljava/lang/Object;)")
                    ? BOUND_UNDER_VALUE : NONE;
        }
        if (!OWNER.equals(owner)) {
            return NONE;
        }
        return switch (name) {
            case "get" -> GET.equals(descriptor) ? READ_ON_TOP : NONE;
            case "isBound" -> IS_BOUND.equals(descriptor) ? READ_ON_TOP : NONE;
            case "orElse" -> OR_ELSE.equals(descriptor) ? READ_UNDER_ARGUMENT : NONE;
            case "orElseThrow" -> OR_ELSE_THROW.equals(descriptor) ? READ_UNDER_ARGUMENT : NONE;
            default -> NONE;
        };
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
        return new ClassVisitor(Opcodes.ASM9, classVisitor) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                                             String signature, String[] exceptions) {
                MethodVisitor delegate = super.visitMethod(access, name, descriptor, signature, exceptions);
                return new MethodVisitor(Opcodes.ASM9, delegate) {
                    @Override
                    public void visitMethodInsn(int opcode, String owner, String method, String desc,
                                                boolean isInterface) {
                        int shape = shape(opcode, owner, method, desc);
                        if (shape == READ_ON_TOP) {
                            super.visitInsn(Opcodes.DUP);
                        } else if (shape != NONE) {
                            super.visitInsn(Opcodes.DUP2);
                            super.visitInsn(Opcodes.POP);
                        }
                        if (shape != NONE) {
                            super.visitMethodInsn(Opcodes.INVOKESTATIC, hookOwner,
                                    shape == BOUND_UNDER_VALUE ? BOUND : READ, HOOK, false);
                        }
                        super.visitMethodInsn(opcode, owner, method, desc, isInterface);
                    }
                };
            }
        };
    }
}
