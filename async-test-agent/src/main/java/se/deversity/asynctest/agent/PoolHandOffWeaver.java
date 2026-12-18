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
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import net.bytebuddy.jar.asm.Type;
import net.bytebuddy.matcher.ElementMatchers;
import net.bytebuddy.pool.TypePool;
import org.jspecify.annotations.Nullable;

/**
 * Tells the library when an object goes back into a commons-pool2 {@code GenericObjectPool},
 * {@code GenericKeyedObjectPool} or {@code SoftReferenceObjectPool} and when one comes out, in the
 * agent's default mode (#2057, #2121), whether the call is typed by the class or by the
 * {@code ObjectPool} or {@code KeyedObjectPool} interface or {@code BaseObjectPool}.
 *
 * <p>{@link FieldAccessWeaver} weaves these two call sites whenever it runs, which is with
 * {@code fields=true}, {@code collections=true} or {@code arrays=true} (#1983). The default mode
 * weaves only accessors, so an object a pool lent to one thread after another, Jedis's
 * {@code JedisPool} connection, was reported as written by several threads with no order. This
 * weaves those two calls, the entry of a factory's borrow-side callbacks and the entry of a
 * {@code borrowObject} override, nothing else, and the agent applies it only where
 * {@code FieldAccessWeaver} does not run, so nothing is woven twice.
 *
 * <p>Before a {@code returnObject} it inserts a copy of the object and the pool
 * ({@link #offerReturned}) and a call of {@code ownershipOffered(Object, Object)}; before a {@code borrowObject} a copy of the pool under
 * the call's argument ({@link #copyPoolUnderBorrowArguments}), and after it {@code DUP_X1},
 * {@code SWAP} and a call of {@code ownershipTakenFromPoolClass(Object, Object)}, which records nothing
 * when the call ran a marked override ({@link #borrowOverride}, #2209): the sequences
 * {@code FieldAccessWeaver} inserts. A call typed by an interface or the base class calls
 * {@code ownershipOfferedToPool} and {@code ownershipTakenFromPool} instead, which record only when
 * the library confirms the pool's class ({@link #confirmsAtRun}). Each
 * leaves the stack as it found it and adds no branch, so frames stay valid and only
 * {@code maxStack} grows. A class with none of them is passed through unchanged. A type
 * initializer is not visited: a pool is not borrowed from while its class initializes.
 *
 * <p>Both weavers also tell the library when a factory's {@code activateObject} or
 * {@code validateObject} is entered ({@link #factoryCallback}, #2208).
 */
final class PoolHandOffWeaver {

    /** Internal name of the telemetry sink the woven calls target. */
    private static final String REGISTRY = "se/deversity/asynctest/telemetry/TelemetryRegistry";

    private static final String HOOK_DESCRIPTOR = "(Ljava/lang/Object;Ljava/lang/Object;)V";

    /** The weaving, for every method of a matched type; {@code maxStack} recomputed. */
    static final AsmVisitorWrapper INSTANCE = new EveryMethod();

    /**
     * Weaves every method of the class file. {@code ForDeclaredMethods} leaves out synthetic methods,
     * and those matter three times: a pool calls a keyed factory through the bridge javac adds for a
     * key narrower than {@code Object} (#2208), a call typed by the pool class reaches an override
     * through one, and the {@code super} call of an override that times its borrows may sit in the body
     * of a lambda (#2209 review).
     */
    private static final class EveryMethod implements AsmVisitorWrapper {

        @Override
        public int mergeWriter(int flags) {
            return flags | ClassWriter.COMPUTE_MAXS;
        }

        @Override
        public int mergeReader(int flags) {
            return flags;
        }

        @Override
        public ClassVisitor wrap(TypeDescription instrumentedType, ClassVisitor classVisitor,
                                 Implementation.Context implementationContext, TypePool typePool,
                                 FieldList<FieldDescription.InDefinedShape> fields, MethodList<?> methods,
                                 int writerFlags, int readerFlags) {
            return new ClassVisitor(Opcodes.ASM9, classVisitor) {

                private @Nullable String superClass;

                @Override
                public void visit(int version, int access, String name, String signature, String superName,
                                  String[] interfaces) {
                    superClass = superName;
                    super.visit(version, access, name, signature, superName, interfaces);
                }

                @Override
                public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
                                                 String[] exceptions) {
                    boolean staticMethod = (access & Opcodes.ACC_STATIC) != 0;
                    MethodVisitor method = super.visitMethod(access, name, descriptor, signature, exceptions);
                    if ("<clinit>".equals(name)) {
                        return method;
                    }
                    MethodVisitor entered = factoryCallback(
                            borrowOverride(method, staticMethod, superClass, name, descriptor, typePool),
                            staticMethod, name, descriptor);
                    return handOffs(borrowStarts(entered, access), typePool);
                }
            };
        }
    }

    private PoolHandOffWeaver() {
    }

    /** The {@code borrowObject} forms that lend an object: no wait, a {@code Duration}, milliseconds (#2058). */
    private static final String BORROW_NAME = "borrowObject";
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
    // Types a call may name that can reach any implementation: their offer and take go to the
    // hooks that confirm the pool's class at run time (#2121).
    private static final String POOL_INTERFACE = "/pool2/ObjectPool";
    private static final String KEYED_POOL_INTERFACE = "/pool2/KeyedObjectPool";
    private static final String BASE_POOL = "/pool2/BaseObjectPool";

    /**
     * What {@link #poolKind} found: not a pool, the generic pool (three borrow forms), the soft
     * reference pool (an untimed borrow only), the keyed pool, or a type that may reach any
     * implementation: {@code ANY} for {@code ObjectPool} and {@code BaseObjectPool},
     * {@code ANY_KEYED} for {@code KeyedObjectPool} (#2121).
     */
    private enum Kind { NONE, GENERIC, SOFT, KEYED, ANY, ANY_KEYED }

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
     * does (#2058). The soft reference pool has the untimed borrow only. A call typed by the
     * {@code ObjectPool} or {@code KeyedObjectPool} interface ({@code INVOKEINTERFACE}), or by
     * {@code BaseObjectPool}, is recognised in its untimed forms, which are all those types declare,
     * and {@link #confirmsAtRun} says so (#2121).
     *
     * <p>The generic pools keep idle objects in a {@code LinkedBlockingDeque}, one per key for the
     * keyed pool, and the soft reference pool lends and takes back under its own monitor, so a
     * returned object reaches the next borrower through a lock, and an object out on loan is in no
     * one else's hands (#1983, #2121). Jedis's {@code JedisPool} reaches it through a superclass
     * call, so {@code INVOKESPECIAL} counts as well as {@code INVOKEVIRTUAL}. Recognised by the tail
     * of the owner's name, as shaded copies keep it, or, with a {@code typePool}, by the tail of a
     * superclass's: javac names a subclass as the owner of a call typed by it (#2121), unless the
     * subclass declares the method itself. A call typed by the interfaces or the base class may
     * reach an implementation that orders nothing, so its offer and take go to hooks that record
     * nothing unless the library confirms the pool's class; a sub-interface of {@code ObjectPool} is
     * not resolved.
     *
     * @param typePool the pool to resolve a subclass owner through, or {@code null} to match by name only
     */
    static boolean isPoolCall(int opcode, String owner, String name, String descriptor,
                              boolean returning, @Nullable TypePool typePool) {
        if ((opcode != Opcodes.INVOKEVIRTUAL && opcode != Opcodes.INVOKESPECIAL
                        && opcode != Opcodes.INVOKEINTERFACE)
                || !(returning ? "returnObject" : BORROW_NAME).equals(name)) {
            return false;
        }
        Kind kind = poolKind(owner, name, descriptor, typePool);
        boolean viaInterface = opcode == Opcodes.INVOKEINTERFACE;
        if (viaInterface != isInterface(owner, kind)) {
            return false; // only the two interfaces are called through INVOKEINTERFACE
        }
        return switch (kind) {
            case ANY_KEYED -> returning ? RETURN_KEYED.equals(descriptor) : BORROW_KEYED.equals(descriptor);
            case KEYED -> returning
                    ? RETURN_KEYED.equals(descriptor)
                    : BORROW_KEYED.equals(descriptor) || BORROW_KEYED_DURATION.equals(descriptor)
                            || BORROW_KEYED_MILLIS.equals(descriptor);
            case GENERIC -> returning
                    ? RETURN.equals(descriptor)
                    : BORROW.equals(descriptor) || BORROW_DURATION.equals(descriptor)
                            || BORROW_MILLIS.equals(descriptor);
            // The soft reference pool and the interface types declare the untimed borrow only.
            case SOFT, ANY -> returning ? RETURN.equals(descriptor) : BORROW.equals(descriptor);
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
        if (owner.endsWith(POOL_INTERFACE) || owner.endsWith(BASE_POOL)) {
            return Kind.ANY;
        }
        if (owner.endsWith(KEYED_POOL_INTERFACE)) {
            return Kind.ANY_KEYED;
        }
        return owner.endsWith(KEYED_POOL) ? Kind.KEYED : Kind.NONE;
    }

    private static boolean isInterface(String owner, Kind kind) {
        return kind == Kind.ANY_KEYED || (kind == Kind.ANY && owner.endsWith(POOL_INTERFACE));
    }

    /**
     * {@return whether a call {@link #isPoolCall} recognised must have its pool's class confirmed
     * at run time} True for a call typed by {@code ObjectPool}, {@code KeyedObjectPool} or
     * {@code BaseObjectPool}, or a subclass of the last, whose offer and take go to
     * {@code ownershipOfferedToPool} and {@code ownershipTakenFromPool} (#2121).
     *
     * @param typePool the pool to resolve a subclass owner through, or {@code null} to match by name only
     */
    static boolean confirmsAtRun(String owner, String name, String descriptor, @Nullable TypePool typePool) {
        Kind kind = poolKind(owner, name, descriptor, typePool);
        return kind == Kind.ANY || kind == Kind.ANY_KEYED;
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
        offerReturned(next, descriptor, false);
    }

    /**
     * {@link #offerReturned(MethodVisitor, String)}, to {@code ownershipOfferedToPool} when
     * {@code confirm} (#2121).
     *
     * @param next       the visitor the instructions go to, the one the call goes to after them
     * @param descriptor the return's descriptor
     * @param confirm    whether the pool's class must be confirmed at run time
     */
    static void offerReturned(MethodVisitor next, String descriptor, boolean confirm) {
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
        next.visitMethodInsn(Opcodes.INVOKESTATIC, REGISTRY,
                confirm ? "ownershipOfferedToPool" : "ownershipOffered", HOOK_DESCRIPTOR, false);
    }

    /**
     * {@return {@code delegate}, with a call of {@code poolBorrowStarting()} before every call and method
     * reference named {@code borrowObject}} (#2209) It takes and leaves nothing. An override entered before
     * it is then no longer taken for one that lends by itself: the borrow it makes may be the pool's, and
     * only some of those are woven. One typed by a class between that declares the method is not, nor is a
     * method reference; after either, the call that reached the override records the take, as it always did.
     *
     * <p>The virtual call in a bridge is left out. It reaches the override the bridge stands for, which is
     * the same call still, and the bridge is where the mark was made: a pool's {@code borrowObject} returns
     * {@code Object}, so an override that names its type has one.
     *
     * @param delegate the visitor the method's instructions go to
     * @param access   the method's access flags
     */
    static MethodVisitor borrowStarts(MethodVisitor delegate, int access) {
        boolean bridge = (access & Opcodes.ACC_BRIDGE) != 0;
        return new MethodVisitor(Opcodes.ASM9, delegate) {
            @Override
            public void visitMethodInsn(int opcode, String owner, String name, String desc, boolean isInterface) {
                if (BORROW_NAME.equals(name) && !(bridge && opcode == Opcodes.INVOKEVIRTUAL)) {
                    borrowStarting();
                }
                super.visitMethodInsn(opcode, owner, name, desc, isInterface);
            }

            @Override
            public void visitInvokeDynamicInsn(String name, String desc, Handle bootstrap, Object... arguments) {
                for (Object argument : arguments) {
                    if (argument instanceof Handle handle && BORROW_NAME.equals(handle.getName())) {
                        borrowStarting();
                        break;
                    }
                }
                super.visitInvokeDynamicInsn(name, desc, bootstrap, arguments);
            }

            private void borrowStarting() {
                super.visitMethodInsn(Opcodes.INVOKESTATIC, REGISTRY, "poolBorrowStarting", "()V", false);
            }
        };
    }

    /**
     * Inserts, after a {@code borrowObject} whose pool {@link #copyPoolUnderBorrowArguments} copied,
     * the take: {@code [pool, taken] -> DUP_X1, SWAP -> [taken, taken, pool]} and a call of the take
     * hook, which leaves {@code [taken]}.
     *
     * <p>The hook is {@code ownershipTakenFromPool} when {@code confirm}, else
     * {@code ownershipTakenFromPoolClass}. That goes for a {@code super} call as well: commons-pool2's own
     * {@code borrowObject()} calls {@code borrowObject(Duration)}, which the receiver may override (#2209
     * review).
     *
     * @param next    the visitor the instructions go to
     * @param confirm whether the pool's class must be confirmed at run time
     */
    static void takeBorrowed(MethodVisitor next, boolean confirm) {
        next.visitInsn(Opcodes.DUP_X1);
        next.visitInsn(Opcodes.SWAP);
        next.visitMethodInsn(Opcodes.INVOKESTATIC, REGISTRY,
                confirm ? "ownershipTakenFromPool" : "ownershipTakenFromPoolClass", HOOK_DESCRIPTOR, false);
    }

    /**
     * {@return {@code delegate}, with a call of {@code poolBorrowOverridden(Object)} on {@code this} as
     * the first thing the method does when it overrides a trusted pool's {@code borrowObject}, else
     * {@code delegate} itself} (#2209)
     *
     * <p>A call typed by the pool class names the pool's method and may run this one. If this one lends
     * by itself nothing orders the hand-off and the outer call must not either, which the library is told
     * here. If it passes the call on, the mark is dropped ahead of the borrow it makes
     * ({@link #borrowStarts}) and the outer call records the take. An override above a class that
     * declares the same method is left unmarked.
     *
     * @param delegate     the visitor the method's instructions go to
     * @param staticMethod whether the method is static, which no override is
     * @param superClass   the internal name of the superclass of the class being woven
     * @param name         the method's name
     * @param descriptor   the method's descriptor
     * @param typePool     the pool to resolve the superclass through
     */
    static MethodVisitor borrowOverride(MethodVisitor delegate, boolean staticMethod, @Nullable String superClass,
                                        String name, String descriptor, TypePool typePool) {
        if (staticMethod || superClass == null
                || !isPoolCall(Opcodes.INVOKESPECIAL, superClass, name, descriptor, false, typePool)
                || confirmsAtRun(superClass, name, descriptor, typePool)) {
            return delegate;
        }
        return new MethodVisitor(Opcodes.ASM9, delegate) {
            @Override
            public void visitCode() {
                super.visitCode();
                super.visitVarInsn(Opcodes.ALOAD, 0);
                super.visitMethodInsn(Opcodes.INVOKESTATIC, REGISTRY, "poolBorrowOverridden",
                        "(Ljava/lang/Object;)V", false);
            }
        };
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

    /** The tail of the wrapper a pool hands its factory's callbacks, shaded and repackaged copies included. */
    private static final String POOLED_OBJECT = "/pool2/PooledObject";

    /**
     * {@return {@code delegate}, with a call of {@code poolCallbackEntered(Object)} on the wrapper as
     * the first thing the method does when it is a factory's {@code activateObject} or
     * {@code validateObject}, else {@code delegate} itself} (#2208)
     *
     * <p>A pool calls both on the borrowing thread inside {@code borrowObject}, after its idle deque
     * handed the object over and before the woven call site's take, so what they access would be
     * stamped ahead of the acquire. The inserted {@code ALOAD} and {@code INVOKESTATIC} leave the
     * stack empty as it was and add no branch; the library asks the stack whether a pool's
     * {@code borrowObject} made the call.
     *
     * @param delegate     the visitor the method's instructions go to
     * @param staticMethod whether the method is static, which no callback is
     * @param name         the method's name
     * @param descriptor   the method's descriptor
     */
    static MethodVisitor factoryCallback(MethodVisitor delegate, boolean staticMethod, String name, String descriptor) {
        int wrapper = staticMethod ? -1 : callbackWrapper(name, descriptor);
        if (wrapper < 0) {
            return delegate;
        }
        return new MethodVisitor(Opcodes.ASM9, delegate) {
            @Override
            public void visitCode() {
                super.visitCode();
                super.visitVarInsn(Opcodes.ALOAD, wrapper);
                super.visitMethodInsn(Opcodes.INVOKESTATIC, REGISTRY, "poolCallbackEntered",
                        "(Ljava/lang/Object;)V", false);
            }
        };
    }

    /**
     * {@return the local variable holding the {@code PooledObject} of a factory's
     * {@code activateObject} or {@code validateObject}, or -1 when this is neither} The wrapper is
     * the only argument, or follows a keyed factory's key, whatever type the key is declared as.
     */
    static int callbackWrapper(String name, String descriptor) {
        // The name first: this is asked of every method of every woven class.
        int result = "activateObject".equals(name) ? Type.VOID : "validateObject".equals(name) ? Type.BOOLEAN : -1;
        if (result < 0 || Type.getReturnType(descriptor).getSort() != result) {
            return -1;
        }
        Type[] arguments = Type.getArgumentTypes(descriptor);
        boolean keyed = arguments.length == 2
                && (arguments[0].getSort() == Type.OBJECT || arguments[0].getSort() == Type.ARRAY);
        if (arguments.length != 1 && !keyed) {
            return -1;
        }
        Type last = arguments[arguments.length - 1];
        return last.getSort() == Type.OBJECT && last.getInternalName().endsWith(POOLED_OBJECT)
                ? arguments.length : -1;
    }

    /** {@return {@code delegate} with the two pool calls woven} */
    private static MethodVisitor handOffs(MethodVisitor delegate, TypePool typePool) {
        return new MethodVisitor(Opcodes.ASM9, delegate) {
            @Override
            public void visitMethodInsn(int opcode, String owner, String name, String desc,
                                        boolean isInterface) {
                boolean returning = isPoolCall(opcode, owner, name, desc, true, typePool);
                boolean borrowing = !returning && isPoolCall(opcode, owner, name, desc, false, typePool);
                boolean confirm = (returning || borrowing) && confirmsAtRun(owner, name, desc, typePool);
                if (returning) {
                    // [pool, (key,) object] -> call of ownershipOffered(object, pool) -> as it was
                    offerReturned(getDelegate(), desc, confirm);
                }
                if (borrowing) {
                    // A copy of the pool waits under the call for the take to name it.
                    copyPoolUnderBorrowArguments(getDelegate(), desc);
                }
                super.visitMethodInsn(opcode, owner, name, desc, isInterface);
                if (borrowing) {
                    // [pool, taken] -> [taken, taken, pool] -> call -> [taken]
                    takeBorrowed(getDelegate(), confirm);
                }
            }
        };
    }
}
