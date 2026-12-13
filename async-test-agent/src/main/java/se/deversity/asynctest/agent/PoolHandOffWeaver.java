package se.deversity.asynctest.agent;

import net.bytebuddy.asm.AsmVisitorWrapper;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.jar.asm.ClassWriter;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import net.bytebuddy.matcher.ElementMatchers;
import net.bytebuddy.pool.TypePool;
import org.jspecify.annotations.Nullable;

/**
 * Tells the library when an object goes back into a commons-pool2 {@code GenericObjectPool},
 * {@code GenericKeyedObjectPool} or {@code SoftReferenceObjectPool} and when one comes out, in the
 * agent's default mode (#2057, #2121).
 *
 * <p>{@link FieldAccessWeaver} weaves these two call sites whenever it runs, which is with
 * {@code fields=true}, {@code collections=true} or {@code arrays=true} (#1983). The default mode
 * weaves only accessors, so an object a pool lent to one thread after another, Jedis's
 * {@code JedisPool} connection, was reported as written by several threads with no order. This
 * weaves those two calls and nothing else, and the agent applies it only where
 * {@code FieldAccessWeaver} does not run, so no call site is woven twice.
 *
 * <p>Before a {@code returnObject} it inserts a copy of the object and the pool
 * ({@link #offerReturned}) and a call of {@code ownershipOffered(Object, Object)}; before a {@code borrowObject} a copy of the pool under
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
                    (type, method, delegate, context, pool, writerFlags, readerFlags) -> handOffs(delegate, pool));

    private PoolHandOffWeaver() {
    }

    /** The {@code borrowObject} forms that lend an object: no wait, a {@code Duration}, milliseconds (#2058). */
    private static final String BORROW = "()Ljava/lang/Object;";
    private static final String BORROW_DURATION = "(Ljava/time/Duration;)Ljava/lang/Object;";
    private static final String BORROW_MILLIS = "(J)Ljava/lang/Object;";
    private static final String RETURN = "(Ljava/lang/Object;)V";

    /** The same forms on a keyed pool, the key first (#2121). */
    private static final String BORROW_KEYED = "(Ljava/lang/Object;)Ljava/lang/Object;";
    private static final String BORROW_KEYED_DURATION = "(Ljava/lang/Object;Ljava/time/Duration;)Ljava/lang/Object;";
    private static final String BORROW_KEYED_MILLIS = "(Ljava/lang/Object;J)Ljava/lang/Object;";
    private static final String RETURN_KEYED = "(Ljava/lang/Object;Ljava/lang/Object;)V";

    /**
     * The tails of the pools' names, matching HappensBefore's class test: shaded copies keep them,
     * and so does Tomcat's repackaged copy, {@code org/apache/tomcat/dbcp/pool2/impl}, which has no
     * {@code commons} segment (#2140).
     */
    private static final String GENERIC_POOL = "/pool2/impl/GenericObjectPool";
    private static final String SOFT_POOL = "/pool2/impl/SoftReferenceObjectPool";
    private static final String KEYED_POOL = "/pool2/impl/GenericKeyedObjectPool";

    /**
     * What {@link #poolKind} found: not a pool, the generic pool (three borrow forms), the soft
     * reference pool (an untimed borrow only), the keyed pool.
     */
    private enum Kind { NONE, GENERIC, SOFT, KEYED }

    /**
     * {@return whether this is a {@code returnObject} ({@code returning}) or a
     * {@code borrowObject} on a commons-pool2 pool, the owner named as the pool}
     *
     * @see #isPoolCall(int, String, String, String, boolean, TypePool)
     */
    static boolean isPoolCall(int opcode, String owner, String name, String descriptor,
                              boolean returning) {
        return isPoolCall(opcode, owner, name, descriptor, returning, null);
    }

    /**
     * {@return whether this is a {@code returnObject} ({@code returning}) or a
     * {@code borrowObject} on a commons-pool2 {@code GenericObjectPool},
     * {@code SoftReferenceObjectPool} or {@code GenericKeyedObjectPool}}
     *
     * <p>A borrow on the generic pools is any of the three forms: no argument, a {@code Duration}
     * wait, or a wait in milliseconds, after the key on the keyed pool (whose {@code Duration} form
     * exists from commons-pool2 2.13.0). The two timed ones lend an object exactly as the untimed one
     * does (#2058). The soft reference pool has the untimed borrow only. An {@code ObjectPool} or {@code KeyedObjectPool} interface call is
     * not recognised.
     *
     * <p>The generic pools keep idle objects in a {@code LinkedBlockingDeque}, one per key for the
     * keyed pool, and the soft reference pool lends and takes back under its own monitor, so a
     * returned object reaches the next borrower through a lock, and an object out on loan is in no
     * one else's hands (#1983, #2121). Jedis's {@code JedisPool} reaches it through a superclass
     * call, so {@code INVOKESPECIAL} counts as well as {@code INVOKEVIRTUAL}. Recognised by the tail
     * of the owner's name, as shaded copies keep it, or, with a {@code typePool}, by the tail of a
     * superclass's: javac names a subclass as the owner of a call typed by it (#2121), unless the
     * subclass declares the method itself. Only for the concrete classes: a call typed by the
     * {@code ObjectPool} interface may reach an implementation that orders nothing, and while the
     * library confirms the pool's class again before it draws the happens-before edge, it records the
     * take without asking.
     *
     * @param typePool the pool to resolve a subclass owner through, or {@code null} to match by name only
     */
    static boolean isPoolCall(int opcode, String owner, String name, String descriptor,
                              boolean returning, @Nullable TypePool typePool) {
        if ((opcode != Opcodes.INVOKEVIRTUAL && opcode != Opcodes.INVOKESPECIAL)
                || !(returning ? "returnObject" : "borrowObject").equals(name)) {
            return false;
        }
        Kind kind = poolKind(owner, name, descriptor, typePool);
        return switch (kind) {
            case KEYED -> returning
                    ? RETURN_KEYED.equals(descriptor)
                    : BORROW_KEYED.equals(descriptor) || BORROW_KEYED_DURATION.equals(descriptor)
                            || BORROW_KEYED_MILLIS.equals(descriptor);
            case GENERIC -> returning
                    ? RETURN.equals(descriptor)
                    : BORROW.equals(descriptor) || BORROW_DURATION.equals(descriptor)
                            || BORROW_MILLIS.equals(descriptor);
            case SOFT -> returning ? RETURN.equals(descriptor) : BORROW.equals(descriptor);
            case NONE -> false;
        };
    }

    /**
     * {@return the kind of pool {@code owner} is by its own name, or by a superclass's through
     * {@code typePool}} A subclass that declares the called method itself, an override that may
     * lend without the pool's lock, is no pool for that call (#2121 review). The walk follows
     * erasures only, so a malformed generic signature in the hierarchy is never resolved, and stops
     * at the first {@code java/} class, where no pool is.
     */
    private static Kind poolKind(String owner, String name, String descriptor, @Nullable TypePool typePool) {
        Kind kind = kindByName(owner);
        if (kind != Kind.NONE || typePool == null || owner.startsWith("java/") || owner.startsWith("[")) {
            return kind;
        }
        try {
            TypeDescription type = typePool.describe(owner.replace('/', '.')).resolve();
            for (int depth = 0; depth < 32; depth++) {
                kind = kindByName(type.getInternalName());
                if (kind != Kind.NONE) {
                    return kind;
                }
                if (!type.getDeclaredMethods().filter(ElementMatchers.named(name)
                        .and(ElementMatchers.hasDescriptor(descriptor))).isEmpty()) {
                    return Kind.NONE;
                }
                TypeDescription.Generic superClass = type.getSuperClass();
                if (superClass == null) {
                    return Kind.NONE;
                }
                type = superClass.asErasure();
                if (type.getInternalName().startsWith("java/")) {
                    return Kind.NONE;
                }
            }
        } catch (RuntimeException | LinkageError unreadable) { // NOPMD AvoidCatchingGenericException - an owner the pool cannot read is not a pool
            return Kind.NONE;
        }
        return Kind.NONE;
    }

    private static Kind kindByName(String owner) {
        if (owner.endsWith(GENERIC_POOL)) {
            return Kind.GENERIC;
        }
        if (owner.endsWith(SOFT_POOL)) {
            return Kind.SOFT;
        }
        return owner.endsWith(KEYED_POOL) ? Kind.KEYED : Kind.NONE;
    }

    /**
     * Inserts, before a {@code returnObject} that {@link #isPoolCall} recognised, a call of
     * {@code ownershipOffered(object, pool)} that leaves the call's operands as it found them.
     *
     * <ul>
     *   <li>{@code (Object)}: {@code [pool, object] -> DUP2, SWAP -> [pool, object, object, pool]};</li>
     *   <li>{@code (Object, Object)}, keyed (#2121): {@code [pool, key, object] -> DUP2_X1, POP2 ->
     *       [key, object, pool] -> DUP_X2 -> [pool, key, object, pool] -> SWAP, DUP_X1, SWAP ->
     *       [pool, key, object, object, pool]};</li>
     * </ul>
     * and then the call, which takes the top two.
     *
     * @param next       the visitor the instructions go to, the one the call goes to after them
     * @param descriptor the return's descriptor
     */
    static void offerReturned(MethodVisitor next, String descriptor) {
        if (RETURN_KEYED.equals(descriptor)) {
            next.visitInsn(Opcodes.DUP2_X1);
            next.visitInsn(Opcodes.POP2);
            next.visitInsn(Opcodes.DUP_X2);
            next.visitInsn(Opcodes.SWAP);
            next.visitInsn(Opcodes.DUP_X1);
            next.visitInsn(Opcodes.SWAP);
        } else if (RETURN.equals(descriptor)) {
            next.visitInsn(Opcodes.DUP2);
            next.visitInsn(Opcodes.SWAP);
        } else {
            throw new IllegalArgumentException("not a returnObject form this weaver copies under: " + descriptor);
        }
        next.visitMethodInsn(Opcodes.INVOKESTATIC, REGISTRY, "ownershipOffered", HOOK_DESCRIPTOR, false);
    }

    /**
     * Puts a copy of the pool under the arguments of a {@code borrowObject} that
     * {@link #isPoolCall} recognised, for the take after the call to name it.
     *
     * <p>Stack-neutral but for that copy, and branch-free:
     * <ul>
     *   <li>{@code ()}: {@code [pool] -> DUP -> [pool, pool]};</li>
     *   <li>{@code (Duration)}, and keyed {@code (Object)}: {@code [pool, arg] -> SWAP, DUP_X1, SWAP
     *       -> [pool, pool, arg]};</li>
     *   <li>{@code (long)}, two slots: {@code [pool, wait] -> DUP2_X1, POP2 -> [wait, pool] -> DUP,
     *       DUP2_X2, POP2 -> [pool, pool, wait]};</li>
     *   <li>keyed {@code (Object, Duration)} (#2121): {@code [pool, key, wait] -> DUP2_X1, POP2 ->
     *       [key, wait, pool] -> DUP_X2, DUP_X2, POP -> [pool, pool, key, wait]};</li>
     *   <li>keyed {@code (Object, long)} (#2121), the wait two slots: {@code [pool, key, wait] ->
     *       DUP2_X2, POP2 -> [wait, pool, key] -> DUP2_X2, POP -> [pool, key, wait, pool] -> DUP_X2,
     *       POP -> [pool, key, pool, wait] -> DUP2_X2, POP2 -> [pool, wait, key, pool] -> SWAP ->
     *       [pool, wait, pool, key] -> DUP2_X2, POP2 -> [pool, pool, key, wait]}.</li>
     * </ul>
     *
     * @param next       the visitor the instructions go to, the one the call goes to after them
     * @param descriptor the borrow's descriptor
     */
    static void copyPoolUnderBorrowArguments(MethodVisitor next, String descriptor) {
        if (BORROW_DURATION.equals(descriptor) || BORROW_KEYED.equals(descriptor)) {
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
        } else if (BORROW_KEYED_DURATION.equals(descriptor)) {
            next.visitInsn(Opcodes.DUP2_X1);
            next.visitInsn(Opcodes.POP2);
            next.visitInsn(Opcodes.DUP_X2);
            next.visitInsn(Opcodes.DUP_X2);
            next.visitInsn(Opcodes.POP);
        } else if (BORROW_KEYED_MILLIS.equals(descriptor)) {
            next.visitInsn(Opcodes.DUP2_X2);
            next.visitInsn(Opcodes.POP2);
            next.visitInsn(Opcodes.DUP2_X2);
            next.visitInsn(Opcodes.POP);
            next.visitInsn(Opcodes.DUP_X2);
            next.visitInsn(Opcodes.POP);
            next.visitInsn(Opcodes.DUP2_X2);
            next.visitInsn(Opcodes.POP2);
            next.visitInsn(Opcodes.SWAP);
            next.visitInsn(Opcodes.DUP2_X2);
            next.visitInsn(Opcodes.POP2);
        } else {
            // A form isPoolCall accepts with no shuffle here would leave a stack the verifier
            // rejects, and a retransformed class that fails verification stays unwoven quietly.
            throw new IllegalArgumentException("not a borrowObject form this weaver copies under: " + descriptor);
        }
    }

    /** {@return {@code delegate} with the two pool calls woven} */
    private static MethodVisitor handOffs(MethodVisitor delegate, TypePool typePool) {
        return new MethodVisitor(Opcodes.ASM9, delegate) {
            @Override
            public void visitMethodInsn(int opcode, String owner, String name, String desc,
                                        boolean isInterface) {
                boolean returning = isPoolCall(opcode, owner, name, desc, true, typePool);
                boolean borrowing = !returning && isPoolCall(opcode, owner, name, desc, false, typePool);
                if (returning) {
                    // [pool, (key,) object] -> call of ownershipOffered(object, pool) -> as it was
                    offerReturned(getDelegate(), desc);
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
