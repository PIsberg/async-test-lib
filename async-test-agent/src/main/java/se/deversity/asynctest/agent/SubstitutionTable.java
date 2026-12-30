package se.deversity.asynctest.agent;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.jar.asm.Type;

/**
 * What a row of a substitution table is, and how a row becomes the rewrite {@link SubstitutingMethodVisitor} looks for.
 *
 * <p>A row, an {@link Entry}, names a call and the hook that takes its place. {@link #targets} resolves the rows of one table
 * against the library's hook class: it finds each hook by its erased signature and derives the descriptor a call site must carry.
 * A hook that is missing fails there, while the agent installs, and not in the user's code. The tables themselves are in the
 * {@code *SubstitutionTable} classes, one for each family of calls (#2333).
 */
final class SubstitutionTable {

    private SubstitutionTable() {
    }

    /**
     * The library's own package root, assembled rather than written as a literal for the reason
     * {@code FieldAccessWeaver.IGNORED_OWNERS} documents: the Shade plugin rewrites string literals
     * that look like relocated package names, and a silently rewritten prefix here would stop
     * excluding the very class it exists to protect.
     */
    static final String LIBRARY_ROOT = String.join(".", "se", "deversity", "asynctest") + ".";

    /** The same root in internal form, for owner names read off a call site (#715). */
    static final String LIBRARY_ROOT_INTERNAL = LIBRARY_ROOT.replace(".", "/");

    /**
     * One weave entry: which invocation to replace, and which hook replaces it.
     *
     * <p>{@code returning} narrows the match to one return type when set. The read-write lock
     * views need it because {@code ReentrantReadWriteLock.readLock()} declares a covariant return
     * type: a call site compiled against the concrete class expects a {@code ReadLock} on the
     * stack and a call site compiled against the interface expects a {@code Lock}, so each needs
     * a hook returning exactly what the instruction it replaces produced.
     */
    // A table row, never compared or hashed.
    @SuppressWarnings("ArrayRecordComponent")
    record Entry(Class<?> declaredBy, String method, String hook,
                         @org.jspecify.annotations.Nullable Class<?> returning,
                         boolean isStatic,
                         @org.jspecify.annotations.Nullable String synchronizedHook,
                         @org.jspecify.annotations.Nullable String resultDiscardedHook,
                         @org.jspecify.annotations.Nullable String resultTestedHook,
                         @org.jspecify.annotations.Nullable String loopBackEdgeHook,
                         boolean namesItsPlace,
                         @org.jspecify.annotations.Nullable Method narrowed,
                         Class<?>... parameters) {

        Entry(Class<?> declaredBy, String method, String hook,
              @org.jspecify.annotations.Nullable Class<?> returning, boolean isStatic,
              Class<?>... parameters) {
            this(declaredBy, method, hook, returning, isStatic, null, null, null, null, false, null, parameters);
        }

        /** An entry matched by name and arguments alone, whatever the call returns. */
        static Entry call(Class<?> declaredBy, String method, String hook, Class<?>... parameters) {
            return new Entry(declaredBy, method, hook, null, false, parameters);
        }

        /** A no-argument entry matched by its exact return type as well. */
        static Entry view(Class<?> declaredBy, String method, String hook, Class<?> returning) {
            return new Entry(declaredBy, method, hook, returning, false);
        }

        /**
         * A static invocation, matched on the declaring class and the subclasses that inherit the method.
         *
         * <p>Simpler than the virtual case rather than riskier: there is no receiver on the
         * stack, so the hook's descriptor is the call site's descriptor unchanged. A static does not
         * dispatch on subtype, so a subclass that declares the method itself is another method.
         */
        static Entry staticCall(Class<?> declaredBy, String method, String hook,
                                Class<?>... parameters) {
            return new Entry(declaredBy, method, hook, null, true, parameters);
        }

        /**
         * The hook to call instead when the enclosing method is {@code synchronized}.
         *
         * <p>Only meaningful where holding a monitor changes the answer: the sleep, and the queue
         * offers and takes whose hand-off only a shared lock makes (#796). It takes the same
         * arguments plus the monitor, receiver first for a virtual call as ever, and the weaver
         * loads that monitor at the call site: {@code this} for an instance method, the class for
         * a static one. A virtual entry, which today means a queue row, also gets the variant in an
         * instance method that is not {@code synchronized}, other than a constructor, with
         * {@code this} as a monitor that may or may not be held: a {@code synchronized} method that
         * hands the queue call to a helper holds it there too, so its hook asks (#751).
         */
        Entry whenSynchronized(String hook) {
            return new Entry(declaredBy, method, this.hook, returning, isStatic, hook,
                    resultDiscardedHook, resultTestedHook, loopBackEdgeHook, namesItsPlace, narrowed, parameters);
        }

        /**
         * The hook to hand the result to when the call site discards it.
         *
         * <p>Only meaningful where a discarded return value is itself the defect, which today is
         * {@code BlockingQueue.offer}: a {@code false} nobody read is an element dropped on the
         * floor, where a {@code false} the caller branched on is backpressure working. The
         * bytecode tells them apart - a discarded result is a {@code POP} immediately after the
         * invocation, a checked one is {@code IFNE}, {@code ISTORE} or {@code IRETURN} - so the
         * weaver replaces that {@code POP}, and only that {@code POP}, with a call to this hook.
         * It takes the popped value and returns nothing, which makes it stack-identical to the
         * instruction it replaces and keeps it inside the no-frames constraint (#454).
         */
        Entry whenResultDiscarded(String hook) {
            return new Entry(declaredBy, method, this.hook, returning, isStatic, synchronizedHook,
                    hook, resultTestedHook, loopBackEdgeHook, namesItsPlace, narrowed, parameters);
        }

        /**
         * The hook to hand a {@code boolean} result to when the call site tests it at once.
         *
         * <p>The other side of {@link #whenResultDiscarded}: meaningful where a result the caller
         * branches on is the caller handling it, which today is the timed
         * {@code CountDownLatch.await}. {@code while (!stop.await(1, MILLISECONDS))} and
         * {@code if (!latch.await(...))} compile to the call followed directly by an {@code IFNE}
         * whose fall-through is the caller's code for a {@code false}, so in front of that jump,
         * and only that jump, the weaver inserts a call to this hook. An {@code IFEQ} there is
         * {@code if (latch.await(...)) { work }}, which drops the work on a timeout and stays the
         * finding. It takes the {@code boolean} and returns it, so the jump consumes what it
         * would have consumed, and it adds no branch and no frame (#1501). A result that is
         * stored, returned or passed on is not tested here and keeps the ordinary hook's verdict:
         * Guava's {@code awaitUninterruptibly} stores and returns it for its own caller.
         */
        Entry whenResultTested(String hook) {
            return new Entry(declaredBy, method, this.hook, returning, isStatic, synchronizedHook,
                    resultDiscardedHook, hook, loopBackEdgeHook, namesItsPlace, narrowed, parameters);
        }

        /**
         * The hook to call at the back-edge of a loop around this call.
         *
         * <p>Only meaningful where the loop around a call decides what the call means, which today
         * is {@code Object.wait}: {@code while (!ready) wait()} is the idiom and
         * {@code if (!ready) wait()} is the missed-signal bug, and the two call sites are the same
         * instruction (#694). A single pass cannot know at the call whether a later jump comes back
         * over it, so the fact is delivered where it becomes known: in front of every jump whose
         * target label was visited before this call, the weaver inserts a call to this hook. It
         * takes nothing and returns nothing, so it is stack-neutral whatever operands the jump is
         * about to consume, adds no branch and no frame, and runs whether or not a conditional
         * jump is then taken, which is what a loop with its test at the bottom needs.
         */
        Entry whenInsideLoop(String hook) {
            return new Entry(declaredBy, method, this.hook, returning, isStatic, synchronizedHook,
                    resultDiscardedHook, resultTestedHook, hook, namesItsPlace, narrowed, parameters);
        }

        /**
         * Hands the hook that records this call where it is in the code (#1828).
         *
         * <p>Meaningful where a finding is decided long after the call, so no stack names it any
         * more: a lock still held, a value left in a thread-local, a dropped future whose task
         * failed. The place is a constant, {@code com.example.Orders#place(Orders.java:42)}, pushed
         * as the last argument of an overload of the hook that takes one more {@code String}: of
         * the discarded-result hook when the entry has one, else of the ordinary hook. One value
         * deeper and no branch, as for a monitor. A method reference has no line of its own and
         * keeps the plain hook.
         */
        Entry namingItsPlace() {
            return new Entry(declaredBy, method, this.hook, returning, isStatic, synchronizedHook,
                    resultDiscardedHook, resultTestedHook, loopBackEdgeHook, true, narrowed, parameters);
        }

        /**
         * The same row for the calls that name {@code override}, which a JDK type declares with narrower types than this
         * entry's method. The hook stays the same: it takes the wider types, and the weaver casts what it returns.
         */
        Entry narrowedTo(Method override) {
            return new Entry(declaredBy, method, this.hook, returning, isStatic, synchronizedHook,
                    resultDiscardedHook, resultTestedHook, loopBackEdgeHook, namesItsPlace, override, parameters);
        }

        /** {@return the type a call has to name, or a subtype of it} */
        Class<?> owner() {
            return narrowed == null ? declaredBy : narrowed.getDeclaringClass();
        }

        /** {@return the parameters the call names} */
        Class<?>[] callParameters() {
            return narrowed == null ? parameters : narrowed.getParameterTypes();
        }
    }

    /** {@return {@code entry} as {@code owner#method(parameter, ...)}, the form {@link CollectionAccessWeaver#wovenCallSites} uses} */
    static String siteOf(Entry entry) {
        StringBuilder site = new StringBuilder(entry.owner().getName())
                .append('#').append(entry.method()).append('(');
        Class<?>[] parameters = entry.callParameters();
        for (int i = 0; i < parameters.length; i++) {
            if (i > 0) {
                site.append(", ");
            }
            site.append(parameters[i].getName());
        }
        return site.append(')').toString();
    }

    /** {@return {@code rows}, and each again for the {@link NarrowingTypes} that declare its method with narrower types} */
    static List<Entry> withNarrowed(List<Entry> rows) {
        List<Entry> all = new ArrayList<>(rows);
        for (Entry row : rows) {
            if (!row.isStatic()) {
                for (Method narrower : NarrowingTypes.narrowed(row.declaredBy(), row.method(), row.parameters())) {
                    all.add(row.narrowedTo(narrower));
                }
            }
        }
        return List.copyOf(all);
    }

    /** {@return {@code rows}, followed by {@code extra} when {@code when} holds} */
    static <T> List<T> appendedWhen(boolean when, List<T> rows, List<T> extra) {
        if (!when) {
            return rows;
        }
        List<T> all = new ArrayList<>(rows);
        all.addAll(extra);
        return List.copyOf(all);
    }

    /**
     * One resolved rewrite: the call shape to match and the hook invocation that replaces it.
     *
     * <p>{@code callSiteDescriptor} is the hook's descriptor with the receiver parameter removed,
     * which is exactly the descriptor the original instruction must carry: matching on it makes
     * the return types equal by construction, so the value the hook leaves on the stack is the
     * value the following bytecode was verified against.
     */
    record Target(String methodName, String callSiteDescriptor,
                          TypeDescription receiverType, String hookOwnerInternalName,
                          String hookMethodName, String hookDescriptor, boolean isStatic,
                          @org.jspecify.annotations.Nullable String synchronizedHookName,
                          @org.jspecify.annotations.Nullable String synchronizedHookDescriptor,
                          @org.jspecify.annotations.Nullable String discardHookName,
                          @org.jspecify.annotations.Nullable String discardHookDescriptor,
                          @org.jspecify.annotations.Nullable String testedHookName,
                          @org.jspecify.annotations.Nullable String testedHookDescriptor,
                          @org.jspecify.annotations.Nullable String loopBackEdgeHookName,
                          @org.jspecify.annotations.Nullable String waitReturnedHookName,
                          @org.jspecify.annotations.Nullable String placedHookDescriptor,
                          @org.jspecify.annotations.Nullable String castTo) {

        /** {@return whether the ordinary hook takes the place of the call as its last argument (#1828)} */
        boolean placesTheCall() {
            return placedHookDescriptor != null && discardHookName == null;
        }

        /** {@return whether the discarded-result hook takes the place of the call as its last argument (#1828)} */
        boolean placesTheDiscard() {
            return placedHookDescriptor != null && discardHookName != null;
        }

        /** {@return whether a loop around this target's call site gets a back-edge hook} */
        boolean hasLoopBackEdgeHook() {
            return loopBackEdgeHookName != null;
        }

        /** {@return whether the hook, one for a queue's {@code poll()}, has a twin for a result used untested (#1278)} */
        boolean hasUncheckedTwin() {
            return "queuePoll".equals(hookMethodName) || "poll".equals(hookMethodName);
        }

        /** {@return whether this target has a variant for use inside a synchronized method} */
        boolean hasSynchronizedVariant() {
            return synchronizedHookName != null;
        }

        /** {@return whether this target has a hook for a result the call site discards} */
        boolean hasDiscardVariant() {
            return discardHookName != null;
        }

        /** {@return whether this target has a hook for a result the call site tests at once} */
        boolean hasTestedVariant() {
            return testedHookName != null;
        }
    }

    static List<Target> targets(List<Entry> entries, Class<?> hooks) {
        List<Target> targets = new ArrayList<>(entries.size());
        for (Entry entry : entries) {
            Method hook = hookMethod(hooks, entry);
            Type hookType = Type.getType(hook);
            Type[] hookArguments = hookType.getArgumentTypes();
            // A virtual hook takes the receiver as its first parameter and the call site does
            // not, so the call-site descriptor is the hook's with that parameter removed. A
            // static hook has no receiver, so the two descriptors are the same.
            Type[] callSiteArguments;
            if (entry.isStatic()) {
                callSiteArguments = hookArguments;
            } else {
                callSiteArguments = new Type[hookArguments.length - 1];
                System.arraycopy(hookArguments, 1, callSiteArguments, 0, callSiteArguments.length);
            }
            Method narrowed = entry.narrowed();
            targets.add(new Target(
                    entry.method(),
                    narrowed != null ? Type.getMethodDescriptor(narrowed)
                            : Type.getMethodDescriptor(hookType.getReturnType(), callSiteArguments),
                    TypeDescription.ForLoadedType.of(entry.owner()),
                    Type.getInternalName(hooks),
                    hook.getName(),
                    hookType.getDescriptor(),
                    entry.isStatic(),
                    entry.synchronizedHook(),
                    synchronizedDescriptorFor(hooks, entry),
                    entry.resultDiscardedHook(),
                    discardDescriptorFor(hooks, entry, hook),
                    entry.resultTestedHook(),
                    testedDescriptorFor(hooks, entry, hook),
                    loopBackEdgeHookFor(hooks, entry),
                    waitReturnedHookFor(hooks, entry),
                    placedDescriptorFor(hooks, entry, hook),
                    narrowed != null && narrowed.getReturnType() != hook.getReturnType()
                            ? Type.getInternalName(narrowed.getReturnType()) : null));
        }
        return targets;
    }

    /**
     * {@return the descriptor of the entry's synchronized-method variant, or {@code null}}
     *
     * <p>Resolved here rather than assumed, for the same reason {@code hookMethod} resolves the
     * ordinary hook: a name that does not exist on the hooks class is a version skew between the
     * agent and the library, and it should fail while the table is being built rather than
     * produce an invocation of a method that is not there.
     */
    static @org.jspecify.annotations.Nullable String synchronizedDescriptorFor(
            Class<?> hooks, Entry entry) {
        // Held in a local rather than re-read. Two calls to the accessor are two reads to a
        // static analyser, and it cannot know the second returns what the first did, so the
        // guard above proves nothing about the use below.
        String hookName = entry.synchronizedHook();
        if (hookName == null) {
            return null;
        }
        // The ordinary hook's parameters, receiver first for a virtual call (#796), then the monitor.
        int receiver = entry.isStatic() ? 0 : 1;
        Class<?>[] signature = new Class<?>[receiver + entry.parameters().length + 1];
        if (receiver == 1) {
            signature[0] = entry.declaredBy();
        }
        System.arraycopy(entry.parameters(), 0, signature, receiver, entry.parameters().length);
        signature[signature.length - 1] = Object.class;
        try {
            return Type.getType(hooks.getMethod(hookName, signature)).getDescriptor();
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException(
                    "no synchronized-method hook " + hooks.getName() + "." + hookName
                            + " for " + entry.declaredBy().getName() + "." + entry.method()
                            + "; agent and library versions disagree", e);
        }
    }

    /**
     * {@return the descriptor of the entry's discarded-result hook, or {@code null}}
     *
     * <p>The hook takes exactly the value the ordinary hook leaves on the stack and returns
     * nothing, so it consumes what the {@code POP} it replaces would have consumed. Checked here
     * rather than trusted, for the reason the other two resolutions are: a missing or mis-shaped
     * hook is a version skew between the agent and the library, and it has to fail while the
     * table is built rather than emit a call to a method that is not there or a class that will
     * not verify.
     *
     * @param hooks the hooks class the table resolves against
     * @param entry the entry, whose {@code resultDiscardedHook} may be unset
     * @param hook  the entry's ordinary hook, whose return type is what gets discarded
     */
    static @org.jspecify.annotations.Nullable String discardDescriptorFor(
            Class<?> hooks, Entry entry, Method hook) {
        String hookName = entry.resultDiscardedHook();
        if (hookName == null) {
            return null;
        }
        Class<?> discarded = hook.getReturnType();
        if (discarded == void.class || discarded == long.class || discarded == double.class) {
            // A void call leaves nothing to pop, and a long or double is popped by POP2. Either
            // would need a different instruction than the one this lookahead watches for.
            throw new IllegalStateException(
                    "whenResultDiscarded on " + entry.declaredBy().getName() + "." + entry.method()
                            + " needs a category-1 result, not " + discarded.getName());
        }
        try {
            Method discard = hooks.getMethod(hookName, discarded);
            if (discard.getReturnType() != void.class) {
                throw new IllegalStateException(
                        "discarded-result hook " + hooks.getName() + "." + hookName
                                + " must return void: it stands in for a POP");
            }
            return Type.getType(discard).getDescriptor();
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException(
                    "no discarded-result hook " + hooks.getName() + "." + hookName + "("
                            + discarded.getName() + ") for " + entry.declaredBy().getName() + "."
                            + entry.method() + "; agent and library versions disagree", e);
        }
    }

    /**
     * {@return the descriptor of the entry's tested-result hook, or {@code null}}
     *
     * <p>The hook takes the {@code boolean} the call left and returns it, so the {@code IFEQ} or
     * {@code IFNE} after it consumes what it would have. Checked here for the reason the discard
     * hook is: a missing or mis-shaped hook is a version skew that must fail while the table is
     * built, not as a {@code VerifyError} in a woven class.
     *
     * @param hooks the hooks class the table resolves against
     * @param entry the entry, whose {@code resultTestedHook} may be unset
     * @param hook  the entry's ordinary hook, which must return {@code boolean}
     */
    static @org.jspecify.annotations.Nullable String testedDescriptorFor(
            Class<?> hooks, Entry entry, Method hook) {
        String hookName = entry.resultTestedHook();
        if (hookName == null) {
            return null;
        }
        if (hook.getReturnType() != boolean.class) {
            throw new IllegalStateException(
                    "whenResultTested on " + entry.declaredBy().getName() + "." + entry.method()
                            + " needs a boolean result, not " + hook.getReturnType().getName());
        }
        try {
            Method tested = hooks.getMethod(hookName, boolean.class);
            if (tested.getReturnType() != boolean.class) {
                throw new IllegalStateException(
                        "tested-result hook " + hooks.getName() + "." + hookName
                                + " must return the boolean it is given");
            }
            return Type.getType(tested).getDescriptor();
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException(
                    "no tested-result hook " + hooks.getName() + "." + hookName + "(boolean) for "
                            + entry.declaredBy().getName() + "." + entry.method()
                            + "; agent and library versions disagree", e);
        }
    }

    /**
     * {@return the entry's loop back-edge hook name, or {@code null}}
     *
     * <p>Resolved for the reason the other variants are. The weaver emits it with the descriptor
     * {@code ()V} in front of a jump, so anything else on the hooks class under that name is a
     * version skew that has to fail here rather than as a {@code VerifyError} in a woven class.
     */
    static @org.jspecify.annotations.Nullable String loopBackEdgeHookFor(
            Class<?> hooks, Entry entry) {
        String hookName = entry.loopBackEdgeHook();
        if (hookName == null) {
            return null;
        }
        try {
            Method backEdge = hooks.getMethod(hookName);
            if (backEdge.getReturnType() != void.class
                    || !java.lang.reflect.Modifier.isStatic(backEdge.getModifiers())) {
                throw new IllegalStateException(
                        "loop back-edge hook " + hooks.getName() + "." + hookName
                                + " must be static and return void: it stands in front of a jump");
            }
            return hookName;
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException(
                    "no loop back-edge hook " + hooks.getName() + "." + hookName + "() for "
                            + entry.declaredBy().getName() + "." + entry.method()
                            + "; agent and library versions disagree", e);
        }
    }

    /** The hook a marked loop's enclosed wait calls once it returns (#1555). */
    static final String WAIT_RETURNED_HOOK = "loopWaitReturned";

    /**
     * {@return the name of the hook a wait a marked loop encloses calls once it returns, or
     * {@code null} when the entry has no loop hook or the library has no such method} (#1555)
     *
     * <p>Optional, unlike the back-edge hook: a library without it only loses the confirmation of
     * a loop left past its back-edge, which the back-edge alone already gave up, so the weave goes
     * on without the call rather than refusing the table.
     */
    static @org.jspecify.annotations.Nullable String waitReturnedHookFor(Class<?> hooks, Entry entry) {
        if (entry.loopBackEdgeHook() == null) {
            return null;
        }
        try {
            Method returned = hooks.getMethod(WAIT_RETURNED_HOOK);
            return returned.getReturnType() == void.class
                    && java.lang.reflect.Modifier.isStatic(returned.getModifiers()) ? WAIT_RETURNED_HOOK : null;
        } catch (NoSuchMethodException e) {
            return null;
        }
    }

    /**
     * {@return the descriptor of the hook overload that takes the place of the call, or {@code null}}
     *
     * <p>The overload is the discarded-result hook's when the entry has one, else the ordinary
     * hook's, with one {@code String} more. Checked here for the reason the other variants are.
     *
     * @param hooks the hooks class the table resolves against
     * @param entry the entry, which may not ask for a place
     * @param hook  the entry's ordinary hook
     */
    static @org.jspecify.annotations.Nullable String placedDescriptorFor(
            Class<?> hooks, Entry entry, Method hook) {
        if (!entry.namesItsPlace()) {
            return null;
        }
        if (entry.synchronizedHook() != null || entry.loopBackEdgeHook() != null) {
            // Each of these emits its own shape of call, which has no room for the place.
            throw new IllegalStateException("namingItsPlace on " + entry.declaredBy().getName() + "."
                    + entry.method() + " does not go with a synchronized or a loop variant");
        }
        String discard = entry.resultDiscardedHook();
        String name = discard == null ? hook.getName() : discard;
        Class<?>[] plain = discard == null ? hook.getParameterTypes() : new Class<?>[] {hook.getReturnType()};
        Class<?>[] signature = java.util.Arrays.copyOf(plain, plain.length + 1);
        signature[plain.length] = String.class;
        try {
            Method placed = hooks.getMethod(name, signature);
            Class<?> expected = discard == null ? hook.getReturnType() : void.class;
            if (placed.getReturnType() != expected) {
                throw new IllegalStateException("placed hook " + hooks.getName() + "." + name
                        + " must return " + expected.getName() + ", as the hook it stands in for");
            }
            return Type.getType(placed).getDescriptor();
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException(
                    "no hook " + hooks.getName() + "." + name + " taking the place of the call for "
                            + entry.declaredBy().getName() + "." + entry.method()
                            + "; agent and library versions disagree", e);
        }
    }

    static Method hookMethod(Class<?> hooks, Entry entry) {
        // A virtual hook takes the receiver first; a static one takes only the call's own
        // arguments, because there is no receiver to hand over.
        Class<?>[] signature;
        if (entry.isStatic()) {
            signature = entry.parameters().clone();
        } else {
            signature = new Class<?>[entry.parameters().length + 1];
            signature[0] = entry.declaredBy();
            System.arraycopy(entry.parameters(), 0, signature, 1, entry.parameters().length);
        }
        try {
            return hooks.getMethod(entry.hook(), signature);
        } catch (NoSuchMethodException e) {
            // The table and the hook class are compiled together and pinned by a test; reaching
            // this means the two were shipped out of step, and weaving with a half-built table
            // would be worse than telling the user which entry is missing.
            throw new IllegalStateException(
                    "no hook " + entry.hook() + " for " + entry.declaredBy().getName()
                            + "." + entry.method() + "; agent and library versions disagree", e);
        }
    }
}
