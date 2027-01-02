package se.deversity.asynctest.agent;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.jar.asm.AnnotationVisitor;
import net.bytebuddy.jar.asm.Attribute;
import net.bytebuddy.jar.asm.Handle;
import net.bytebuddy.jar.asm.Label;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import net.bytebuddy.jar.asm.Type;
import net.bytebuddy.jar.asm.TypePath;
import net.bytebuddy.pool.TypePool;

import se.deversity.asynctest.agent.SubstitutionTable.Target;
import se.deversity.vibetags.annotations.AIContract;

/** Rewrites matching virtual and interface invocations; passes every other instruction through. */
@AIContract(reason = "Each substitution must consume exactly the stack its original invocation consumed - stack-shape-neutral and member-free is what keeps retransformation safe under disableClassFormatChanges(). The visitor changes exactly one kind of invokedynamic: a LambdaMetafactory metafactory or non-serializable altMetafactory whose implementation handle matches a table entry is pointed at that entry's hook, so a method reference such as builder::append is observed (#550). Every other bootstrap, ObjectMethods for records above all, must pass through as the same argument array, read only through ASM's Handle: parsing bootstrap constants is what made every Java record fail to instrument when this went through MemberSubstitution, and a rewritten serializable lambda would fail to deserialize. The one-instruction lookahead behind whenResultDiscarded and whenResultTested is a flag meaning the instruction just emitted was a substituted call whose result may be discarded or tested: visitInsn(POP) for a discard hook and visitJumpInsn(IFNE) for a tested hook, which takes the boolean and returns it in front of the jump (#1501), are its only consumers and every other visit method must clear it, because a stale flag would turn an unrelated POP into a call whose parameter does not match the value on the stack, which is a VerifyError in the user's class at load time. SubstitutingVisitorClearsLookaheadEverywhereTest enumerates MethodVisitor to keep that override list complete. Inside a synchronized method, an entry with a synchronized variant (the sleeps, and the queue offers and takes, #796) first loads the method's monitor, ALOAD 0 or an LDC of the class for a static method, which the variant consumes as its last parameter: one more value and no branch, so only maxStack grows, and the substitution wrapper asks for COMPUTE_MAXS itself. A queue offer or take in any other instance method loads this the same way for its hook to probe (#751), except in a constructor, where this may be uninitialised and would not verify, after a store to local 0, and where the stack map frame in force has dropped this from local 0, as a shrinker may (#2055); a synchronized method in that state gets the plain hook. Besides the tested-result call, the instructions the visitor inserts outside a substitution are the loop back-edge call in front of a jump that comes back over a woven Object.wait (#694), and the wait-returned call right after a wait such a loop encloses, which a dry replay of the buffered method finds before the emitting one and which must hand nothing over (#1555): both must stay static ()V calls, because the jump's operands are already on the stack beneath it and anything that took or left a value, or added a branch, would need the frames COMPUTE_MAXS does not recompute.")
final class SubstitutingMethodVisitor extends MethodVisitor {

    private final List<Target> targets;
    private final TypePool typePool;
    private final Map<String, Boolean> assignable;

    /** Whether the method being visited takes a monitor from its {@code ACC_SYNCHRONIZED} flag. */
    private final boolean enclosingIsSynchronized;

    /** Whether that monitor is the class rather than {@code this}. */
    private final boolean enclosingIsStatic;

    /**
     * Whether {@code this} may be loaded from local 0 here: an instance method other than a
     * constructor, where it may still be uninitialised, until the first store to local 0, after
     * which the slot may hold something else (#751).
     */
    private boolean thisIsLoadable;

    /**
     * Whether the stack map frame in force still has {@code this} in local 0. javac keeps it in
     * every frame of an instance method, but a shrinker may drop it where it is dead (Armeria's
     * shaded Guava, Splitter.splitToList, has a loop frame of locals=[TOP, TOP, ...]), and an
     * ALOAD 0 there fails verification (#1984 for constructors). Assumed true until a frame says
     * otherwise (#2055).
     */
    private boolean thisInFrame = true;

    /** How many verification-type entries the frame in force holds, to follow a chop frame. */
    private int frameLocals;

    /** The class being woven, for loading its {@code Class} as a static method's monitor. */
    private final String owningClassInternalName;

    /** Set of method keys (name + descriptor) in this class known to invoke Object.wait. */
    private final Set<String> waitingMethods;

    /** Target supplying the loop back-edge hook when a waiting method is called. */
    private final @org.jspecify.annotations.Nullable Target loopHookTarget;

    /**
     * Signatures this method called that could not be resolved to a waiting method, kept
     * until the method ends (#715). Under load-time weaving an unresolved call usually means
     * the callee's class has not been loaded yet, not that it never waits.
     */
    private final List<String> unresolvedCalls = new ArrayList<>();

    /**
     * Whether any jump in this method went backwards, which is the only thing that can turn
     * an unresolved call into a missing mark. A method without one is not worth remembering.
     */
    private boolean sawBackwardJump;

    /** Positions where conditional jump instructions were visited. */
    private final List<Integer> conditionalJumpsAt = new ArrayList<>();

    /** The target label of each conditional jump, keyed by its position (#1551). */
    private final Map<Integer, Label> conditionalJumpTargets = new HashMap<>();

    /** The opcode of each conditional jump, keyed by its position (#1605). */
    private final Map<Integer, Integer> conditionalJumpOpcodes = new HashMap<>();

    /** A jump: the position it was visited at and one label it may go to (#1725). */
    private record Edge(int from, Label to) { }

    /** Every jump so far, a switch once per label (#1725). */
    private final List<Edge> edges = new ArrayList<>();

    /** The labels exception handlers start at (#1725). */
    private final Set<Label> handlers = new HashSet<>();

    /** {@link #position} at each {@code MONITORENTER}, and each call that by its name takes a lock (#1725). */
    private final List<Integer> monitorEntersAt = new ArrayList<>();

    /** The positions of labels that only a jump reaches: the code in front of them leaves (#1725). */
    private final Set<Integer> labelsAfterALeave = new HashSet<>();

    /** Whether the latest instruction was a return, a throw or a {@code goto}. */
    private boolean justLeft;

    /**
     * What the latest instructions left on the stack, when that is a field or the result of a
     * call without arguments, spelled so that two reads of the same thing are equal; {@code null}
     * after anything else. Only kept where loops are judged (#1725).
     */
    private @org.jspecify.annotations.Nullable String justRead;

    /** What each conditional jump tested, keyed by its position, where {@link #justRead} knew. */
    private final Map<Integer, String> conditionalJumpReads = new HashMap<>();

    /** How often each local was stored to, so a read through a changed local is another read. */
    private final Map<Integer, Integer> storesByLocal = new HashMap<>();

    /** The positions labels were visited at (#1605). */
    private final Set<Integer> labelPositions = new HashSet<>();

    /**
     * The positions a return or a throw was visited at: the value {@link #position} had, so an
     * exit right after a jump and before the next label shares that label's position (#1605).
     */
    private final Set<Integer> exitsAt = new HashSet<>();

    /**
     * The target label of each unconditional {@code goto}, keyed by the position it was
     * visited at, so the instruction in front of a label can be asked whether it was one
     * (#710). Only a loop-rotating compiler emits the shape it answers
     * for, so under javac the lookup runs and never leads to a mark.
     */
    private final Map<Integer, Label> unconditionalJumpsAt = new HashMap<>();

    /**
     * The target whose substituted call was the instruction just emitted, when that target
     * has a discarded-result hook; {@code null} after anything else.
     *
     * <p>A one-instruction lookahead written as a one-instruction memory. Its only consumer
     * is {@link #visitInsn}: a {@code POP} arriving while it is set is the caller discarding
     * the result, and is replaced by the hook. Every other visit method clears it, including
     * the ones that emit no instruction, because a label or a frame between the call and a
     * {@code POP} means the {@code POP} is reachable another way and may not be consuming
     * this call's result at all. A stale value here would rewrite an unrelated {@code POP}
     * into a call whose parameter does not match what is on the stack, which is a
     * {@code VerifyError} in somebody else's class at load time - so the override list is
     * gated by {@code SubstitutingVisitorClearsLookaheadEverywhereTest}.
     */
    private @org.jspecify.annotations.Nullable Target justSubstituted;

    /**
     * The most recent substituted target that wants a loop back-edge hook; {@code null} until
     * there is one, which keeps a method without such a call free of the check in
     * {@link #visitJumpInsn}.
     */
    private @org.jspecify.annotations.Nullable Target loopTracked;

    /** A count of labels and tracked calls visited so far: the order, not an offset. */
    private int position;

    /** {@link #position} of the latest tracked call. */
    private int loopTrackedAt;

    /** Where each label was visited, so a jump to one already seen reads as backward. */
    private final Map<Label, Integer> labelsVisitedAt = new HashMap<>();

    /** {@link #position} of each tracked call, in the order they were visited (#1555). */
    private final List<Integer> trackedPositions = new ArrayList<>();

    /**
     * On a dry replay, where the ordinals of the tracked calls a marked back-edge encloses go;
     * {@code null} on the replay that emits (#1555).
     */
    private @org.jspecify.annotations.Nullable Set<Integer> enclosedOut;

    /**
     * The ordinals a dry replay of this method found enclosed by a marked loop. Each gets the
     * wait-returned call right after it, so a loop that leaves after waking by {@code return}
     * or {@code break}, past the {@code goto} that closes it, still confirms the wait (#1555).
     */
    private Set<Integer> enclosedIn = Collections.emptySet();

    /**
     * Makes this a dry replay that records into {@code out} which tracked calls a marked loop
     * encloses, and hands nothing over at its end. {@return this}
     */
    SubstitutingMethodVisitor collectingEnclosedCalls(Set<Integer> out) {
        this.enclosedOut = out;
        return this;
    }

    /**
     * Each loop head's mark decision as of its latest back-edge. On a dry replay this ends as
     * the decision at the loop's last back-edge, where every label inside the loop has been
     * visited; the emitting replay applies it to every back-edge of that head (#1733). Judged
     * at the first of two jumps back, a test after the wait that jumped forward to code still
     * inside the loop looked like one that leaves it.
     */
    private final Map<Label, Boolean> loopDecisions = new HashMap<>();

    /** On a dry replay, the tracked calls each head that marks encloses, as of its latest back-edge. */
    private final Map<Label, Set<Integer>> enclosedByHead = new HashMap<>();

    /** What a dry replay decided per loop head; empty when none ran. */
    private Map<Label, Boolean> settledDecisions = Collections.emptyMap();

    /** {@return the decision a dry replay reached at each loop head's last back-edge} */
    Map<Label, Boolean> loopDecisions() {
        return loopDecisions;
    }

    /** Hands this replay what a dry one decided per loop head. {@return this} */
    SubstitutingMethodVisitor withLoopDecisions(Map<Label, Boolean> decided) {
        this.settledDecisions = decided;
        return this;
    }

    /** Hands this replay what a dry one found. {@return this} */
    SubstitutingMethodVisitor withEnclosedCalls(Set<Integer> in) {
        this.enclosedIn = in;
        return this;
    }

    /** The {@code name + descriptor} of every method the woven class declares (#1607). */
    private Set<String> declaredMethods = Collections.emptySet();

    /** Hands this replay the methods its class declares. {@return this} */
    SubstitutingMethodVisitor withDeclaredMethods(Set<String> declared) {
        this.declaredMethods = declared;
        return this;
    }

    /**
     * {@return whether a call names this class but a method it does not declare} That method
     * is inherited, so whether it waits is up to a supertype that may be woven later: a
     * subclass loads, and is woven, before the JVM resolves its superclass (#1607). Only an
     * emitting replay with its class's methods handed over can answer yes.
     */
    private boolean inheritedUnderTheOwnName(String owner, String signature) {
        return !declaredMethods.isEmpty() && owner.equals(owningClassInternalName)
                && !declaredMethods.contains(signature);
    }

    /** Records a tracked call at the current position. {@return whether a marked loop encloses it} */
    private boolean trackCall() {
        int ordinal = trackedPositions.size();
        trackedPositions.add(position);
        return enclosedIn.contains(ordinal);
    }

    /**
     * Emits the wait-returned call right after a tracked call a marked loop encloses (#1555):
     * a static {@code ()V} call, which takes and leaves nothing, so the stack after the call
     * is what the next instruction expects.
     */
    private void enclosedCallReturned(Target hook) {
        String returned = hook.waitReturnedHookName();
        if (returned != null) {
            super.visitMethodInsn(Opcodes.INVOKESTATIC, hook.hookOwnerInternalName(), returned, "()V", false);
        }
    }

    SubstitutingMethodVisitor(MethodVisitor delegate, List<Target> targets,
                              TypePool typePool, Map<String, Boolean> assignable,
                              int access, String methodName, String methodDescriptor,
                              String owningClassInternalName,
                              Set<String> waitingMethods,
                              @org.jspecify.annotations.Nullable Target loopHookTarget) {
        super(Opcodes.ASM9, delegate);
        this.targets = targets;
        this.enclosingName = methodName;
        this.typePool = typePool;
        this.assignable = assignable;
        this.enclosingIsSynchronized = (access & Opcodes.ACC_SYNCHRONIZED) != 0;
        this.enclosingIsStatic = (access & Opcodes.ACC_STATIC) != 0;
        this.thisIsLoadable = !enclosingIsStatic && !"<init>".equals(methodName);
        this.frameLocals = (enclosingIsStatic ? 0 : 1) + Type.getArgumentTypes(methodDescriptor).length;
        this.owningClassInternalName = owningClassInternalName;
        this.waitingMethods = waitingMethods;
        this.loopHookTarget = loopHookTarget;
    }

    /** Per {@code poll()} call of this method, in order, whether its result goes unchecked (#1278). */
    private List<Boolean> uncheckedPolls = List.of();

    /** The name of the method being visited, for {@link #place()}. */
    private final String enclosingName;

    /** The source file the class names, for {@link #place()}. */
    private String sourceFile = "Unknown";

    /** The line in force, or {@code -1} before the first. */
    private int line = -1;

    /** {@return this visitor, for a class compiled from {@code file}} */
    SubstitutingMethodVisitor from(@org.jspecify.annotations.Nullable String file) {
        if (file != null) {
            this.sourceFile = file;
        }
        return this;
    }

    /** How many {@code poll()} calls this method has passed, counted as the analysis counts them. */
    private int polls;

    /** {@return this visitor, judging each {@code poll()} call by {@code verdicts}} */
    SubstitutingMethodVisitor withUncheckedPolls(List<Boolean> verdicts) {
        this.uncheckedPolls = verdicts;
        return this;
    }

    @Override
    public void visitMethodInsn(int opcode, String owner, String name, String descriptor,
                                boolean isInterface) {
        justSubstituted = null;
        if (InterruptHandlerWeaver.isProbe(opcode, owner, name, descriptor)) {
            // The interrupt weaver's probe takes and leaves nothing and sits between a
            // receiver's load and its call, so what was just read is still what the call reads
            // (#2117 review): a predicate read through isDone() keeps its mark.
            super.visitMethodInsn(opcode, owner, name, descriptor, isInterface);
            return;
        }
        String receiver = nextInstruction();
        if (name.startsWith("lock") || name.startsWith("tryLock") || name.startsWith("acquire")) {
            monitorEntersAt.add(position);
        }
        if (receiver != null && descriptor.startsWith("()") && !descriptor.endsWith("V")) {
            justRead = receiver + "." + name + descriptor;
        }
        // A poll whose result the call site dereferences untested is the act of a
        // check-then-act, and takes the hook's Unchecked twin (#1278). Every poll() is counted,
        // substituted or not, as QueuePollAnalysis counts them.
        boolean uncheckedPoll = false;
        if (QueuePollAnalysis.isPoll(opcode, name, descriptor)) {
            uncheckedPoll = polls < uncheckedPolls.size() && uncheckedPolls.get(polls);
            polls++;
        }
        // Virtual and interface invocations only. A super.get() call is INVOKESPECIAL on
        // purpose: replacing it with a static that calls receiver.get() would re-dispatch
        // virtually, land back in the overriding subclass, and recurse until the stack ran
        // out. That is not hypothetical - it is what the corpus eval's PassiveExpiringMap
        // subject did, because a decorator that extends its own abstraction calls super on
        // every operation.
        if (opcode == Opcodes.INVOKEVIRTUAL || opcode == Opcodes.INVOKEINTERFACE) {
            for (Target target : targets) {
                if (!target.isStatic()
                        && name.equals(target.methodName())
                        && descriptor.equals(target.callSiteDescriptor())
                        && ownerIsAssignable(owner, target)) {
                    String twin = uncheckedPoll && target.hasUncheckedTwin() ? "Unchecked" : "";
                    if (target.hasSynchronizedVariant() && enclosingMonitorLoadable()) {
                        // A queue offer or take: the enclosing method's own monitor goes on
                        // top of the call's arguments, as for the sleep below, and the
                        // variant takes it as its last parameter (#796). A synchronized
                        // method holds it by construction. Any other instance method passes
                        // this too, because a synchronized method that hands its queue call
                        // to a helper still holds it there, and the hook counts it only
                        // when it is held (#751).
                        loadEnclosingMonitor();
                        super.visitMethodInsn(Opcodes.INVOKESTATIC,
                                target.hookOwnerInternalName(), target.synchronizedHookName() + twin,
                                target.synchronizedHookDescriptor(), false);
                    } else {
                        callHook(target, twin);
                    }
                    if (target.castTo() != null) {
                        super.visitTypeInsn(Opcodes.CHECKCAST, target.castTo());
                    }
                    justSubstituted = target.hasDiscardVariant() || target.hasTestedVariant() ? target : null;
                    if (target.hasLoopBackEdgeHook()) {
                        boolean enclosed = trackCall();
                        loopTracked = target;
                        loopTrackedAt = position;
                        position++;
                        if (enclosed) {
                            // Through super, so the lookahead above still sees the call's
                            // result next: the inserted call takes and leaves nothing.
                            enclosedCallReturned(target);
                        }
                    }
                    return;
                }
            }
        }
        // A static invocation. The owner is the row's own type or a subclass that inherits the
        // method: javac names the subclass where sleep(10) stands in a Thread subclass. No
        // receiver is on the stack, so the substitution is stack-shape-neutral for the same
        // reason the virtual one is, with one fewer thing to get wrong.
        if (opcode == Opcodes.INVOKESTATIC) {
            for (Target target : targets) {
                if (target.isStatic()
                        && name.equals(target.methodName())
                        && descriptor.equals(target.callSiteDescriptor())
                        && inheritsStatic(owner, target)) {
                    // Inside a synchronized method the monitor is held and no instruction
                    // says so: ACC_SYNCHRONIZED is an access flag. The weaver knows,
                    // statically, so it names the monitor instead of asking - this for an
                    // instance method, the class for a static one - and the report names the
                    // method's own lock. FieldAccessWeaver also declares it to HeldLocks at
                    // the method's entry and returns (#822), which is what reaches the
                    // method's callees.
                    //
                    // One extra value on the stack, no branch and no exception handler, which
                    // is exactly what COMPUTE_MAXS without COMPUTE_FRAMES allows.
                    if (enclosingIsSynchronized && target.hasSynchronizedVariant()
                            && enclosingMonitorLoadable()) {
                        loadEnclosingMonitor();
                        super.visitMethodInsn(Opcodes.INVOKESTATIC,
                                target.hookOwnerInternalName(), target.synchronizedHookName(),
                                target.synchronizedHookDescriptor(), false);
                        return;
                    }
                    callHook(target, "");
                    // A static call whose result is the defect when dropped, which today is a
                    // root CompletableFuture, arms the same one-instruction lookahead a
                    // virtual one does.
                    justSubstituted = target.hasDiscardVariant() || target.hasTestedVariant() ? target : null;
                    return;
                }
            }
        }
        Target enclosedHelper = null;
        if (loopHookTarget != null
                && ((owner.equals(owningClassInternalName) && waitingMethods.contains(name + descriptor))
                || WaitingMethods.reachesWaitingMethod(owner, name + descriptor, typePool, assignable))) {
            enclosedHelper = trackCall() ? loopHookTarget : null;
            loopTracked = loopHookTarget;
            loopTrackedAt = position;
            position++;
        } else if (loopHookTarget != null && (WaitingMethods.couldBeWovenLater(owner, owningClassInternalName)
                || inheritedUnderTheOwnName(owner, name + descriptor))) {
            // Not resolvable now, which under load-time weaving usually means the callee's
            // class has not been loaded yet rather than that it does not wait (#715). Kept
            // until this method ends, and handed over only if the method turned out to have a
            // loop in it: a call with no backward jump anywhere near it can never produce a
            // mark, so remembering it would only cost strings.
            unresolvedCalls.add(name + descriptor);
        }
        super.visitMethodInsn(opcode, owner, name, descriptor, isInterface);
        if (enclosedHelper != null) {
            enclosedCallReturned(enclosedHelper);
        }
    }

    /** Calls the ordinary hook of {@code target}, with the place of the call where it takes one (#1828). */
    private void callHook(Target target, String twin) {
        String placed = target.placesTheCall() ? target.placedHookDescriptor() : null;
        if (placed != null) {
            super.visitLdcInsn(place());
        }
        super.visitMethodInsn(Opcodes.INVOKESTATIC, target.hookOwnerInternalName(),
                target.hookMethodName() + twin, placed != null ? placed : target.hookDescriptor(), false);
    }

    /**
     * {@return where the call being visited is, in the form the library's {@code CallSites}
     * reads: {@code com.example.Orders#place(Orders.java:42)}} A class without debug information
     * gives {@code Unknown} and {@code -1}, as a stack frame of it would.
     */
    private String place() {
        return owningClassInternalName.replace('/', '.') + "#" + enclosingName
                + "(" + sourceFile + ":" + line + ")";
    }

    /**
     * Pushes the enclosing method's own monitor: {@code this} for an instance method, the class
     * for a static one, which is only reached inside a {@code synchronized} method. One
     * reference on the stack, no branch, which the hook variant then consumes; only maxStack
     * grows.
     */
    private void loadEnclosingMonitor() {
        // Every caller asks enclosingMonitorLoadable() first.
        if (enclosingIsStatic) {
            super.visitLdcInsn(Type.getObjectType(owningClassInternalName));
        } else {
            super.visitVarInsn(Opcodes.ALOAD, 0);
        }
    }

    @Override
    public void visitInsn(int opcode) {
        Target discarded = justSubstituted;
        justSubstituted = null;
        nextInstruction();
        if ((opcode >= Opcodes.IRETURN && opcode <= Opcodes.RETURN) || opcode == Opcodes.ATHROW) {
            exitsAt.add(position);
            justLeft = true;
        } else if (opcode == Opcodes.MONITORENTER) {
            monitorEntersAt.add(position);
        }
        if (opcode == Opcodes.POP && discarded != null && discarded.hasDiscardVariant()) {
            // The instruction after a substituted offer is a POP exactly when the caller
            // discarded the boolean, which is the defect itself (#454). The hook takes the one
            // category-1 value the POP would have taken and returns nothing, so the frame
            // after it is the frame after the POP: no branch, no handler, no new frames.
            String placed = discarded.placesTheDiscard() ? discarded.placedHookDescriptor() : null;
            if (placed != null) {
                super.visitLdcInsn(place());
            }
            super.visitMethodInsn(Opcodes.INVOKESTATIC, discarded.hookOwnerInternalName(),
                    discarded.discardHookName(),
                    placed != null ? placed : discarded.discardHookDescriptor(), false);
            return;
        }
        super.visitInsn(opcode);
    }

    // --- Everything below clears the lookahead and delegates. The list is every visit method
    //     MethodVisitor declares, minus the deprecated four-argument visitMethodInsn (which
    //     ASM routes through the five-argument one above) - and a test enumerates the class
    //     to keep it that way, because a method missing here is the stale-flag VerifyError.

    @Override
    public void visitParameter(String name, int access) {
        justSubstituted = null;
        super.visitParameter(name, access);
    }

    @Override
    public AnnotationVisitor visitAnnotationDefault() {
        justSubstituted = null;
        return super.visitAnnotationDefault();
    }

    @Override
    public AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
        justSubstituted = null;
        return super.visitAnnotation(descriptor, visible);
    }

    @Override
    public AnnotationVisitor visitTypeAnnotation(int typeRef, TypePath typePath, String descriptor, boolean visible) {
        justSubstituted = null;
        return super.visitTypeAnnotation(typeRef, typePath, descriptor, visible);
    }

    @Override
    public void visitAnnotableParameterCount(int parameterCount, boolean visible) {
        justSubstituted = null;
        super.visitAnnotableParameterCount(parameterCount, visible);
    }

    @Override
    public AnnotationVisitor visitParameterAnnotation(int parameter, String descriptor, boolean visible) {
        justSubstituted = null;
        return super.visitParameterAnnotation(parameter, descriptor, visible);
    }

    @Override
    public void visitAttribute(Attribute attribute) {
        justSubstituted = null;
        super.visitAttribute(attribute);
    }

    @Override
    public void visitCode() {
        justSubstituted = null;
        super.visitCode();
    }

    /**
     * Whether the enclosing method's monitor can be pushed here: the class for a synchronized
     * static method, or {@code this} for an instance method while local 0 holds it, both as the
     * method's own stores and as the frame in force see it. A synchronized method whose frame
     * dropped this gets the plain hook, which a missing monitor only makes less precise.
     */
    private boolean enclosingMonitorLoadable() {
        return enclosingIsStatic ? enclosingIsSynchronized : thisIsLoadable && thisInFrame;
    }

    @Override
    public void visitFrame(int type, int numLocal, Object[] local, int numStack, Object[] stack) {
        justSubstituted = null;
        switch (type) {
            case Opcodes.F_NEW, Opcodes.F_FULL -> {
                frameLocals = numLocal;
                thisInFrame = numLocal > 0 && local[0] instanceof String;
            }
            case Opcodes.F_APPEND -> frameLocals += numLocal;
            case Opcodes.F_CHOP -> {
                frameLocals -= numLocal;
                if (frameLocals <= 0) {
                    thisInFrame = false;
                }
            }
            default -> { }
        }
        super.visitFrame(type, numLocal, local, numStack, stack);
    }

    @Override
    public void visitIntInsn(int opcode, int operand) {
        justSubstituted = null;
        nextInstruction();
        super.visitIntInsn(opcode, operand);
    }

    @Override
    public void visitVarInsn(int opcode, int varIndex) {
        justSubstituted = null;
        nextInstruction();
        if (opcode == Opcodes.ALOAD && loopHookTarget != null) {
            justRead = "v" + varIndex + "#" + storesByLocal.getOrDefault(varIndex, 0);
        } else if (opcode >= Opcodes.ISTORE && opcode <= Opcodes.ASTORE) {
            storesByLocal.merge(varIndex, 1, Integer::sum);
        }
        if (varIndex == 0 && opcode >= Opcodes.ISTORE && opcode <= Opcodes.ASTORE) {
            thisIsLoadable = false;
        }
        super.visitVarInsn(opcode, varIndex);
    }

    @Override
    public void visitTypeInsn(int opcode, String type) {
        justSubstituted = null;
        nextInstruction();
        super.visitTypeInsn(opcode, type);
    }

    @Override
    public void visitFieldInsn(int opcode, String owner, String name, String descriptor) {
        justSubstituted = null;
        String receiver = nextInstruction();
        if (opcode == Opcodes.GETSTATIC && loopHookTarget != null) {
            justRead = owner + "." + name;
        } else if (opcode == Opcodes.GETFIELD && receiver != null) {
            justRead = receiver + "." + owner + "." + name;
        }
        super.visitFieldInsn(opcode, owner, name, descriptor);
    }

    @Override
    public void visitInvokeDynamicInsn(String name, String descriptor, Handle bootstrapMethodHandle, Object... bootstrapMethodArguments) {
        justSubstituted = null;
        nextInstruction();
        Target target = methodReferenceTarget(bootstrapMethodHandle, bootstrapMethodArguments);
        if (target == null) {
            super.visitInvokeDynamicInsn(name, descriptor, bootstrapMethodHandle,
                    bootstrapMethodArguments);
            return;
        }
        Object[] redirected = bootstrapMethodArguments.clone();
        redirected[1] = new Handle(Opcodes.H_INVOKESTATIC, target.hookOwnerInternalName(),
                target.hookMethodName(), target.hookDescriptor(), false);
        super.visitInvokeDynamicInsn(name, target.isStatic() ? descriptor
                        : LambdaImplementations.capturingReceiverAs(descriptor,
                                Type.getArgumentTypes(target.hookDescriptor())[0].getInternalName()),
                bootstrapMethodHandle, redirected);
    }

    /** {@return whether this is a method reference that is made to name a hook} */
    boolean redirects(Handle bootstrap, Object[] arguments) {
        return methodReferenceTarget(bootstrap, arguments) != null;
    }

    /**
     * {@return the table entry a method reference in this {@code invokedynamic} names, or {@code null}}
     *
     * <p>A method reference such as {@code builder::append} is not an {@code invokevirtual}.
     * javac emits an {@code invokedynamic} to {@code LambdaMetafactory} whose second bootstrap
     * argument is a handle to {@code StringBuilder.append(String)}, and the JVM makes the call
     * from a hidden class it spins at link time, which no agent can weave. So the call was
     * never observed, whatever the table said (#550). Replacing that handle with a static
     * handle to the hook moves the call back into view: the factory accepts a static
     * implementation whose first parameter is the receiver for both a bound reference
     * ({@code builder::append}, receiver captured) and an unbound one
     * ({@code StringBuilder::append}, receiver passed), and the hook's descriptor is the
     * matched call's with the receiver prepended, so the lambda's shape is unchanged.
     *
     * @param bootstrap the bootstrap method handle
     * @param arguments the bootstrap arguments as ASM decoded them
     */
    private @org.jspecify.annotations.Nullable Target methodReferenceTarget(Handle bootstrap,
                                                                           Object[] arguments) {
        Handle implementation = LambdaImplementations.replaceableImplementation(bootstrap, arguments);
        return implementation == null ? null : targetForReference(implementation);
    }

    /**
     * {@return the table entry a method-reference handle names, or {@code null}}
     *
     * <p>The same matching as an invocation instruction: name and full descriptor, and an
     * owner assignable to the entry's type for a virtual or interface handle, or one that has the
     * method from that type for a static one.
     *
     * @param implementation the lambda factory's implementation handle
     */
    private @org.jspecify.annotations.Nullable Target targetForReference(Handle implementation) {
        int tag = implementation.getTag();
        boolean virtual = tag == Opcodes.H_INVOKEVIRTUAL || tag == Opcodes.H_INVOKEINTERFACE;
        boolean isStaticHandle = tag == Opcodes.H_INVOKESTATIC;
        if (!virtual && !isStaticHandle) {
            return null;
        }
        for (Target target : targets) {
            if (!implementation.getName().equals(target.methodName())
                    || !implementation.getDesc().equals(target.callSiteDescriptor())) {
                continue;
            }
            if (virtual && !target.isStatic()
                    && ownerIsAssignable(implementation.getOwner(), target)) {
                return target;
            }
            if (isStaticHandle && target.isStatic()
                    && inheritsStatic(implementation.getOwner(), target)) {
                return target;
            }
        }
        return null;
    }

    private static boolean isConditionalJump(int opcode) {
        return (opcode >= Opcodes.IFEQ && opcode <= Opcodes.IF_ACMPNE)
                || opcode == Opcodes.IFNULL
                || opcode == Opcodes.IFNONNULL;
    }

    /**
     * {@return whether a conditional jump between {@code from} and {@code to} leaves past this
     * point, which is a while loop's own test jumping to its exit} (#1551). At a back-edge, a
     * target not yet visited lies beyond it; an {@code if} inside a do/while body jumps to a
     * label inside the body, which the back-edge has already passed.
     */
    private boolean hasExitTestBetween(int from, int to) {
        for (Map.Entry<Integer, Label> jump : conditionalJumpTargets.entrySet()) {
            int pos = jump.getKey();
            if (pos > from && pos < to && !labelsVisitedAt.containsKey(jump.getValue())) {
                return true;
            }
        }
        return false;
    }

    private boolean hasConditionalJumpBetween(int from, int to) {
        for (int pos : conditionalJumpsAt) {
            if (pos > from && pos < to) {
                return true;
            }
        }
        return false;
    }

    /**
     * {@return whether a conditional back-edge closes a rotated predicate loop}
     *
     * <p>A compiler that rotates loops emits {@code goto test; body; test: if (...) goto
     * body}, so a correct {@code while} closes with the test itself and puts it after the
     * wait - the shape the goto half of the rule was written to refuse (#710). What tells the
     * two apart is the jump into the loop: a rotated loop reads its predicate before it runs
     * the body, so an unconditional {@code goto} sits immediately in front of the loop head
     * and lands on the test. A {@code do}/{@code while} falls straight into its body and has
     * no such jump, which is why it stays unmarked here as it does under javac.
     *
     * <p>The entry jump also has to land inside the loop, after the wait. A {@code break}
     * compiled in front of a {@code do}/{@code while} leaves a {@code goto} in front of the
     * loop head too, but one that jumps clear of the loop: its target is still ahead of the
     * reader and so has no recorded position, which is what tells the two apart. Every label
     * that does have one was visited before this back-edge, so being after the wait is the
     * whole of the range.
     *
     * @param headAt the position the back-edge target was visited at
     */
    private boolean closesRotatedLoop(int headAt) {
        Label entry = unconditionalJumpsAt.get(headAt - 1);
        if (entry == null) {
            return false;
        }
        Integer testAt = labelsVisitedAt.get(entry);
        return testAt != null && testAt > loopTrackedAt;
    }

    /**
     * {@return whether the conditional jump right in front of a do/while's head tests the
     * loop's own predicate before the first wait} (#1605)
     *
     * <p>Two shapes do. {@code if (done) return; do { wait(); } while (!done);} jumps onto the
     * loop's head on the same condition the back-edge repeats it on, and what falls through
     * leaves. {@code if (!done) { do { wait(); } while (!done); }} jumps past the whole loop,
     * whose end the back-edge has not reached yet, on the opposite condition. cache2k's
     * {@code Entry.waitForProcessing} is the first. The opcodes stand in for the predicate: a
     * guard on another condition, or an {@code if} that falls into the loop either way, waits
     * before it reads the predicate and stays unmarked, as an unguarded do/while does (#707).
     *
     * @param headAt         the position the back-edge target was visited at
     * @param backEdgeOpcode the back-edge's own conditional jump
     */
    private boolean guardsItsEntry(int headAt, int backEdgeOpcode) {
        // Only labels may stand between the guard and the head: a return inside a
        // synchronized block leaves a monitor exit and an exception-range label there.
        int guardAt = headAt - 1;
        while (guardAt >= 0 && labelPositions.contains(guardAt)) {
            guardAt--;
        }
        Label target = conditionalJumpTargets.get(guardAt);
        Integer guard = conditionalJumpOpcodes.get(guardAt);
        if (target == null || guard == null) {
            return false;
        }
        Integer landsAt = labelsVisitedAt.get(target);
        if (landsAt != null && landsAt > guardAt && landsAt <= headAt) {
            // It lands on the loop, or on straight-line code into it, such as the
            // `boolean interrupted = false` cache2k sets between its guard and its do.
            // Nothing but labels stands between the guard and the head, so landing there
            // runs straight into the loop.
            if (guard != backEdgeOpcode) {
                return false;
            }
            for (int at = guardAt + 1; at <= landsAt; at++) {
                if (exitsAt.contains(at)) {
                    return true; // what falls through the guard leaves
                }
            }
            return false;
        }
        return !labelsVisitedAt.containsKey(target) && guard == inverse(backEdgeOpcode);
    }

    /**
     * {@return whether the loop reads one predicate before its first wait and again after each
     * wait, whichever test closes it} (#1725)
     *
     * <p>{@code if (done) return; for (;;) { wait(t); if (done) return; if (late) return; }} closes
     * with the deadline test, so the back-edge says nothing about {@code done}. Apache MINA
     * SSHD's {@code DefaultSshFuture.await0} is this shape. Unlike {@link #guardsItsEntry}, the
     * two tests must read the same field or call, not only use the same opcode. Anything that
     * could reach the wait past either test, or give up the monitor in between, is refused.
     *
     * @param headAt the position the back-edge target was visited at
     */
    private boolean readsItsPredicateAroundTheWait(int headAt) {
        for (int waitAt : trackedPositions) {
            if (waitAt > headAt && waitAt != loopTrackedAt) {
                return false; // two waits: the tests would have to cover each
            }
        }
        for (int testAt : conditionalJumpReads.keySet()) {
            String predicate = testAt > loopTrackedAt ? staysWhile(testAt) : null;
            if (predicate != null && everyWakeupReaches(testAt)) {
                for (int guardAt : conditionalJumpReads.keySet()) {
                    if (guardAt < headAt && predicate.equals(staysWhile(guardAt))
                            && everyEntryPasses(guardAt, headAt)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /**
     * {@return what must hold for a test not to leave, as its opcode and what it reads, or
     * {@code null} when neither way out of it leaves} A test leaves by jumping past this point,
     * or by falling into code that only leaves.
     */
    private @org.jspecify.annotations.Nullable String staysWhile(int testAt) {
        String tested = conditionalJumpReads.get(testAt);
        Label target = conditionalJumpTargets.get(testAt);
        Integer opcode = conditionalJumpOpcodes.get(testAt);
        if (tested == null || target == null || opcode == null) {
            return null;
        }
        Integer landsAt = labelsVisitedAt.get(target);
        if (landsAt == null) {
            return inverse(opcode) + tested;
        }
        boolean fallsIntoALeave = landsAt > testAt && labelsAfterALeave.contains(landsAt)
                && everyJumpStaysWithin(testAt, testAt, landsAt - 1);
        return fallsIntoALeave ? opcode + tested : null;
    }

    /**
     * {@return whether every jump made after {@code from} and up to {@code to} lands after
     * {@code floor} and up to {@code to}, or past this point}
     */
    private boolean everyJumpStaysWithin(int from, int floor, int to) {
        for (Edge edge : edges) {
            Integer landsAt = labelsVisitedAt.get(edge.to());
            if (edge.from() > from && edge.from() <= to && landsAt != null
                    && (landsAt <= floor || landsAt > to)) {
                return false;
            }
        }
        return true;
    }

    /** {@return whether a thread back from the wait cannot go round again without the test at {@code testAt}} */
    private boolean everyWakeupReaches(int testAt) {
        return everyJumpStaysWithin(loopTrackedAt, loopTrackedAt, testAt - 1)
                && !handlerStartsBetween(testAt, position);
    }

    /** {@return whether the loop is entered only past the test at {@code guardAt}, with the monitor kept since} */
    private boolean everyEntryPasses(int guardAt, int headAt) {
        if (handlerStartsBetween(guardAt, headAt)) {
            return false;
        }
        for (Edge edge : edges) {
            Integer at = labelsVisitedAt.get(edge.to());
            if (edge.from() < guardAt && at != null && at > guardAt && at <= headAt) {
                return false;
            }
        }
        for (int enterAt : monitorEntersAt) {
            if (enterAt > guardAt) {
                return false;
            }
        }
        for (int waitAt : trackedPositions) {
            if (waitAt > guardAt && waitAt < headAt) {
                return false;
            }
        }
        return true;
    }

    private boolean handlerStartsBetween(int from, int to) {
        for (Label handler : handlers) {
            Integer at = labelsVisitedAt.get(handler);
            if (at != null && at > from && at <= to) {
                return true;
            }
        }
        return false;
    }

    /** Records where a switch may go: it always leaves the line. */
    private void switchInstruction(Label dflt, Label... labels) {
        nextInstruction();
        justLeft = true;
        edges.add(new Edge(position, dflt));
        for (Label label : labels) {
            edges.add(new Edge(position, label));
        }
    }

    /** Every instruction ends what the one before it left behind. {@return what was just read} */
    private @org.jspecify.annotations.Nullable String nextInstruction() {
        String read = justRead;
        justRead = null;
        justLeft = false;
        return read;
    }

    /** {@return the conditional jump that tests the opposite condition} */
    private static int inverse(int opcode) {
        if (opcode == Opcodes.IFNULL) {
            return Opcodes.IFNONNULL;
        }
        if (opcode == Opcodes.IFNONNULL) {
            return Opcodes.IFNULL;
        }
        // IFEQ..IF_ACMPNE come in pairs: IFEQ, IFNE; IFLT, IFGE; IFGT, IFLE; and so on.
        return (opcode - Opcodes.IFEQ) % 2 == 0 ? opcode + 1 : opcode - 1;
    }

    @Override
    public void visitJumpInsn(int opcode, Label label) {
        Target tested = justSubstituted;
        justSubstituted = null;
        String read = nextInstruction();
        if (tested != null && tested.hasTestedVariant() && opcode == Opcodes.IFNE) {
            // An IFNE right after the call jumps away on true, so the code it falls into runs
            // only on false: the caller wrote code for that case, which is it handling the
            // result (#1501). An IFEQ is the opposite, if (latch.await(..)) { work }, which
            // skips the work on a timeout and is the defect. The hook takes the boolean and
            // returns it, so the jump consumes what it would have: no branch, no frame.
            super.visitMethodInsn(Opcodes.INVOKESTATIC, tested.hookOwnerInternalName(),
                    tested.testedHookName(), tested.testedHookDescriptor(), false);
        }
        if (labelsVisitedAt.containsKey(label)) {
            sawBackwardJump = true;
        }
        Target tracked = loopTracked;
        if (tracked != null) {
            // A jump back to a label visited before the tracked call comes over it, and
            // marks a loop around a wait (#694). Two things have to hold for that loop to
            // be the predicate loop a correct wait belongs in, and each rules out one shape
            // that waits before it has ever read the predicate (#707):
            //
            //   - the back-edge is an unconditional goto. javac puts a while loop's test at
            //     the top and closes the loop with a goto; in do { wait(); } while (!ready)
            //     the back-edge is the test itself, a conditional jump. That is
            //     DoWhileWaitHandOffBean, the twin of LoopWaitHandOffBean.
            //   - a conditional jump stands between the loop's head and the wait, so the
            //     thread reads something before it blocks. A loop closed by continue has the
            //     goto but not that test. WaitLoopShapesSample.continueLoop, and
            //     endlessWait, which no fixture can run.
            //
            // A compiler that rotates loops closes a correct while with the test itself, so
            // the goto half would refuse it and report the wait. ECJ does exactly that, and
            // closesRotatedLoop is the third case: a conditional back-edge whose loop head is
            // entered by a goto that lands on the test (#710). javac and kotlinc 2.4.10 do
            // not rotate, so for them that case never fires.
            //
            // The hook goes in front of the jump and takes nothing, so a conditional jump
            // still finds its operands, no branch or frame is added, and it runs whether or
            // not the jump is taken.
            Integer visitedAt = labelsVisitedAt.get(label);
            // A conditional back-edge marks too when the loop's own exit test stands before
            // the wait: javac compiles while (!done) { wait(t); if (late) return; } with the
            // deadline test jumping straight back to the head, no goto (#1551). A do/while
            // has no such test before it waits; an if in its body jumps within the body.
            boolean judged = visitedAt != null && visitedAt < loopTrackedAt
                    && (opcode == Opcodes.GOTO
                            ? hasConditionalJumpBetween(visitedAt, loopTrackedAt)
                                    || readsItsPredicateAroundTheWait(visitedAt)
                            : isConditionalJump(opcode)
                                    && (hasExitTestBetween(visitedAt, loopTrackedAt)
                                            || closesRotatedLoop(visitedAt)
                                            || guardsItsEntry(visitedAt, opcode)
                                            || readsItsPredicateAroundTheWait(visitedAt)));
            Boolean settled = (enclosedOut == null && visitedAt != null) ? settledDecisions.get(label) : null;
            boolean marks = settled != null ? settled : judged;
            if (visitedAt != null && visitedAt < loopTrackedAt) {
                loopDecisions.put(label, judged); // the last back-edge of the head has the final word
            }
            if (enclosedOut != null) {
                // Every tracked call between the loop's head and this jump is inside it.
                Set<Integer> inside = new HashSet<>();
                if (judged) {
                    int head = java.util.Objects.requireNonNull(visitedAt);
                    for (int i = 0; i < trackedPositions.size(); i++) {
                        if (trackedPositions.get(i) > head) {
                            inside.add(i);
                        }
                    }
                    enclosedByHead.put(label, inside);
                } else {
                    enclosedByHead.remove(label);
                }
            }
            if (marks && enclosedOut == null) {
                super.visitMethodInsn(Opcodes.INVOKESTATIC, tracked.hookOwnerInternalName(),
                        tracked.loopBackEdgeHookName(), "()V", false);
            }
        }
        if (isConditionalJump(opcode)) {
            conditionalJumpsAt.add(position);
            conditionalJumpTargets.put(position, label);
            conditionalJumpOpcodes.put(position, opcode);
            boolean oneOperand = opcode <= Opcodes.IFLE || opcode >= Opcodes.IFNULL;
            if (oneOperand && read != null && read.indexOf('.') >= 0) { // a bare local is no shared state
                conditionalJumpReads.put(position, read);
            }
            edges.add(new Edge(position, label));
            position++;
        } else if (opcode == Opcodes.GOTO) {
            unconditionalJumpsAt.put(position, label);
            edges.add(new Edge(position, label));
            justLeft = true;
            position++;
        }
        super.visitJumpInsn(opcode, label);
    }

    @Override
    public void visitLabel(Label label) {
        justSubstituted = null;
        justRead = null;
        if (justLeft) {
            labelsAfterALeave.add(position);
        }
        labelPositions.add(position);
        labelsVisitedAt.put(label, position);
        position++;
        super.visitLabel(label);
    }

    @Override
    public void visitLdcInsn(Object value) {
        justSubstituted = null;
        nextInstruction();
        super.visitLdcInsn(value);
    }

    @Override
    public void visitIincInsn(int varIndex, int increment) {
        justSubstituted = null;
        nextInstruction();
        storesByLocal.merge(varIndex, 1, Integer::sum);
        if (varIndex == 0) {
            thisIsLoadable = false;
        }
        super.visitIincInsn(varIndex, increment);
    }

    @Override
    public void visitTableSwitchInsn(int min, int max, Label dflt, Label... labels) {
        justSubstituted = null;
        switchInstruction(dflt, labels);
        conditionalJumpsAt.add(position);
        position++;
        super.visitTableSwitchInsn(min, max, dflt, labels);
    }

    @Override
    public void visitLookupSwitchInsn(Label dflt, int[] keys, Label[] labels) {
        justSubstituted = null;
        switchInstruction(dflt, labels);
        conditionalJumpsAt.add(position);
        position++;
        super.visitLookupSwitchInsn(dflt, keys, labels);
    }

    @Override
    public void visitMultiANewArrayInsn(String descriptor, int numDimensions) {
        justSubstituted = null;
        nextInstruction();
        super.visitMultiANewArrayInsn(descriptor, numDimensions);
    }

    @Override
    public AnnotationVisitor visitInsnAnnotation(int typeRef, TypePath typePath, String descriptor, boolean visible) {
        justSubstituted = null;
        return super.visitInsnAnnotation(typeRef, typePath, descriptor, visible);
    }

    @Override
    public void visitTryCatchBlock(Label start, Label end, Label handler, String type) {
        justSubstituted = null;
        handlers.add(handler);
        super.visitTryCatchBlock(start, end, handler, type);
    }

    @Override
    public AnnotationVisitor visitTryCatchAnnotation(int typeRef, TypePath typePath, String descriptor, boolean visible) {
        justSubstituted = null;
        return super.visitTryCatchAnnotation(typeRef, typePath, descriptor, visible);
    }

    @Override
    public void visitLocalVariable(String name, String descriptor, String signature, Label start, Label end, int index) {
        justSubstituted = null;
        super.visitLocalVariable(name, descriptor, signature, start, end, index);
    }

    @Override
    public AnnotationVisitor visitLocalVariableAnnotation(int typeRef, TypePath typePath, Label[] start, Label[] end, int[] index, String descriptor, boolean visible) {
        justSubstituted = null;
        return super.visitLocalVariableAnnotation(typeRef, typePath, start, end, index, descriptor, visible);
    }

    @Override
    public void visitLineNumber(int line, Label start) {
        justSubstituted = null;
        this.line = line;
        super.visitLineNumber(line, start);
    }

    @Override
    public void visitMaxs(int maxStack, int maxLocals) {
        justSubstituted = null;
        super.visitMaxs(maxStack, maxLocals);
    }

    @Override
    public void visitEnd() {
        justSubstituted = null;
        if (enclosedOut != null) {
            // Only the heads whose last back-edge still marks enclose anything (#1733).
            for (Map.Entry<Label, Set<Integer>> head : enclosedByHead.entrySet()) {
                if (Boolean.TRUE.equals(loopDecisions.get(head.getKey()))) {
                    enclosedOut.addAll(head.getValue());
                }
            }
        }
        if (sawBackwardJump && enclosedOut == null) {
            // Only now is it known that this method has a loop at all, which is what makes an
            // unresolved call worth remembering (#715). A dry replay hands nothing over.
            for (String signature : unresolvedCalls) {
                StaleCallerRetransformer.recordUnresolvedCall(owningClassInternalName, signature);
            }
        }
        super.visitEnd();
    }

    /**
     * {@return whether the invocation's owner is a subtype of the target's receiver type}
     *
     * <p>An owner the pool cannot resolve is treated as not assignable: the call is left
     * untouched and simply not recorded, which can only lose an observation. Resolving is
     * name-based and never loads the class, the same constraint the field weaver's
     * volatile lookup documents.
     */
    private boolean ownerIsAssignable(String owner, Target target) {
        if (owner.charAt(0) == '[') {
            return false;
        }
        String key = owner + '>' + target.receiverType().getName();
        Boolean cached = assignable.get(key);
        if (cached != null) {
            return cached;
        }
        boolean answer;
        try {
            TypePool.Resolution resolution = typePool.describe(owner.replace('/', '.'));
            answer = resolution.isResolved()
                    && resolution.resolve().isAssignableTo(target.receiverType());
        } catch (RuntimeException resolutionFailed) {
            answer = false;
        }
        assignable.put(key, answer);
        return answer;
    }

    /**
     * {@return whether a static call that names {@code owner} runs the method of the target's type} The JVM takes the
     * first class up from {@code owner} that declares it. One that cannot be resolved answers no, as for a receiver.
     */
    private boolean inheritsStatic(String owner, Target target) {
        if (owner.equals(target.receiverType().getInternalName())) {
            return true;
        }
        if (!ownerIsAssignable(owner, target)) {
            return false;
        }
        String key = owner + "." + target.methodName() + target.callSiteDescriptor();
        Boolean cached = assignable.get(key);
        if (cached != null) {
            return cached;
        }
        boolean answer;
        try {
            TypeDescription type = typePool.describe(owner.replace('/', '.')).resolve();
            while (type != null && !type.equals(target.receiverType()) && !declares(type, target)) {
                TypeDescription.Generic above = type.getSuperClass();
                type = above == null ? null : above.asErasure();
            }
            answer = target.receiverType().equals(type);
        } catch (RuntimeException resolutionFailed) {
            answer = false;
        }
        assignable.put(key, answer);
        return answer;
    }

    private static boolean declares(TypeDescription type, Target target) {
        for (MethodDescription method : type.getDeclaredMethods()) {
            if (method.getInternalName().equals(target.methodName())
                    && method.getDescriptor().equals(target.callSiteDescriptor())) {
                return true;
            }
        }
        return false;
    }
}
