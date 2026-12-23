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
 * Tells the library each time woven code reads or writes SLF4J's {@code MDC}, so a task handed to
 * an executor that finds its submitter's MDC key missing or changed is reported with nothing
 * recorded ({@code ASYNC_CONTEXT_PROPAGATION_LOSS}, #2187).
 *
 * <p>SLF4J may not be on the agent's class path, so, as with {@link RunBlockingWeaver}, a call is
 * matched by the owner, name and descriptor written at the call site and nothing is substituted.
 * Before each matched {@code INVOKESTATIC} this inserts a copy of the key and one
 * {@code INVOKESTATIC} of a hook that takes it: {@code DUP} for {@code get(String)} and
 * {@code remove(String)}, {@code DUP2 POP} for {@code put} and {@code putCloseable}, whose key lies
 * under the value. {@code clear()} and {@code setContextMap(Map)} get a {@code ()V} hook and no copy.
 * Each hook takes exactly what was copied and leaves nothing, and no branch is added, so frames stay
 * valid and only {@code maxStack} grows. The call that follows is the original, made unchanged.
 *
 * <p>SLF4J's own classes are never rewritten here, so a backend's internal MDC calls are not
 * counted as the user's.
 */
final class MdcWeaver implements AsmVisitorWrapper {

    /** The internal name of the class every MDC call site names as its owner. */
    static final String OWNER = "org/slf4j/MDC";

    /** The class holding the hooks, resolved in the weaving class loader. */
    static final String HOOKS = "se.deversity.asynctest.AgentContextHooks";

    /** The dotted package prefix of SLF4J, whose own classes this leaves alone. */
    static final String SLF4J_PACKAGE = "org.slf4j.";

    /** The hook a read lands in, given the key. */
    static final String READ = "mdcRead";

    /** The hook a put or remove lands in, given the key. */
    static final String WRITTEN = "mdcWritten";

    /** The hook a clear or setContextMap lands in. */
    static final String REPLACED = "mdcReplaced";

    /** A call that is not an MDC call this weaver follows. */
    static final int NONE = -1;
    /** An MDC call that replaces the whole map, given no key. */
    static final int WHOLE_MAP = 0;
    /** An MDC call whose key is the top of the stack. */
    static final int KEY_ON_TOP = 1;
    /** An MDC call whose key is under its value. */
    static final int KEY_UNDER_VALUE = 2;

    private static final String STRING = "Ljava/lang/String;";
    private static final String GET = "(" + STRING + ")" + STRING;
    private static final String REMOVE = "(" + STRING + ")V";
    private static final String PUT_PREFIX = "(" + STRING + STRING + ")";
    private static final String CLEAR = "()V";
    private static final String SET_CONTEXT_MAP = "(Ljava/util/Map;)V";

    private final String hookOwner;

    private MdcWeaver(String hookOwner) {
        this.hookOwner = hookOwner;
    }

    /**
     * {@return the weaver, calling the hooks on {@code hooks}}
     *
     * @param hooks the class holding the hooks, resolved in the weaving class loader; one missing
     *              them is a version skew between agent and library, refused here rather than
     *              woven into a call that would fail inside user code
     */
    static MdcWeaver of(Class<?> hooks) {
        try {
            hooks.getMethod(READ, String.class);
            hooks.getMethod(WRITTEN, String.class);
            hooks.getMethod(REPLACED);
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException("no MDC hooks on " + hooks.getName()
                    + "; agent and library versions disagree", e);
        }
        return new MdcWeaver(Type.getInternalName(hooks));
    }

    /**
     * {@return how a call site is woven: {@link #NONE}, {@link #WHOLE_MAP}, {@link #KEY_ON_TOP} or
     * {@link #KEY_UNDER_VALUE}}
     */
    static int shape(int opcode, String owner, String name, String descriptor) {
        if (opcode != Opcodes.INVOKESTATIC || !OWNER.equals(owner)) {
            return NONE;
        }
        return switch (name) {
            case "get" -> GET.equals(descriptor) ? KEY_ON_TOP : NONE;
            case "remove" -> REMOVE.equals(descriptor) ? KEY_ON_TOP : NONE;
            case "put", "putCloseable" -> descriptor.startsWith(PUT_PREFIX) ? KEY_UNDER_VALUE : NONE;
            case "clear" -> CLEAR.equals(descriptor) ? WHOLE_MAP : NONE;
            case "setContextMap" -> SET_CONTEXT_MAP.equals(descriptor) ? WHOLE_MAP : NONE;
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
        if (instrumentedType.getName().startsWith(SLF4J_PACKAGE)) {
            return classVisitor;
        }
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
                        if (shape == WHOLE_MAP) {
                            super.visitMethodInsn(Opcodes.INVOKESTATIC, hookOwner, REPLACED, "()V", false);
                        } else if (shape != NONE) {
                            if (shape == KEY_ON_TOP) {
                                super.visitInsn(Opcodes.DUP);
                            } else {
                                super.visitInsn(Opcodes.DUP2);
                                super.visitInsn(Opcodes.POP);
                            }
                            String hook = "get".equals(method) ? READ : WRITTEN;
                            super.visitMethodInsn(Opcodes.INVOKESTATIC, hookOwner, hook, "(" + STRING + ")V", false);
                        }
                        super.visitMethodInsn(opcode, owner, method, desc, isInterface);
                    }
                };
            }
        };
    }
}
