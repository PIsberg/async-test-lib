package se.deversity.asynctest.agent;

import net.bytebuddy.asm.AsmVisitorWrapper;
import net.bytebuddy.jar.asm.ClassWriter;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import net.bytebuddy.matcher.ElementMatchers;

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
 * {@code ownershipOffered(Object, Object)}; before a {@code borrowObject} a copy of the pool under
 * the call's argument ({@link #copyPoolUnderBorrowArguments}), and after it {@code DUP_X1},
 * {@code SWAP} and a call of {@code ownershipTaken(Object, Object)}: the sequences
 * {@code FieldAccessWeaver} inserts. Each
 * leaves the stack as it found it and adds no branch, so frames stay valid and only
 * {@code maxStack} grows. A class with neither call is passed through unchanged. A type
 * initializer is not visited: a pool is not borrowed from while its class initializes.
 */
final class PoolHandOffWeaver {

    /** Internal name of the telemetry sink the woven calls target. */
    private static final String REGISTRY = "se/deversity/asynctest/telemetry/TelemetryRegistry";

    private static final String HOOK_DESCRIPTOR = "(Ljava/lang/Object;Ljava/lang/Object;)V";

    /** The weaving, for every declared method of a matched type; {@code maxStack} recomputed. */
    static final AsmVisitorWrapper INSTANCE = new AsmVisitorWrapper.ForDeclaredMethods()
            .writerFlags(ClassWriter.COMPUTE_MAXS)
            .invokable(ElementMatchers.any(),
                    (type, method, delegate, context, pool, writerFlags, readerFlags) -> handOffs(delegate));

    private PoolHandOffWeaver() {
    }

    /** The {@code borrowObject} forms that lend an object: no wait, a {@code Duration}, milliseconds (#2058). */
    private static final String BORROW = "()Ljava/lang/Object;";
    private static final String BORROW_DURATION = "(Ljava/time/Duration;)Ljava/lang/Object;";
    private static final String BORROW_MILLIS = "(J)Ljava/lang/Object;";

    /**
     * {@return whether this is a {@code returnObject} ({@code returning}) or a
     * {@code borrowObject} on a commons-pool2 {@code GenericObjectPool}}
     *
     * <p>A borrow is any of the three forms: no argument, a {@code Duration} wait, or a wait in
     * milliseconds. The two timed ones lend an object exactly as the untimed one does (#2058). A
     * keyed pool and an {@code ObjectPool} interface call are not recognised.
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
                : "borrowObject".equals(name) && (BORROW.equals(descriptor)
                        || BORROW_DURATION.equals(descriptor) || BORROW_MILLIS.equals(descriptor));
    }

    /**
     * Puts a copy of the pool under the arguments of a {@code borrowObject} that
     * {@link #isPoolCall} recognised, for the take after the call to name it.
     *
     * <p>Stack-neutral but for that copy, and branch-free:
     * <ul>
     *   <li>{@code ()}: {@code [pool] -> DUP -> [pool, pool]};</li>
     *   <li>{@code (Duration)}: {@code [pool, wait] -> SWAP, DUP_X1, SWAP -> [pool, pool, wait]};</li>
     *   <li>{@code (long)}, two slots: {@code [pool, wait] -> DUP2_X1, POP2 -> [wait, pool] -> DUP,
     *       DUP2_X2, POP2 -> [pool, pool, wait]}.</li>
     * </ul>
     *
     * @param next       the visitor the instructions go to, the one the call goes to after them
     * @param descriptor the borrow's descriptor
     */
    static void copyPoolUnderBorrowArguments(MethodVisitor next, String descriptor) {
        if (BORROW_DURATION.equals(descriptor)) {
            next.visitInsn(Opcodes.SWAP);
            next.visitInsn(Opcodes.DUP_X1);
            next.visitInsn(Opcodes.SWAP);
        } else if (BORROW_MILLIS.equals(descriptor)) {
            next.visitInsn(Opcodes.DUP2_X1);
            next.visitInsn(Opcodes.POP2);
            next.visitInsn(Opcodes.DUP);
            next.visitInsn(Opcodes.DUP2_X2);
            next.visitInsn(Opcodes.POP2);
        } else if (BORROW.equals(descriptor)) {
            next.visitInsn(Opcodes.DUP);
        } else {
            // A form isPoolCall accepts with no shuffle here would leave a stack the verifier
            // rejects, and a retransformed class that fails verification stays unwoven quietly.
            throw new IllegalArgumentException("not a borrowObject form this weaver copies under: " + descriptor);
        }
    }

    /** {@return {@code delegate} with the two pool calls woven} */
    private static MethodVisitor handOffs(MethodVisitor delegate) {
        return new MethodVisitor(Opcodes.ASM9, delegate) {
            @Override
            public void visitMethodInsn(int opcode, String owner, String name, String desc,
                                        boolean isInterface) {
                boolean returning = isPoolCall(opcode, owner, name, desc, true);
                boolean borrowing = isPoolCall(opcode, owner, name, desc, false);
                if (returning) {
                    // [pool, object] -> [pool, object, object, pool] -> call -> [pool, object]
                    super.visitInsn(Opcodes.DUP2);
                    super.visitInsn(Opcodes.SWAP);
                    super.visitMethodInsn(Opcodes.INVOKESTATIC, REGISTRY, "ownershipOffered",
                            HOOK_DESCRIPTOR, false);
                }
                if (borrowing) {
                    // A copy of the pool waits under the call for the take to name it.
                    copyPoolUnderBorrowArguments(getDelegate(), desc);
                }
                super.visitMethodInsn(opcode, owner, name, desc, isInterface);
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
}
