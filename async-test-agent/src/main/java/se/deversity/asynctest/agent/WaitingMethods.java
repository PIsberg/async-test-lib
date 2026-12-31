package se.deversity.asynctest.agent;

import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.dynamic.ClassFileLocator;
import net.bytebuddy.jar.asm.ClassReader;
import net.bytebuddy.jar.asm.ClassVisitor;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import net.bytebuddy.pool.TypePool;

/**
 * Which methods wait, so that a loop around a call of one is known for a loop around a wait (#707).
 *
 * <p>State of the JVM and not of one weave: a class that is woven adds its waiting methods, and classes woven after it look
 * their calls up here.
 */
final class WaitingMethods {

    private WaitingMethods() {
    }

    /**
     * Methods that directly or indirectly invoke {@code Object.wait}, keyed as
     * {@code "ownerInternalName.nameDescriptor"}, so that a loop around a call into one of them
     * is recognised as a loop around a wait (#707).
     *
     * <p>Within one class the answer is exact: the monitor wrapper buffers every method before
     * emitting any of it, so a helper declared after its caller is still resolved. Across classes
     * it is best-effort in one direction only. An entry is added when the class that declares the
     * helper is woven, which helps callers woven afterwards and cannot help one woven before. The
     * name at the call site no longer decides it: {@link #WAITING_OWNERS_BY_SIGNATURE} resolves a
     * helper reached through a supertype or an interface (#709). What is left is weave order, and
     * it is silent: the loop goes unmarked, the wait reads as an {@code if}, and a correct bounded
     * poll can be reported. That is why {@code MISSED_SIGNAL} stays {@code PROMPT}.
     *
     * <p>It is never cleared, which is what lets it outlive one class's weave. It holds one string
     * per waiting method of every class woven in this JVM, so it grows with classes woven rather
     * than with anything a test does.
     */
    static final Set<String> KNOWN_WAITING_METHODS =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * The same methods indexed by { name + descriptor} alone, to the internal names of the
     * classes that declare them, so a call site can be matched against a type it is related to
     * rather than only the one it names (#709).
     *
     * <p>A call site carries the declared type, which is not where the wait has to be. A helper
     * inherited from a supertype is called under the subtype's name, and one reached through an
     * interface under the interface's, where no body exists at all. Both are resolved by asking
     * whether either type is assignable to the other, which covers the two directions with one
     * question. It stays a question about one signature: a sibling method on the same class that
     * does not wait is not made to wait by this.
     *
     * <p>Bounded like its sibling, by the waiting methods of the classes woven in this JVM.
     */
    static final Map<String, Set<String>> WAITING_OWNERS_BY_SIGNATURE =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * {@return whether a call site reaches a method already known to wait}
     *
     * <p>The exact name first, which is the common case and costs a set lookup. Failing that, the
     * same signature declared on a type related to the one the call site names (#709): a helper
     * inherited from a supertype is called under the subtype's name, and one reached through an
     * interface under a name with no body behind it at all. Asking whether either type is
     * assignable to the other answers both directions with one question.
     *
     * <p>Asked from two places that must agree: the buffering pass, which decides whether a
     * method waits and so whether its own callers do, and the emitting pass, which decides
     * whether a call is the one a loop is closing around. A rule applied in only one of them
     * would register a helper nobody marks, or mark a loop around a helper nobody registered.
     *
     * <p>{@code java.lang.Object} is excluded as the call site's type because every class is
     * assignable to it, so a single woven {@code toString} that happened to wait would make every
     * {@code Object.toString()} call read as a wait. A mark on a loop with no wait in it is not
     * harmless: the hook would attribute a back-edge to whatever that thread waited on last, and
     * spare a report that should have been made.
     *
     * @param owner     the internal name written at the call site
     * @param signature the callee's name and descriptor
     * @param typePool  the pool the weaving pass resolves types through
     * @param related   the per-class cache of assignability answers
     */
    static boolean reachesWaitingMethod(String owner, String signature,
                                                TypePool typePool,
                                                Map<String, Boolean> related) {
        if (KNOWN_WAITING_METHODS.contains(owner + "." + signature)) {
            return true;
        }
        if (owner.isEmpty() || "java/lang/Object".equals(owner) || owner.charAt(0) == '[') {
            return false;
        }
        Set<String> declaringOwners = WAITING_OWNERS_BY_SIGNATURE.get(signature);
        if (declaringOwners == null) {
            return false;
        }
        for (String declaring : declaringOwners) {
            if (relatedByHierarchy(declaring, owner, typePool, related)) {
                return true;
            }
        }
        return false;
    }

    /**
     * {@return whether either type is assignable to the other}
     *
     * <p>Cached per woven class, like the substitution table's own assignability answers: a call
     * site's owner repeats heavily inside one class and the pool lookup is the only non-trivial
     * cost here. A type that will not resolve answers no, because a weaver that throws is worse
     * than one that marks nothing.
     *
     * @param declaring the internal name of the class declaring the waiting method
     * @param owner     the internal name written at the call site
     * @param typePool  the pool the weaving pass resolves types through
     * @param related   the per-class cache of assignability answers
     */
    static boolean relatedByHierarchy(String declaring, String owner,
                                              TypePool typePool,
                                              Map<String, Boolean> related) {
        String key = declaring + "<>" + owner;
        Boolean cached = related.get(key);
        if (cached != null) {
            return cached;
        }
        boolean answer = false;
        try {
            TypePool.Resolution declared = typePool.describe(declaring.replace('/', '.'));
            TypePool.Resolution called = typePool.describe(owner.replace('/', '.'));
            if (declared.isResolved() && called.isResolved()) {
                answer = declared.resolve().isAssignableTo(called.resolve())
                        || called.resolve().isAssignableTo(declared.resolve());
            }
        } catch (RuntimeException resolutionFailed) {
            answer = false;
        }
        related.put(key, answer);
        return answer;
    }

    /**
     * {@return whether a call to this owner could still turn out to wait once its class is woven}
     *
     * <p>Excludes the caller's own class, which the buffering pass resolves exactly whichever
     * order the methods are declared in, and the platform, which is never woven and whose one
     * waiting method is already in the table by name. What is left is user and library code, the
     * only code whose weaving can add an entry later (#715).
     *
     * @param owner the invocation's owner, in internal form
     * @param callerInternalName the class being woven
     */
    static boolean couldBeWovenLater(String owner, String callerInternalName) {
        if (owner.isEmpty() || owner.charAt(0) == '[' || owner.equals(callerInternalName)) {
            return false;
        }
        return !owner.startsWith("java/") && !owner.startsWith("javax/")
                && !owner.startsWith("jdk/") && !owner.startsWith("sun/")
                && !owner.startsWith("com/sun/") && !owner.startsWith(SubstitutionTable.LIBRARY_ROOT_INTERNAL);
    }

    /** Supertypes already read for their waiting methods, so each is read at most once per JVM (#1607). */
    static final Set<String> READ_SUPERTYPES = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * Reads the waiting methods of the supertype of {@code type} that declares {@code signature},
     * when no woven class has registered them yet (#1607).
     *
     * <p>Under -javaagent a class is woven as it loads, and the JVM loads a superclass while it
     * defines the subclass, after the subclass's bytes went through the transformer. So a loop around
     * a helper the subclass inherits went unmarked, and would run so until a retransformation (#715)
     * landed, which is commons-pool2's
     * {@code GenericObjectPool.create} around {@code BaseGenericObjectPool.wait(Object, Duration)}.
     * The superclass's bytes are already on the loader's class path: they are read here, the same
     * way Byte Buddy's type pool reads them inside a transform, and its waiting methods are
     * registered exactly as weaving it will register them, so its own weave finds nothing new.
     * Only the class's own waits and its local calls to them count. Platform and library types
     * are never woven and are not read, and a type that will not resolve or read costs its mark
     * and nothing else.
     *
     * @param type      the class being woven
     * @param signature the inherited method's name and descriptor
     * @param locator   where the woven class's loader finds class files
     */
    static void learnWaitsOfDeclaringSupertype(TypeDescription type, String signature,
                                                       ClassFileLocator locator) {
        try {
            TypeDescription.Generic superClass = type.getSuperClass();
            for (int depth = 0; superClass != null && depth < 32; depth++) {
                TypeDescription declaring = superClass.asErasure();
                String internalName = declaring.getInternalName();
                if (!couldBeWovenLater(internalName, "")) {
                    return;
                }
                if (declaresMethod(declaring, signature)) {
                    if (READ_SUPERTYPES.add(internalName)) {
                        // Through the same repair the agent's readers apply: an on-disk class JaCoCo
                        // rewrote offline fails ASM's reader otherwise (#2120 review).
                        registerWaitingMethods(internalName,
                                StrayCodeLabels.withoutStrayRanges(locator.locate(declaring.getName()).resolve()));
                    }
                    return;
                }
                superClass = declaring.getSuperClass();
            }
        } catch (java.io.IOException | RuntimeException unreadable) { // NOPMD - a weaver that throws is worse than a missing mark
            // Left unmarked, as before #1607.
        }
    }

    /** {@return whether {@code type} itself declares a method with this name and descriptor} */
    static boolean declaresMethod(TypeDescription type, String signature) {
        for (MethodDescription.InDefinedShape method : type.getDeclaredMethods()) {
            if (signature.equals(method.getInternalName() + method.getDescriptor())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Registers the methods of one class file that call {@code Object.wait}, directly or through a
     * method of the same class, as weaving the class registers them.
     */
    static void registerWaitingMethods(String internalName, byte[] classFile) {
        Set<String> waiting = new HashSet<>();
        Map<String, Set<String>> localCalls = new HashMap<>();
        new ClassReader(classFile).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                                             String signature, String[] exceptions) {
                String key = name + descriptor;
                Set<String> calls = localCalls.computeIfAbsent(key, ignored -> new HashSet<>());
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitMethodInsn(int opcode, String owner, String method,
                                                String desc, boolean isInterface) {
                        if ("java/lang/Object".equals(owner) && "wait".equals(method)) {
                            waiting.add(key);
                        } else if (owner.equals(internalName)) {
                            calls.add(method + desc);
                        }
                    }
                };
            }
        }, ClassReader.SKIP_FRAMES | ClassReader.SKIP_DEBUG);
        boolean changed = true;
        while (changed) {
            changed = false;
            for (Map.Entry<String, Set<String>> method : localCalls.entrySet()) {
                if (!waiting.contains(method.getKey()) && !Collections.disjoint(method.getValue(), waiting)) {
                    waiting.add(method.getKey());
                    changed = true;
                }
            }
        }
        for (String method : waiting) {
            KNOWN_WAITING_METHODS.add(internalName + "." + method);
            if (WAITING_OWNERS_BY_SIGNATURE
                    .computeIfAbsent(method, k -> java.util.concurrent.ConcurrentHashMap.newKeySet())
                    .add(internalName)) {
                StaleCallerRetransformer.signatureBecameWaiting(method, internalName);
            }
        }
    }
}
