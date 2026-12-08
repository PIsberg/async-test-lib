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
import net.bytebuddy.pool.TypePool;

/**
 * Tells the library when an object goes back into a commons-pool2 {@code GenericObjectPool} and
 * when one comes out, in the agent's default mode (#2057).
 *
 * <p>{@link FieldAccessWeaver} weaves these two call sites whenever it runs, which is with
 * {@code fields=true}, {@code collections=true} or {@code arrays=true} (#1983). The default mode
 * weaves only accessors, so an object a pool lent to one thread after another, Jedis's
 * {@code JedisPool} connection, was reported as written by several threads with no order. This
 * weaves those two calls and nothing else, and the agent applies it only where
 * {@code FieldAccessWeaver} does not run, so no call site is woven twice.
 *
 * <p>Before a {@code returnObject(Object)} it inserts {@code DUP2}, {@code SWAP} and a call of
 * {@code ownershipOffered(Object, Object)}; before a no-argument {@code borrowObject()} a
 * {@code DUP}, and after it {@code DUP_X1}, {@code SWAP} and a call of
 * {@code ownershipTaken(Object, Object)}: the sequences {@code FieldAccessWeaver} inserts. Each
 * leaves the stack as it found it and adds no branch, so frames stay valid and only
 * {@code maxStack} grows. A class with neither call is passed through unchanged.
 */
final class PoolHandOffWeaver implements AsmVisitorWrapper {

    /** Internal name of the telemetry sink the woven calls target. */
    private static final String REGISTRY = "se/deversity/asynctest/telemetry/TelemetryRegistry";

    private static final String HOOK_DESCRIPTOR = "(Ljava/lang/Object;Ljava/lang/Object;)V";

    static final PoolHandOffWeaver INSTANCE = new PoolHandOffWeaver();

    private PoolHandOffWeaver() {
    }

    /**
     * {@return whether this is a {@code returnObject} ({@code returning}) or a no-argument
     * {@code borrowObject} on a commons-pool2 {@code GenericObjectPool}}
     *
     * <p>The pool keeps idle objects in a {@code LinkedBlockingDeque}, so a returned object
     * reaches the next borrower through a lock, and an object out on loan is in no one else's
     * hands (#1983). Jedis's {@code JedisPool} reaches it through a superclass call, so
     * {@code INVOKESPECIAL} counts as well as {@code INVOKEVIRTUAL}. Recognised by the tail of
     * the owner's name, as shaded copies keep it, and only for the concrete class: a call typed
     * by the {@code ObjectPool} interface may reach an implementation that orders nothing, and
     * the library confirms the pool's class again before it orders anything.
     */
    static boolean isPoolCall(int opcode, String owner, String name, String descriptor,
                              boolean returning) {
        if (opcode != Opcodes.INVOKEVIRTUAL && opcode != Opcodes.INVOKESPECIAL
                || !owner.endsWith("commons/pool2/impl/GenericObjectPool")) {
            return false;
        }
        return returning
                ? "returnObject".equals(name) && "(Ljava/lang/Object;)V".equals(descriptor)
                : "borrowObject".equals(name) && "()Ljava/lang/Object;".equals(descriptor);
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
                        boolean returning = isPoolCall(opcode, owner, method, desc, true);
                        boolean borrowing = isPoolCall(opcode, owner, method, desc, false);
                        if (returning) {
                            // [pool, object] -> [pool, object, object, pool] -> call -> [pool, object]
                            super.visitInsn(Opcodes.DUP2);
                            super.visitInsn(Opcodes.SWAP);
                            super.visitMethodInsn(Opcodes.INVOKESTATIC, REGISTRY, "ownershipOffered",
                                    HOOK_DESCRIPTOR, false);
                        }
                        if (borrowing) {
                            // A copy of the pool waits under the call for the take to name it.
                            super.visitInsn(Opcodes.DUP);
                        }
                        super.visitMethodInsn(opcode, owner, method, desc, isInterface);
                        if (borrowing) {
                            // [pool, taken] -> [taken, taken, pool] -> call -> [taken]
                            super.visitInsn(Opcodes.DUP_X1);
                            super.visitInsn(Opcodes.SWAP);
                            super.visitMethodInsn(Opcodes.INVOKESTATIC, REGISTRY, "ownershipTaken",
                                    HOOK_DESCRIPTOR, false);
                        }
                    }
                };
            }
        };
    }
}
