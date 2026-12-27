package se.deversity.asynctest.agent;

import net.bytebuddy.asm.AsmVisitorWrapper;
import net.bytebuddy.description.field.FieldDescription;
import net.bytebuddy.description.field.FieldList;
import net.bytebuddy.description.method.MethodList;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.implementation.Implementation;
import net.bytebuddy.jar.asm.AnnotationVisitor;
import net.bytebuddy.jar.asm.Attribute;
import net.bytebuddy.jar.asm.ClassVisitor;
import net.bytebuddy.jar.asm.ClassWriter;
import net.bytebuddy.jar.asm.Handle;
import net.bytebuddy.jar.asm.Label;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import net.bytebuddy.jar.asm.Type;
import net.bytebuddy.jar.asm.TypePath;
import net.bytebuddy.matcher.ElementMatchers;
import net.bytebuddy.pool.TypePool;

import java.lang.invoke.LambdaMetafactory;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.function.Consumer;

/**
 * Finds a {@code catch (InterruptedException e)} that swallows the interrupt, and tells the library
 * when the method holding it runs.
 *
 * <p>An interrupt is the one cancellation signal a thread gets, and catching
 * {@code InterruptedException} clears it. A handler that neither rethrows nor calls
 * {@code Thread.currentThread().interrupt()} leaves every caller up the stack unable to see that
 * the thread was asked to stop. It is the most common concurrency defect static analysers report,
 * and the library's two detectors for it fired only when the body recorded the catch itself.
 *
 * <p>A handler runs only when an interrupt arrives, which a test seldom delivers, so waiting for one
 * would almost never report anything. The handler's shape is in the bytecode, though, so this
 * visitor reads it. A method whose code declares a handler for {@code InterruptedException} is
 * buffered whole, and each such handler is followed through the method's control flow from its
 * first instruction:
 * <ul>
 *   <li>a path that reaches an {@code ATHROW} hands the exception, or a wrapper of it, on, unless an
 *       outer catch of the same method takes the wrapper (#1761);</li>
 *   <li>a call that takes an exception and whose name says it throws ({@code throwException},
 *       {@code sneakyThrow}, {@code rethrow}) hands it on too, and ends that path (#1821);</li>
 *   <li>a call to a method named {@code interrupt}, or to a helper whose name mentions an
 *       interrupt other than {@code interrupted}, {@code isInterrupted} and the
 *       {@code *Interruptibly} family, restores it and ends that path. The walk goes on through
 *       the method's ordinary code: Guava's {@code Uninterruptibles} notes the interrupt in a
 *       local, goes on waiting, and restores the flag in a {@code finally} guarded by that local,
 *       which the walk follows by tracking the locals a constant made non-zero (#996). A walk
 *       starts with what every path into its handler has set, so a retry's own handler, nested in
 *       one that set the flag, knows the flag is set (#1843);</li>
 *   <li>a handler with a path to a return that passes no such call swallows the interrupt:
 *       the caller never learns of it. A {@code run()} that returns is the one exception, a
 *       thread's own loop exiting on interrupt being its interruption policy.</li>
 * </ul>
 * A path the bounded walk does not finish is not reported, so the rule errs toward silence.
 *
 * <p>A second walk finds a handler that restores the flag and then goes round its loop, back into
 * the range it protects, with no throw, return or read of the flag on the way (#2009). With the
 * flag set the blocking call there throws at once, so the loop skips what is left of it. Such a
 * method's code starts with an {@code LDC} of those handlers' locations and a call of
 * {@value #RETRYING_HOOK}. Each {@code Thread.currentThread().interrupt()} on such a path, or
 * {@code interrupt()} on a non-parameter local slot every store to which is
 * {@code Thread.currentThread()} (#2118), is followed by an {@code LDC} of the same locations, an {@code LDC} of its handler's location and a
 * call of {@value #RETRIED_HOOK}, so a handler that restores the flag twice in one call is seen to:
 * the retried call threw at once. A catch shared with other exceptions counts only the runs that
 * restored, and the walk ends at a local the loop condition reads, as {@link #HOOK}'s walk does.
 *
 * <p>When at least one handler swallows, the method's code starts with an {@code LDC} of the
 * handlers' locations, {@code Owner.method:line} joined by commas, and a call to the hook, which
 * reports each location once per run when the method runs on a run's thread. One value and a static
 * call before the first instruction: no branch, no new frame, no member, so only {@code maxStack}
 * grows ({@code COMPUTE_MAXS}) and the class stays safe to retransform. A method with no such
 * handler is streamed through after its handlers are read, so only a method that declares one is
 * buffered.
 *
 * <p>To follow where a thread's interrupt flag came from (#1964), every method of a woven class,
 * streamed or buffered, gets three more insertions: a {@code DUP}, an {@code LDC} of the catch's
 * location or an {@code ACONST_NULL}, and a call of {@value #CAUGHT_HOOK} before the first
 * instruction of each catch of {@code InterruptedException}, {@code Exception} or
 * {@code Throwable}, and of each finally; an {@code LDC} of the location and a call of {@value #SET_HOOK} right before
 * each {@code Thread.currentThread().interrupt()}; a {@code DUP} of the receiver, an {@code LDC} of
 * the location and a call of {@value #SET_ON_HOOK} right before every other {@code Thread.interrupt()}
 * call site owned by {@code Thread} or a subclass of it (#2118), {@code super.interrupt()} included
 * (#2146), which hands it on when the receiver
 * is the calling thread (#2098); an {@code LDC} of the location before each {@code invokedynamic}
 * linking {@code self::interrupt}, whose target becomes {@value #REFERENCE_HOOK} with the location
 * captured beside the thread (#2118), and before each linking an unbound {@code Thread::interrupt},
 * whose target becomes {@value #UNBOUND_REFERENCE_HOOK} with the location its one captured value
 * (#2146); and a {@code DUP} and a call of
 * {@value #CLEARED_HOOK} right after each {@code Thread.interrupted()}, {@value #CLEARED_REFERENCE_HOOK} being the target of
 * a {@code Thread::interrupted} instead (#2301). A finally's start gets the
 * catch insertion too, with no location (#2117 review). A call of {@value #PROBE_HOOK}, taking and
 * leaving nothing, goes before each call (not a constructor, an {@code invokedynamic} or a
 * {@code Thread.interrupt()}) inside a range a loop-leaving catch protects (#2117). A catch gets its location
 * when a third walk finds it leaves the loop around its range: a backward jump spans the whole
 * range, and every path from each range it protects returns or throws without coming back into it
 * or reading the flag. The catch's start holds only the exception, so the insertion there takes
 * the stack from one value to three, which {@code COMPUTE_MAXS} counts; an analysis that reads the
 * method before the writer must compute its own maxs.
 */
final class InterruptHandlerWeaver implements AsmVisitorWrapper {

    /** The library class the inserted call lands in. */
    static final String HOOKS = "se.deversity.asynctest.AgentThreadHooks";

    /** Takes the comma-joined locations of the method's swallowing handlers. */
    static final String HOOK = "interruptSwallowingMethodEntered";

    /** Takes the comma-joined locations of the method's retrying handlers (#2009). */
    static final String RETRYING_HOOK = "interruptRetryingMethodEntered";

    /** Takes the method's retrying handlers, as the method start named them, and the restoring handler's location (#2009). */
    static final String RETRIED_HOOK = "interruptRetryingFlagRestored";

    /** Takes what a catch of InterruptedException, Exception or Throwable caught, and the loop its catch leaves, or null (#1964). */
    static final String CAUGHT_HOOK = "interruptCaught";

    /** Takes where a {@code Thread.currentThread().interrupt()} ran (#1964). */
    static final String SET_HOOK = "interruptSetOnThisThread";

    /** Runs after each {@code Thread.interrupted()} (#1964). */
    static final String CLEARED_HOOK = "interruptFlagCleared";

    /** Replaces {@code Thread.interrupted} as the target of a method reference (#2301). */
    static final String CLEARED_REFERENCE_HOOK = "interruptedThroughAMethodReference";

    /** Takes the receiver and the location of every other {@code Thread.interrupt()} (#2098). */
    static final String SET_ON_HOOK = "interruptSetOnThread";

    /**
     * Replaces {@code Thread.interrupt} as the target of a method reference bound to a thread,
     * {@code self::interrupt}, taking the receiver and the location, and interrupts it (#2118).
     */
    static final String REFERENCE_HOOK = "interruptThroughAMethodReference";

    /**
     * Replaces {@code Thread.interrupt} as the target of an unbound {@code Thread::interrupt},
     * taking a location captured at the link and the thread the reference is applied to, and
     * interrupts it (#2146).
     */
    static final String UNBOUND_REFERENCE_HOOK = "interruptThroughAnUnboundReference";

    /** Runs right before each call inside a range a loop-leaving catch of InterruptedException protects (#2117). */
    static final String PROBE_HOOK = "interruptCallProtected";

    private static final String SET_ON_DESCRIPTOR = "(Ljava/lang/Thread;Ljava/lang/String;)V";

    /** The unbound reference's hook: the captured location first, then the thread it is applied to. */
    private static final String UNBOUND_DESCRIPTOR = "(Ljava/lang/String;Ljava/lang/Thread;)V";

    /**
     * {@return whether a call is the {@value #PROBE_HOOK} probe this weaver inserted}: a static
     * {@code ()V} that takes and leaves nothing, which a weaver reading the method after this one
     * must step over, since it stands between a receiver's load and its call (#2117 review).
     */
    static boolean isProbe(int opcode, String owner, String name, String descriptor) {
        return opcode == Opcodes.INVOKESTATIC && PROBE_HOOK.equals(name) && "()V".equals(descriptor)
                && owner.endsWith("/AgentThreadHooks");
    }

    private static final String HOOK_DESCRIPTOR = "(Ljava/lang/String;)V";

    private static final String CAUGHT_DESCRIPTOR = "(Ljava/lang/Throwable;Ljava/lang/String;)V";

    private static final String RETRIED_DESCRIPTOR = "(Ljava/lang/String;Ljava/lang/String;)V";

    private static final String INTERRUPTED_EXCEPTION = "java/lang/InterruptedException";

    /** How many instructions one handler's walk may visit before it gives up, unreported. */
    private static final int MAX_WALK = 4_096;

    private final String hookOwner;
    private final Module hookModule;

    private InterruptHandlerWeaver(Class<?> hooks) {
        this.hookOwner = hooks.getName().replace('.', '/');
        this.hookModule = hooks.getModule();
    }

    /**
     * {@return the visitor, calling the hook on {@code hooks}}
     *
     * @param hooks the class holding the hook, resolved in the weaving class loader; one without the
     *              hook, or declaring it with another shape, is a version skew between agent and
     *              library, refused here rather than woven into a call that would fail in user code
     */
    static InterruptHandlerWeaver of(Class<?> hooks) {
        requireHook(hooks, HOOK, String.class);
        requireHook(hooks, RETRYING_HOOK, String.class);
        requireHook(hooks, RETRIED_HOOK, String.class, String.class);
        requireHook(hooks, CAUGHT_HOOK, Throwable.class, String.class);
        requireHook(hooks, SET_HOOK, String.class);
        requireHook(hooks, CLEARED_HOOK, boolean.class);
        requireHook(hooks, SET_ON_HOOK, Thread.class, String.class);
        requireHook(hooks, REFERENCE_HOOK, Thread.class, String.class);
        requireHook(hooks, PROBE_HOOK);
        requireHook(hooks, UNBOUND_REFERENCE_HOOK, String.class, Thread.class);
        requireHook(hooks, CLEARED_REFERENCE_HOOK, boolean.class, new Class<?>[0]);
        return new InterruptHandlerWeaver(hooks);
    }

    private static void requireHook(Class<?> hooks, String hook, Class<?>... parameters) {
        requireHook(hooks, hook, void.class, parameters);
    }

    private static void requireHook(Class<?> hooks, String hook, Class<?> returned, Class<?>[] parameters) {
        try {
            if (hooks.getMethod(hook, parameters).getReturnType() != returned) {
                throw new IllegalStateException(hooks.getName() + "." + hook + " must return " + returned);
            }
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException("no hook " + hooks.getName() + "." + hook + java.util.Arrays.toString(parameters)
                    + "; agent and library versions disagree", e);
        }
    }

    /**
     * {@return whether a class in {@code module} can call the hook}: a class in a named module that
     * cannot read the library's module would throw {@code IllegalAccessError} from the inserted
     * call, so it is left alone, as {@link ConstructionWeaver} leaves it.
     */
    boolean reachableFrom(@org.jspecify.annotations.Nullable Module module) {
        return module == null || module.canRead(hookModule);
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
        String binaryName = instrumentedType.getName();
        // One per class, shared by its methods: a Thread subclass is resolved once per class (#2118).
        Map<String, Boolean> threadOwners = new HashMap<>();
        return new ClassVisitor(Opcodes.ASM9, classVisitor) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                                             String signature, String[] exceptions) {
                MethodVisitor delegate =
                        super.visitMethod(access, name, descriptor, signature, exceptions);
                if (delegate == null || (access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0) {
                    return delegate;
                }
                return new HandlerReadingVisitor(delegate, hookOwner,
                        binaryName + "." + name, "run".equals(name) && "()V".equals(descriptor),
                        "interrupt".equals(name) && "()V".equals(descriptor), typePool,
                        threadOwners, (Type.getArgumentsAndReturnSizes(descriptor) >> 2)
                                - ((access & Opcodes.ACC_STATIC) != 0 ? 1 : 0));
            }
        };
    }

    /**
     * Buffers a method that declares an {@code InterruptedException} handler, judges its handlers
     * at the end, and replays it with a hook call in front when one swallows or retries, and one
     * after each restore on a retrying path (#2009). Until the first
     * instruction it buffers everything, since a class reader visits every handler before any
     * instruction; a method that declared none by then is flushed and passed through.
     */
    static final class HandlerReadingVisitor extends MethodVisitor {

        private final MethodVisitor target;
        private final String hookOwner;
        private final String methodName;
        private final boolean threadRun;
        /**
         * Whether this method is an {@code interrupt()} override: its {@code super.interrupt()} is
         * left alone, since the call that reached the override is followed at its call site when
         * that site is woven (#2146 review). Only this method's own: an override that reaches
         * {@code super.interrupt()} through a helper or a lambda is still followed twice.
         */
        private final boolean interruptOverride;
        private final TypePool typePool;

        /** Replays of every visit since visitCode, while buffering. */
        private final List<Consumer<MethodVisitor>> actions = new ArrayList<>();

        /** How many of {@link #actions} precede the first instruction: where the method-start hooks go. */
        private int prologue = -1;

        private boolean buffering = true;
        private boolean sawInterruptHandler;

        /** The instruction model the walk reads. */
        private final List<Insn> insns = new ArrayList<>();
        /** Per instruction, the index of its replay in {@link #actions}: where a restore's hook goes after. */
        private final List<Integer> actionOf = new ArrayList<>();
        /** Each restore on a retrying path, by instruction index, with its handler's location (#2009). */
        private final Map<Integer, String> restoresOf = new HashMap<>();
        private final Map<Label, Integer> labelAt = new HashMap<>();
        private final Map<Label, Integer> lineOf = new HashMap<>();
        private final List<Block> blocks = new ArrayList<>();
        /** The starts of catches that can take an InterruptedException (#1964). */
        private final Set<Label> catchStarts = new HashSet<>();
        /** Indexes of the instructions that start such a catch, while buffering (#1964). */
        private final BitSet catchAt = new BitSet();
        /** A catch start was visited and its first instruction has not been yet (#1964). */
        private boolean atCatchStart;
        /** The last line number visited, for a location outside the walk (#1964). */
        private int line;
        /** The previous instruction was {@code Thread.currentThread()}, with no join since (#1964). */
        private boolean afterCurrentThread;
        /** Indexes of the instructions a stack map frame precedes, while buffering: joins (#2098 review). */
        private final BitSet joinAt = new BitSet();

        /** The locals the caller fills, {@code this} and the parameters: what they hold is not known. */
        private final int parameterSlots;

        /** Whether the method carries stack map frames, without which no join is marked (class version 49 and older). */
        private boolean framed;

        /** {@link #holdsOnlyThisThread}'s answer per local, worked out once per method. */
        private final Map<Integer, Boolean> selfLocals = new HashMap<>();

        HandlerReadingVisitor(MethodVisitor target, String hookOwner, String methodName,
                              boolean threadRun, boolean interruptOverride, TypePool typePool,
                              Map<String, Boolean> threadOwners, int parameterSlots) {
            super(Opcodes.ASM9);
            this.parameterSlots = parameterSlots;
            this.target = target;
            this.hookOwner = hookOwner;
            this.methodName = methodName;
            this.threadRun = threadRun;
            this.interruptOverride = interruptOverride;
            this.typePool = typePool;
            this.threadOwners = threadOwners;
        }

        /**
         * One instruction, as much of it as the walk needs: {@code operand} is the local of a
         * variable instruction or an {@code IINC}, the value of a {@code BIPUSH}/{@code SIPUSH},
         * 1 for a call that takes an exception (#1821), and -1 otherwise.
         */
        // A carrier, never compared or hashed.
        @SuppressWarnings("ArrayRecordComponent")
        private record Insn(int opcode, Label[] targets, String owner, String name, int operand) {
            static final Label[] NONE = new Label[0];
        }

        /**
         * A point of the walk: an instruction, and the locals known to hold a non-zero {@code int}
         * or, for the one the handler stored its exception in, a non-null reference (#1606).
         */
        private record Visit(int at, long knownTrue) { }

        /** A point of the retry walk: a {@link Visit} and the restore it passed, -1 before one. */
        private record RetryVisit(int at, long knownTrue, int restore) { }

        /** One protected range and its handler. */
        private record Block(Label start, Label end, Label handler, String type) { }

        private void action(Consumer<MethodVisitor> action) {
            if (buffering) {
                actions.add(action);
            } else {
                action.accept(target);
            }
        }

        /** Marks the first instruction, and stops buffering a method that declared no handler. */
        private void instruction(int opcode, Label[] targets, String owner, String name) {
            instruction(opcode, targets, owner, name, -1);
        }

        private void instruction(int opcode, Label[] targets, String owner, String name, int operand) {
            if (prologue < 0) {
                prologue = actions.size();
                if (!sawInterruptHandler) {
                    flush();
                }
            }
            afterCurrentThread = false;
            if (atCatchStart) {
                atCatchStart = false;
                if (buffering) {
                    catchAt.set(insns.size());
                } else {
                    caught(target, null);
                }
            }
            if (buffering) {
                insns.add(new Insn(opcode, targets, owner, name, operand));
                actionOf.add(actions.size());
            }
        }

        /**
         * Inserts the call that hands the hook what a catch caught (#1964): at the catch's first
         * instruction the stack holds only the exception, so a copy and a constant pushed and taken
         * by the call leave it as it was.
         */
        private void caught(MethodVisitor mv, @org.jspecify.annotations.Nullable String loopExit) {
            mv.visitInsn(Opcodes.DUP);
            if (loopExit == null) {
                mv.visitInsn(Opcodes.ACONST_NULL);
            } else {
                mv.visitLdcInsn(loopExit);
            }
            mv.visitMethodInsn(Opcodes.INVOKESTATIC, hookOwner, CAUGHT_HOOK, CAUGHT_DESCRIPTOR, false);
        }

        private void flush() {
            for (Consumer<MethodVisitor> action : actions) {
                action.accept(target);
            }
            actions.clear();
            buffering = false;
        }

        // --- Visits outside the code: straight through ---------------------------------------

        @Override
        public void visitParameter(String name, int access) {
            target.visitParameter(name, access);
        }

        @Override
        public AnnotationVisitor visitAnnotationDefault() {
            return target.visitAnnotationDefault();
        }

        @Override
        public AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
            return target.visitAnnotation(descriptor, visible);
        }

        @Override
        public AnnotationVisitor visitTypeAnnotation(int typeRef, TypePath typePath,
                                                     String descriptor, boolean visible) {
            return target.visitTypeAnnotation(typeRef, typePath, descriptor, visible);
        }

        @Override
        public void visitAnnotableParameterCount(int parameterCount, boolean visible) {
            target.visitAnnotableParameterCount(parameterCount, visible);
        }

        @Override
        public AnnotationVisitor visitParameterAnnotation(int parameter, String descriptor,
                                                          boolean visible) {
            return target.visitParameterAnnotation(parameter, descriptor, visible);
        }

        @Override
        public void visitAttribute(Attribute attribute) {
            target.visitAttribute(attribute);
        }

        @Override
        public void visitCode() {
            target.visitCode();
        }

        // --- The code: buffered while buffering ----------------------------------------------

        @Override
        public void visitTryCatchBlock(Label start, Label end, Label handler, String type) {
            if (buffering && INTERRUPTED_EXCEPTION.equals(type)) {
                sawInterruptHandler = true;
            }
            if (buffering) {
                blocks.add(new Block(start, end, handler, type == null ? "" : type));
            }
            // A finally (no type) takes what is in flight too (#2117 review): an interrupt thrown
            // through one is taken there, before a probe in its body could read the flag the throw
            // cleared and drop the record as stale.
            if (type == null || INTERRUPTED_EXCEPTION.equals(type) || "java/lang/Exception".equals(type)
                    || "java/lang/Throwable".equals(type)) {
                catchStarts.add(handler);
            }
            action(mv -> mv.visitTryCatchBlock(start, end, handler, type));
        }

        @Override
        public AnnotationVisitor visitTryCatchAnnotation(int typeRef, TypePath typePath,
                                                         String descriptor, boolean visible) {
            if (buffering) {
                CollectionAccessWeaver.BufferedAnnotationVisitor nested =
                        new CollectionAccessWeaver.BufferedAnnotationVisitor();
                actions.add(mv -> nested.replay(
                        mv.visitTryCatchAnnotation(typeRef, typePath, descriptor, visible)));
                return nested;
            }
            return target.visitTryCatchAnnotation(typeRef, typePath, descriptor, visible);
        }

        @Override
        public void visitFrame(int type, int numLocal, Object[] local, int numStack, Object[] stack) {
            // A frame marks a join: a jump may land here with another receiver on the stack, as in
            // (c ? other : Thread.currentThread()).interrupt(), so the receiver is no longer known to
            // be this thread and the call falls to the receiver-checking hook (#2098 review).
            afterCurrentThread = false;
            if (buffering) {
                joinAt.set(insns.size());
                framed = true;
            }
            if (!buffering) {
                target.visitFrame(type, numLocal, local, numStack, stack);
                return;
            }
            // A class reader reuses these arrays for its next frame, so a buffered frame keeps
            // copies; without them every frame replays as the last one read, which is a
            // VerifyError at the first exception handler.
            Object[] locals = local == null ? null : local.clone();
            Object[] stackItems = stack == null ? null : stack.clone();
            actions.add(mv -> mv.visitFrame(type, numLocal, locals, numStack, stackItems));
        }

        @Override
        public void visitLabel(Label label) {
            if (buffering) {
                labelAt.put(label, insns.size());
            }
            if (catchStarts.contains(label)) {
                atCatchStart = true;
            }
            action(mv -> mv.visitLabel(label));
        }

        @Override
        public void visitLineNumber(int line, Label start) {
            if (buffering) {
                lineOf.put(start, line);
            }
            this.line = line;
            action(mv -> mv.visitLineNumber(line, start));
        }

        @Override
        public void visitInsn(int opcode) {
            instruction(opcode, Insn.NONE, "", "");
            action(mv -> mv.visitInsn(opcode));
        }

        @Override
        public void visitIntInsn(int opcode, int operand) {
            instruction(opcode, Insn.NONE, "", "", operand);
            action(mv -> mv.visitIntInsn(opcode, operand));
        }

        @Override
        public void visitVarInsn(int opcode, int varIndex) {
            instruction(opcode, Insn.NONE, "", "", varIndex);
            action(mv -> mv.visitVarInsn(opcode, varIndex));
        }

        @Override
        public void visitTypeInsn(int opcode, String type) {
            instruction(opcode, Insn.NONE, "", "");
            action(mv -> mv.visitTypeInsn(opcode, type));
        }

        @Override
        public void visitFieldInsn(int opcode, String owner, String name, String descriptor) {
            instruction(opcode, Insn.NONE, "", "");
            action(mv -> mv.visitFieldInsn(opcode, owner, name, descriptor));
        }

        @Override
        public void visitMethodInsn(int opcode, String owner, String name, String descriptor,
                                    boolean isInterface) {
            // A Thread subclass names itself as the owner of interrupt(), interrupted() and
            // currentThread() called inside it or on it (#2118): resolved once per class.
            boolean thread = "java/lang/Thread".equals(owner) || isThreadsOwn(opcode, owner, name, descriptor);
            String recorded = thread ? "java/lang/Thread" : owner;
            // INVOKESPECIAL too: super.interrupt() in a Thread subclass, and the synthetic method
            // javac compiles super::interrupt to (#2146); but not inside an interrupt() override,
            // whose caller is followed at its site when that is woven: a second hook would see the
            // flag still clear and take a restore that dispatched here for the thread's own set
            // (#2146 review).
            boolean interrupts = thread
                    && (opcode == Opcodes.INVOKEVIRTUAL || (opcode == Opcodes.INVOKESPECIAL && !interruptOverride))
                    && "interrupt".equals(name) && "()V".equals(descriptor);
            boolean setsTheFlag = afterCurrentThread && interrupts;
            boolean mayBeThisThread = interrupts && !afterCurrentThread;
            boolean clearsTheFlag = thread && opcode == Opcodes.INVOKESTATIC
                    && "interrupted".equals(name) && "()Z".equals(descriptor);
            if (setsTheFlag) {
                // Before interrupt(), so the hook sees whether the flag was already set: a constant
                // pushed and taken by the call, above the receiver. Never a method's or a catch's
                // first instruction, since currentThread() came first, so it lands after both.
                String location = methodName + ":" + line;
                action(mv -> {
                    mv.visitLdcInsn(location);
                    mv.visitMethodInsn(Opcodes.INVOKESTATIC, hookOwner, SET_HOOK, HOOK_DESCRIPTOR, false);
                });
            } else if (mayBeThisThread) {
                // Any other receiver, a Thread stored earlier among them (#2098): a copy of it and the
                // location, taken by a call returning nothing, so the stack is as it was. Never a
                // method's or a catch's first instruction either: the receiver was loaded before it.
                String location = methodName + ":" + line;
                action(mv -> {
                    mv.visitInsn(Opcodes.DUP);
                    mv.visitLdcInsn(location);
                    mv.visitMethodInsn(Opcodes.INVOKESTATIC, hookOwner, SET_ON_HOOK, SET_ON_DESCRIPTOR, false);
                });
            }
            instruction(opcode, Insn.NONE, recorded, name, takesAnException(descriptor) ? 1 : -1);
            action(mv -> mv.visitMethodInsn(opcode, owner, name, descriptor, isInterface));
            if (clearsTheFlag) {
                // After a call that leaves a boolean: a copy of it, taken by a call returning nothing.
                action(mv -> {
                    mv.visitInsn(Opcodes.DUP);
                    mv.visitMethodInsn(Opcodes.INVOKESTATIC, hookOwner, CLEARED_HOOK, "(Z)V", false);
                });
            }
            afterCurrentThread = thread && opcode == Opcodes.INVOKESTATIC && "currentThread".equals(name);
        }

        @Override
        public void visitInvokeDynamicInsn(String name, String descriptor, Handle bootstrapMethodHandle,
                                           Object... bootstrapMethodArguments) {
            instruction(Opcodes.INVOKEDYNAMIC, Insn.NONE, "", "");
            Object[] arguments = bootstrapMethodArguments.clone();
            if (boundInterruptReference(descriptor, bootstrapMethodHandle, arguments)) {
                // self::interrupt (#2118): the lambda's target becomes the hook, which takes the
                // bound receiver and a location captured beside it, and interrupts the receiver
                // itself. One more value under the call, taken by it, so the stack is as it was.
                String location = methodName + ":" + line;
                // Thread, whatever the receiver's static type: LambdaMetafactory wants each captured
                // type equal to the hook's parameter, and the verifier takes a subclass on the stack.
                String linked = "(Ljava/lang/Thread;Ljava/lang/String;)"
                        + Type.getReturnType(descriptor).getDescriptor();
                arguments[1] = new Handle(Opcodes.H_INVOKESTATIC, hookOwner, REFERENCE_HOOK, SET_ON_DESCRIPTOR, false);
                action(mv -> {
                    mv.visitLdcInsn(location);
                    mv.visitInvokeDynamicInsn(name, linked, bootstrapMethodHandle, arguments);
                });
                return;
            }
            if (unboundInterruptReference(descriptor, bootstrapMethodHandle, arguments)) {
                // Thread::interrupt applied later (#2146): the target becomes the hook, which takes a
                // location captured at the link and the thread the reference is applied to, and
                // interrupts it. The location is the one value captured, so it goes under the call.
                String location = methodName + ":" + line;
                String linked = "(Ljava/lang/String;)" + Type.getReturnType(descriptor).getDescriptor();
                arguments[1] = new Handle(Opcodes.H_INVOKESTATIC, hookOwner, UNBOUND_REFERENCE_HOOK,
                        UNBOUND_DESCRIPTOR, false);
                action(mv -> {
                    mv.visitLdcInsn(location);
                    mv.visitInvokeDynamicInsn(name, linked, bootstrapMethodHandle, arguments);
                });
                return;
            }
            if (retargetableLink(bootstrapMethodHandle, arguments) && arguments[1] instanceof Handle target
                    && target.getTag() == Opcodes.H_INVOKESTATIC && "interrupted".equals(target.getName())
                    && "()Z".equals(target.getDesc()) && ("java/lang/Thread".equals(target.getOwner())
                    || isThreadsOwn(Opcodes.INVOKESTATIC, target.getOwner(), "interrupted", "()Z"))) {
                // Thread::interrupted (#2301): the hook takes nothing and answers a boolean too, so the link is as it was.
                arguments[1] = new Handle(Opcodes.H_INVOKESTATIC, hookOwner, CLEARED_REFERENCE_HOOK, "()Z", false);
            }
            action(mv -> mv.visitInvokeDynamicInsn(name, descriptor, bootstrapMethodHandle,
                    arguments));
        }

        @Override
        public void visitJumpInsn(int opcode, Label label) {
            instruction(opcode, new Label[] {label}, "", "");
            action(mv -> mv.visitJumpInsn(opcode, label));
        }

        @Override
        public void visitLdcInsn(Object value) {
            instruction(Opcodes.LDC, Insn.NONE, "", "");
            action(mv -> mv.visitLdcInsn(value));
        }

        @Override
        public void visitIincInsn(int varIndex, int increment) {
            instruction(Opcodes.IINC, Insn.NONE, "", "", varIndex);
            action(mv -> mv.visitIincInsn(varIndex, increment));
        }

        @Override
        public void visitTableSwitchInsn(int min, int max, Label dflt, Label... labels) {
            Label[] targets = new Label[labels.length + 1];
            targets[0] = dflt;
            System.arraycopy(labels, 0, targets, 1, labels.length);
            instruction(Opcodes.TABLESWITCH, targets, "", "");
            Label[] cases = labels.clone();
            action(mv -> mv.visitTableSwitchInsn(min, max, dflt, cases));
        }

        @Override
        public void visitLookupSwitchInsn(Label dflt, int[] keys, Label[] labels) {
            Label[] targets = new Label[labels.length + 1];
            targets[0] = dflt;
            System.arraycopy(labels, 0, targets, 1, labels.length);
            instruction(Opcodes.LOOKUPSWITCH, targets, "", "");
            int[] caseKeys = keys.clone();
            Label[] cases = labels.clone();
            action(mv -> mv.visitLookupSwitchInsn(dflt, caseKeys, cases));
        }

        @Override
        public void visitMultiANewArrayInsn(String descriptor, int numDimensions) {
            instruction(Opcodes.MULTIANEWARRAY, Insn.NONE, "", "");
            action(mv -> mv.visitMultiANewArrayInsn(descriptor, numDimensions));
        }

        @Override
        public AnnotationVisitor visitInsnAnnotation(int typeRef, TypePath typePath,
                                                     String descriptor, boolean visible) {
            if (buffering) {
                CollectionAccessWeaver.BufferedAnnotationVisitor nested =
                        new CollectionAccessWeaver.BufferedAnnotationVisitor();
                actions.add(mv -> nested.replay(
                        mv.visitInsnAnnotation(typeRef, typePath, descriptor, visible)));
                return nested;
            }
            return target.visitInsnAnnotation(typeRef, typePath, descriptor, visible);
        }

        @Override
        public void visitLocalVariable(String name, String descriptor, String signature,
                                       Label start, Label end, int index) {
            action(mv -> mv.visitLocalVariable(name, descriptor, signature, start, end, index));
        }

        @Override
        public AnnotationVisitor visitLocalVariableAnnotation(int typeRef, TypePath typePath,
                                                              Label[] start, Label[] end, int[] index,
                                                              String descriptor, boolean visible) {
            if (buffering) {
                CollectionAccessWeaver.BufferedAnnotationVisitor nested =
                        new CollectionAccessWeaver.BufferedAnnotationVisitor();
                Label[] starts = start.clone();
                Label[] ends = end.clone();
                int[] indexes = index.clone();
                actions.add(mv -> nested.replay(mv.visitLocalVariableAnnotation(typeRef, typePath,
                        starts, ends, indexes, descriptor, visible)));
                return nested;
            }
            return target.visitLocalVariableAnnotation(typeRef, typePath, start, end, index,
                    descriptor, visible);
        }

        @Override
        public void visitMaxs(int maxStack, int maxLocals) {
            if (buffering) {
                String swallowing = swallowingHandlers();
                Map<Integer, String> retrying = retryingHandlers();
                String retryingLocations = String.join(",", new java.util.TreeSet<>(retrying.values()));
                Map<Integer, String> restoreAtAction = new HashMap<>();
                for (Map.Entry<Integer, String> restore : restoresOf.entrySet()) {
                    restoreAtAction.put(actionOf.get(restore.getKey()), restore.getValue());
                }
                Map<Integer, String> loopExits = loopExits();
                Set<Integer> probeAtAction = new HashSet<>();
                for (int call : protectedCalls(loopExits.keySet())) {
                    probeAtAction.add(actionOf.get(call));
                }
                Map<Integer, Integer> catchAtAction = new HashMap<>();
                for (int at = catchAt.nextSetBit(0); at >= 0; at = catchAt.nextSetBit(at + 1)) {
                    catchAtAction.put(actionOf.get(at), at);
                }
                for (int i = 0; i < actions.size(); i++) {
                    Integer catchStart = catchAtAction.get(i);
                    if (catchStart != null) {
                        caught(target, loopExits.get(catchStart));
                    }
                    if (i == prologue && swallowing != null) {
                        target.visitLdcInsn(swallowing);
                        target.visitMethodInsn(Opcodes.INVOKESTATIC, hookOwner, HOOK,
                                HOOK_DESCRIPTOR, false);
                    }
                    if (i == prologue && !retrying.isEmpty()) {
                        target.visitLdcInsn(retryingLocations);
                        target.visitMethodInsn(Opcodes.INVOKESTATIC, hookOwner, RETRYING_HOOK,
                                HOOK_DESCRIPTOR, false);
                    }
                    if (probeAtAction.contains(i)) {
                        // Takes nothing and leaves nothing, so the stack is as it was, arguments
                        // already pushed for the call included (#2117).
                        target.visitMethodInsn(Opcodes.INVOKESTATIC, hookOwner, PROBE_HOOK, "()V", false);
                    }
                    actions.get(i).accept(target);
                    String restored = restoreAtAction.get(i);
                    if (restored != null) {
                        // Right after the restoring interrupt(), which returns nothing;
                        // two values pushed and taken by the call leave the stack as it was.
                        target.visitLdcInsn(retryingLocations);
                        target.visitLdcInsn(restored);
                        target.visitMethodInsn(Opcodes.INVOKESTATIC, hookOwner, RETRIED_HOOK,
                                RETRIED_DESCRIPTOR, false);
                    }
                }
                actions.clear();
                buffering = false;
            }
            target.visitMaxs(maxStack, maxLocals);
        }

        @Override
        public void visitEnd() {
            if (buffering) {
                // A method visited without visitMaxs is not code this visitor could judge.
                flush();
            }
            target.visitEnd();
        }

        // --- The walk -----------------------------------------------------------------------

        /** {@return the swallowing handlers' locations, comma-joined, or {@code null} for none} */
        @org.jspecify.annotations.Nullable String swallowingHandlers() {
            if (!sawInterruptHandler || insns.isEmpty()) {
                return null;
            }
            StringJoiner found = new StringJoiner(",");
            BitSet judged = new BitSet();
            for (Block block : blocks) {
                if (!INTERRUPTED_EXCEPTION.equals(block.type())) {
                    continue;
                }
                Integer handler = labelAt.get(block.handler());
                if (handler == null || judged.get(handler)) {
                    continue;
                }
                judged.set(handler);
                if (swallows(handler)) {
                    found.add(methodName + ":" + lineAt(handler));
                }
            }
            return found.length() == 0 ? null : found.toString();
        }

        /**
         * {@return the handlers that restore the flag and go round their loop into the call they
         * caught from, by the index of their first instruction, each with its location} (#2009)
         * Fills {@link #restoresOf} with the restores on those paths. A handler protecting several
         * ranges is judged against each.
         */
        Map<Integer, String> retryingHandlers() {
            Map<Integer, String> found = new HashMap<>();
            restoresOf.clear();
            if (!sawInterruptHandler || insns.isEmpty()) {
                return found;
            }
            for (Block block : blocks) {
                if (!INTERRUPTED_EXCEPTION.equals(block.type())) {
                    continue;
                }
                Integer handler = labelAt.get(block.handler());
                Integer start = labelAt.get(block.start());
                Integer end = labelAt.get(block.end());
                if (handler == null || start == null || end == null) {
                    continue;
                }
                Set<Integer> restores = retries(handler, start, end);
                if (!restores.isEmpty()) {
                    String location = methodName + ":" + lineAt(handler);
                    found.put(handler, location);
                    for (int restore : restores) {
                        restoresOf.putIfAbsent(restore, location);
                    }
                }
            }
            return found;
        }

        /**
         * {@return the restores on paths from {@code handler} that restore the flag and then reach
         * the protected range {@code [start, end)} again, empty for none} With the flag set, the blocking call there
         * throws at once, so the loop skips what is left of it and the method can return a result
         * built without it, as ShardingSphere's {@code ExecutorEngine.getGroupResults} returned a
         * short list (#2009). A path ends at a throw, a return, a call that throws its argument,
         * and a call that reads the flag ({@code isInterrupted}, {@code interrupted}): a loop that
         * checks it stops there, the idiom for a worker loop. A local set non-zero on the way
         * decides the branch that tests it, so {@code done = true} under a {@code while (!done)}
         * ends the loop. Only {@code Thread.currentThread().interrupt()} counts as the restore, or
         * an {@code interrupt()} on a local every store to which is {@code Thread.currentThread()}
         * (#2118), since a call that merely names an interrupt, or interrupts another thread, sets
         * nothing here. Only ordinary edges are followed, and a walk past its bound reports nothing.
         */
        private Set<Integer> retries(int handler, int start, int end) {
            Set<Integer> restores = new HashSet<>();
            Set<RetryVisit> seen = new HashSet<>();
            Deque<RetryVisit> work = new ArrayDeque<>();
            work.push(new RetryVisit(handler, knownOnEveryPathTo(handler), -1));
            int steps = 0;
            while (!work.isEmpty()) {
                steps++;
                if (steps > MAX_WALK) {
                    return Set.of();
                }
                RetryVisit visit = work.pop();
                int at = visit.at();
                if (at < 0 || at >= insns.size() || !seen.add(visit)) {
                    continue;
                }
                if (visit.restore() >= 0 && at >= start && at < end) {
                    restores.add(visit.restore());
                    continue;
                }
                Insn insn = insns.get(at);
                int opcode = insn.opcode();
                if (opcode == Opcodes.ATHROW || (opcode >= Opcodes.IRETURN && opcode <= Opcodes.RETURN)
                        || throwsItsArgument(insn) || readsTheFlag(insn)) {
                    continue;
                }
                int restore = visit.restore() < 0 && interruptsThisThread(at) ? at : visit.restore();
                long known = at == handler ? caughtInto(at, visit.knownTrue()) : knownAfter(at, visit.knownTrue());
                for (int next : feasibleSuccessors(at, known)) {
                    work.push(new RetryVisit(next, known, restore));
                }
            }
            return restores;
        }

        /**
         * {@return the catches of InterruptedException that leave the loop around the call they
         * caught from, by the index of their first instruction, each with its location} (#1964)
         * A loop that takes an interrupt as its stop signal ends there; whether the interrupt was
         * a stop is for the hook to judge from where the flag came from.
         */
        Map<Integer, String> loopExits() {
            Map<Integer, String> found = new HashMap<>();
            if (!sawInterruptHandler || insns.isEmpty()) {
                return found;
            }
            // A handler can protect several ranges, as javac splits one around a finally: it leaves
            // the loop only if it leaves every one of them, and one of them sits in a loop.
            Map<Integer, Boolean> inALoop = new HashMap<>();
            Set<Integer> stays = new HashSet<>();
            for (Block block : blocks) {
                if (!INTERRUPTED_EXCEPTION.equals(block.type())) {
                    continue;
                }
                Integer handler = labelAt.get(block.handler());
                Integer start = labelAt.get(block.start());
                Integer end = labelAt.get(block.end());
                if (handler == null) {
                    continue;
                }
                if (start == null || end == null || !leavesTheRange(handler, start, end)) {
                    stays.add(handler);
                    continue;
                }
                inALoop.merge(handler, inALoop(start, end), Boolean::logicalOr);
            }
            for (Map.Entry<Integer, Boolean> handler : inALoop.entrySet()) {
                if (handler.getValue() && !stays.contains(handler.getKey())) {
                    found.put(handler.getKey(), methodName + ":" + lineAt(handler.getKey()));
                }
            }
            return found;
        }

        /**
         * {@return the calls inside a range that one of {@code exits}, catches of InterruptedException
         * that leave their loop, protects, by instruction index} (#2117) The probe before each sees
         * whether a flag this thread set is still set when the call that may throw for it starts. A
         * constructor call is left out, so the {@code NEW}/{@code <init>} shapes the construction
         * weavers match stay as they are, and so is an {@code invokedynamic}, which links a lambda
         * or a concatenation and cannot block.
         */
        private List<Integer> protectedCalls(Set<Integer> exits) {
            List<Integer> calls = new ArrayList<>();
            if (exits.isEmpty()) {
                return calls;
            }
            BitSet seen = new BitSet();
            for (Block block : blocks) {
                if (!INTERRUPTED_EXCEPTION.equals(block.type())) {
                    continue;
                }
                Integer handler = labelAt.get(block.handler());
                Integer start = labelAt.get(block.start());
                Integer end = labelAt.get(block.end());
                if (handler == null || start == null || end == null || !exits.contains(handler)) {
                    continue;
                }
                for (int at = start; at < end && at < insns.size(); at++) {
                    Insn insn = insns.get(at);
                    int opcode = insn.opcode();
                    // Not Thread.interrupt(): the set hook before it has just recorded a flag the
                    // call is about to set, which a probe in between would take for a stale one.
                    if (opcode >= Opcodes.INVOKEVIRTUAL && opcode <= Opcodes.INVOKEINTERFACE
                            && !"<init>".equals(insn.name()) && !seen.get(at)
                            && !("java/lang/Thread".equals(insn.owner()) && "interrupt".equals(insn.name()))) {
                        seen.set(at);
                        calls.add(at);
                    }
                }
            }
            return calls;
        }

        /**
         * {@return whether a backward jump spans the whole range {@code [start, end)}}: a loop goes
         * round it, rather than one inside it running before the call that threw (#1964 review).
         */
        private boolean inALoop(int start, int end) {
            for (int at = end; at < insns.size(); at++) {
                for (Label label : insns.get(at).targets()) {
                    Integer target = labelAt.get(label);
                    if (target != null && target <= start) {
                        return true;
                    }
                }
            }
            return false;
        }

        /**
         * {@return whether every path from {@code handler} ends in a return or a throw without
         * coming back into {@code [start, end)}} A path that reads the flag, or a walk past its
         * bound, makes it no.
         */
        private boolean leavesTheRange(int handler, int start, int end) {
            Set<Visit> seen = new HashSet<>();
            Deque<Visit> work = new ArrayDeque<>();
            work.push(new Visit(handler, knownOnEveryPathTo(handler)));
            int steps = 0;
            while (!work.isEmpty()) {
                steps++;
                if (steps > MAX_WALK) {
                    return false;
                }
                Visit visit = work.pop();
                int at = visit.at();
                if (at < 0 || at >= insns.size() || !seen.add(visit)) {
                    continue;
                }
                if ((at >= start && at < end) || readsTheFlag(insns.get(at))) {
                    return false;
                }
                Insn insn = insns.get(at);
                int opcode = insn.opcode();
                if (opcode == Opcodes.ATHROW || (opcode >= Opcodes.IRETURN && opcode <= Opcodes.RETURN)
                        || throwsItsArgument(insn)) {
                    continue;
                }
                long known = at == handler ? caughtInto(at, visit.knownTrue()) : knownAfter(at, visit.knownTrue());
                for (int next : feasibleSuccessors(at, known)) {
                    work.push(new Visit(next, known));
                }
            }
            return true;
        }

        /**
         * {@return whether the instruction at {@code at} is {@code Thread.currentThread().interrupt()},
         * or {@code self.interrupt()} on a local that only ever holds this thread (#2118)}
         */
        private boolean interruptsThisThread(int at) {
            Insn insn = insns.get(at);
            if (at == 0 || joinAt.get(at) || insn.opcode() != Opcodes.INVOKEVIRTUAL
                    || !"interrupt".equals(insn.name())
                    || !"java/lang/Thread".equals(insn.owner())) {
                return false;
            }
            Insn receiver = insns.get(at - 1);
            if (receiver.opcode() == Opcodes.ALOAD) {
                return holdsOnlyThisThread(receiver.operand());
            }
            return isCurrentThread(receiver);
        }

        private static boolean isCurrentThread(Insn insn) {
            return insn.opcode() == Opcodes.INVOKESTATIC && "currentThread".equals(insn.name())
                    && "java/lang/Thread".equals(insn.owner());
        }

        /**
         * {@return whether every store to the slot {@code local} in the method is
         * {@code Thread.currentThread()}, with at least one} A parameter, a store of anything else
         * (a cast, a copy, a slot javac reused for another variable), a store reached from two places,
         * where the value may come from either, or a method with no frames to mark such places,
         * leaves the slot unknown.
         */
        private boolean holdsOnlyThisThread(int local) {
            if (local < parameterSlots || !framed) {
                return false;
            }
            return selfLocals.computeIfAbsent(local, this::storesOnlyThisThread);
        }

        private boolean storesOnlyThisThread(int local) {
            boolean stored = false;
            for (int i = 0; i < insns.size(); i++) {
                Insn insn = insns.get(i);
                if (insn.opcode() == Opcodes.ASTORE && insn.operand() == local) {
                    if (i == 0 || joinAt.get(i) || !isCurrentThread(insns.get(i - 1))) {
                        return false;
                    }
                    stored = true;
                }
            }
            return stored;
        }

        /** {@return whether {@code insn} is a call that reads the interrupt flag} */
        private static boolean readsTheFlag(Insn insn) {
            return insn.opcode() >= Opcodes.INVOKEVIRTUAL && insn.opcode() <= Opcodes.INVOKEINTERFACE
                    && ("isInterrupted".equals(insn.name()) || "interrupted".equals(insn.name()));
        }

        /**
         * {@return the source line of a handler starting at {@code index}, or 0 when unknown}: the
         * first line entry at or after it, since javac gives the handler's own store no line and
         * the catch block's first statement one; the last entry before it when there is none.
         */
        private int lineAt(int index) {
            int after = Integer.MAX_VALUE;
            int lineAfter = 0;
            int before = -1;
            int lineBefore = 0;
            for (Map.Entry<Label, Integer> entry : lineOf.entrySet()) {
                Integer at = labelAt.get(entry.getKey());
                if (at == null) {
                    continue;
                }
                if (at >= index && at < after) {
                    after = at;
                    lineAfter = entry.getValue();
                } else if (at < index && at > before) {
                    before = at;
                    lineBefore = entry.getValue();
                }
            }
            return after != Integer.MAX_VALUE ? lineAfter : lineBefore;
        }

        /**
         * {@return whether the method can return from {@code handler} with the interrupt lost}
         *
         * <p>The walk follows every path from the handler, through the method's ordinary code as
         * well, since a handler may only note the interrupt and leave the restoring to a
         * {@code finally}: Guava's {@code Uninterruptibles} sets a flag, goes on waiting, and calls
         * {@code interrupt()} once the wait is over. A path ends at an {@code ATHROW}, which hands
         * the exception or a wrapper of it on, and at a call that restores the flag. A handler
         * swallows when some path reaches a return without passing such a call, the caller then
         * never learning of the interrupt (#996: a restoring call on one branch used to answer for
         * every path). A new exception thrown where a catch of this method takes its type has not left
         * the method, so the walk goes on in that catch (#1761). The walk carries which {@code int} locals are known to hold a non-zero value,
         * set by a constant stored into them, so {@code if (interrupted) interrupt()} after the
         * handler set {@code interrupted = true} follows only the branch that restores. A
         * {@code run()} that returns is a thread's own policy, and a walk that runs past its bound
         * reports nothing.
         */
        private boolean swallows(int handler) {
            Set<Visit> seen = new HashSet<>();
            Deque<Visit> work = new ArrayDeque<>();
            work.push(new Visit(handler, knownOnEveryPathTo(handler)));
            int steps = 0;
            while (!work.isEmpty()) {
                steps++;
                if (steps > MAX_WALK) {
                    return false;
                }
                Visit visit = work.pop();
                int at = visit.at();
                if (at < 0 || at >= insns.size() || !seen.add(visit)) {
                    continue;
                }
                Insn insn = insns.get(at);
                int opcode = insn.opcode();
                if (restoresTheFlag(insn)) {
                    continue;
                }
                if (throwsItsArgument(insn)) {
                    continue;
                }
                if (opcode == Opcodes.ATHROW) {
                    int taken = handlerTaking(at);
                    if (taken >= 0) {
                        work.push(new Visit(taken, visit.knownTrue()));
                    }
                    continue;
                }
                if (opcode >= Opcodes.IRETURN && opcode <= Opcodes.RETURN) {
                    if (!threadRun) {
                        return true;
                    }
                    continue;
                }
                long known = at == handler ? caughtInto(at, visit.knownTrue()) : knownAfter(at, visit.knownTrue());
                for (int next : feasibleSuccessors(at, known)) {
                    work.push(new Visit(next, known));
                }
            }
            return false;
        }

        /** The locals known set on every path into each instruction, or {@code null} until computed. */
        private long @org.jspecify.annotations.Nullable [] knownBefore;

        /**
         * {@return the locals known set on every path from the method's start into the instruction
         * at {@code at}}, 0 when none is known or the method was too long to work it out
         *
         * <p>A handler is walked from its first instruction, and what was set before it was entered
         * still holds there. A retry inside a handler has a handler of its own, which runs only after
         * the outer one noted the interrupt in a flag or kept the exception: RDF4J's
         * {@code SailSourceBranch} sets {@code interrupted = true}, retries, and restores in an outer
         * {@code finally} guarded by that flag. Walked knowing nothing, the inner handler's path
         * through that {@code finally} could skip the restore, and was reported (#1843). A local
         * counts only when every path sets it, so a handler that other code reaches as well learns
         * nothing from the outer one.
         */
        private long knownOnEveryPathTo(int at) {
            if (knownBefore == null) {
                knownBefore = knownBeforeEachInstruction();
            }
            return knownBefore[at];
        }

        /**
         * {@return for each instruction, the locals known set on every path into it}: a forward
         * pass from the method's start that keeps, where paths meet, only what all of them know.
         * Unreached instructions, and every instruction of a method whose pass runs past
         * {@link #MAX_WALK} times its length, get 0, which is what a walk assumed before (#1843).
         */
        private long[] knownBeforeEachInstruction() {
            int size = insns.size();
            long[] known = new long[size];
            boolean[] reached = new boolean[size];
            Deque<Integer> work = new ArrayDeque<>();
            reached[0] = true;
            work.push(0);
            long steps = 0;
            while (!work.isEmpty()) {
                steps++;
                if (steps > (long) MAX_WALK * size) {
                    return new long[size];
                }
                int at = work.pop();
                Insn insn = insns.get(at);
                long before = known[at];
                long after = isAHandler(at) ? caughtInto(at, before) : knownAfter(at, before);
                for (int next : feasibleSuccessors(at, after)) {
                    meet(next, after, known, reached, work);
                }
                if (insn.opcode() == Opcodes.ATHROW || mayThrowIntoAHandler(insn)) {
                    for (Block block : blocks) {
                        Integer start = labelAt.get(block.start());
                        Integer end = labelAt.get(block.end());
                        Integer handler = labelAt.get(block.handler());
                        if (start != null && end != null && handler != null && at >= start && at < end) {
                            meet(handler, before, known, reached, work);
                        }
                    }
                }
            }
            return known;
        }

        /** Joins {@code value} into what is known before {@code at}, queueing it when that changed. */
        private static void meet(int at, long value, long[] known, boolean[] reached, Deque<Integer> work) {
            if (at < 0 || at >= known.length) {
                return;
            }
            if (!reached[at]) {
                reached[at] = true;
                known[at] = value;
                work.push(at);
            } else if ((known[at] & value) != known[at]) {
                known[at] &= value;
                work.push(at);
            }
        }

        /** {@return whether a catch block of this method starts at {@code at}} */
        private boolean isAHandler(int at) {
            for (Block block : blocks) {
                Integer handler = labelAt.get(block.handler());
                if (handler != null && handler == at) {
                    return true;
                }
            }
            return false;
        }

        /**
         * {@return the locals known set after the handler's first instruction} When the handler
         * stores the exception it caught, that local holds it and is not null. A handler that only
         * keeps the exception and lets the code after the cleanup restore the flag or throw it, as
         * tomcat-jdbc's {@code FairBlockingQueue.poll} does, is then judged by the branch that
         * tests the local, not by the one that never runs once it is set (#1606).
         */
        private long caughtInto(int at, long known) {
            Insn insn = insns.get(at);
            int local = insn.operand();
            if (insn.opcode() == Opcodes.ASTORE && local >= 0 && local < 64) {
                return known | (1L << local);
            }
            return knownAfter(at, known);
        }

        /** {@return the locals known non-zero, or non-null, after the instruction at {@code at}} */
        private long knownAfter(int at, long known) {
            Insn insn = insns.get(at);
            int local = insn.operand();
            if (insn.opcode() == Opcodes.ASTORE) {
                if (local < 0 || local >= 64) {
                    return known;
                }
                // javac keeps a caught exception in a temporary and copies it to the variable the
                // source named (ASTORE t, ALOAD t, ASTORE v), so a copy of a known local is known.
                // Any other reference stored there is not known to be anything.
                Insn before = at > 0 ? insns.get(at - 1) : null;
                boolean copiesAKnownLocal = before != null && before.opcode() == Opcodes.ALOAD
                        && before.operand() >= 0 && before.operand() < 64
                        && (known & (1L << before.operand())) != 0;
                return copiesAKnownLocal ? known | (1L << local) : known & ~(1L << local);
            }
            boolean store = insn.opcode() == Opcodes.ISTORE || insn.opcode() == Opcodes.IINC;
            if (!store || local < 0 || local >= 64) {
                return known;
            }
            long bit = 1L << local;
            boolean storesNonZero = insn.opcode() == Opcodes.ISTORE && at > 0
                    && nonZeroConstant(insns.get(at - 1));
            return storesNonZero ? known | bit : known & ~bit;
        }

        private static boolean nonZeroConstant(Insn insn) {
            int opcode = insn.opcode();
            boolean iconst = opcode >= Opcodes.ICONST_M1 && opcode <= Opcodes.ICONST_5
                    && opcode != Opcodes.ICONST_0;
            boolean push = (opcode == Opcodes.BIPUSH || opcode == Opcodes.SIPUSH) && insn.operand() != 0;
            return iconst || push;
        }

        /**
         * {@return the successors of the instruction at {@code at} that {@code known} leaves
         * possible}: an {@code IFEQ} or {@code IFNE} right after loading a local known non-zero
         * takes one branch only.
         */
        private List<Integer> feasibleSuccessors(int at, long known) {
            Insn insn = insns.get(at);
            int opcode = insn.opcode();
            if ((opcode == Opcodes.IFNULL || opcode == Opcodes.IFNONNULL) && at > 0) {
                Insn load = insns.get(at - 1);
                int local = load.operand();
                if (load.opcode() == Opcodes.ALOAD && local >= 0 && local < 64
                        && (known & (1L << local)) != 0) {
                    if (opcode == Opcodes.IFNULL) {
                        return List.of(at + 1);
                    }
                    Integer target = labelAt.get(insn.targets()[0]);
                    return target == null ? List.of() : List.of(target);
                }
            }
            if ((opcode == Opcodes.IFEQ || opcode == Opcodes.IFNE) && at > 0) {
                Insn load = insns.get(at - 1);
                int local = load.operand();
                if (load.opcode() == Opcodes.ILOAD && local >= 0 && local < 64
                        && (known & (1L << local)) != 0) {
                    if (opcode == Opcodes.IFEQ) {
                        return List.of(at + 1);
                    }
                    Integer target = labelAt.get(insn.targets()[0]);
                    return target == null ? List.of() : List.of(target);
                }
            }
            return successors(at);
        }

        /**
         * {@return whether {@code insn} is a call that sets the interrupt flag again}: a method named
         * {@code interrupt}, or one whose name mentions an interrupt and does not just read the flag,
         * such as a project's own {@code restoreInterrupt} helper. A name saying the call ignores
         * interrupts ({@code acquireUninterruptibly}) or may be interrupted
         * ({@code lockInterruptibly}) restores nothing (#996). A call named for interrupts that does
         * something else is taken at its word, which errs toward not reporting.
         */
        private static boolean restoresTheFlag(Insn insn) {
            if (insn.opcode() < Opcodes.INVOKEVIRTUAL || insn.opcode() > Opcodes.INVOKEINTERFACE) {
                return false;
            }
            String name = insn.name();
            return "interrupt".equals(name)
                    || (name.contains("nterrupt") // interrupt or Interrupt, with no case mapping
                    && !name.contains("nterruptibl")
                    && !"interrupted".equals(name) && !"isInterrupted".equals(name));
        }

        /**
         * {@return whether {@code insn} is a call that throws the exception it is given}: a call that
         * takes an exception and whose name says it throws, such as {@code throwException},
         * {@code sneakyThrow} or {@code rethrow}. SOFAJRaft's {@code ThrowUtil.throwException} never
         * returns, so the code after it is not a path the handler can take (#1821). A name with
         * {@code If} in it throws only sometimes (Guava's {@code throwIfUnchecked} returns for an
         * {@code InterruptedException}), and {@code Throwable} in a name does not count as
         * {@code throw}, so {@code logThrowable(e)} still swallows. Like {@link #restoresTheFlag},
         * the name is taken at its word, which errs toward not reporting.
         */
        private static boolean throwsItsArgument(Insn insn) {
            if (insn.opcode() < Opcodes.INVOKEVIRTUAL || insn.opcode() > Opcodes.INVOKEINTERFACE
                    || insn.operand() != 1) {
                return false;
            }
            String name = insn.name().replace("Throwable", "");
            return name.contains("hrow") && !name.contains("If"); // throw or Throw, with no case mapping
        }

        /**
         * {@return whether {@code insn} can throw, for the walk, into an enclosing handler}: a call,
         * other than {@code Thread.currentThread()}. A load, a store or a constant cannot, and an
         * edge from each of them let a handler that restores the flag reach an outer catch of
         * anything else, and its return, before its {@code interrupt()} (#1417). A field, array or
         * arithmetic instruction that throws a runtime exception is left out too: a handler that
         * restores the flag does not swallow it because a bug elsewhere might, which errs toward
         * not reporting, as {@link #restoresTheFlag} does.
         */
        private static boolean mayThrowIntoAHandler(Insn insn) {
            int opcode = insn.opcode();
            if (opcode < Opcodes.INVOKEVIRTUAL || opcode > Opcodes.INVOKEDYNAMIC) {
                return false;
            }
            return !(opcode == Opcodes.INVOKESTATIC && "java/lang/Thread".equals(insn.owner())
                    && "currentThread".equals(insn.name()));
        }

        /**
         * {@return whether the code after {@code at}, up to the first branch or return, throws or
         * restores the flag} A handler that logs or builds its wrapper and then throws it handles the
         * interrupt. That one of those calls might fail first, and an outer catch of something else
         * take what it threw, is a bug elsewhere, not a swallowed interrupt (#1761).
         */
        private boolean leadsStraightToAThrowOrARestore(int at) {
            for (int i = at + 1; i < insns.size(); i++) {
                Insn insn = insns.get(i);
                int opcode = insn.opcode();
                if (opcode == Opcodes.ATHROW || restoresTheFlag(insn) || throwsItsArgument(insn)) {
                    return true;
                }
                if (insn.targets().length > 0 || (opcode >= Opcodes.IRETURN && opcode <= Opcodes.RETURN)) {
                    return false;
                }
            }
            return false;
        }

        /**
         * {@return the handler of this method that takes the new exception thrown at {@code at}, or -1
         * for none} Only {@code throw new X(...)} says what is thrown; any other throw leaves.
         */
        private int handlerTaking(int at) {
            Insn before = at > 0 ? insns.get(at - 1) : null;
            if (before == null || before.opcode() != Opcodes.INVOKESPECIAL || !"<init>".equals(before.name())) {
                return -1;
            }
            for (Block block : blocks) {
                Integer start = labelAt.get(block.start());
                Integer end = labelAt.get(block.end());
                Integer handler = labelAt.get(block.handler());
                if (start != null && end != null && handler != null && at >= start && at < end
                        && takes(block.type(), before.owner())) {
                    return handler;
                }
            }
            return -1;
        }

        /** Owners and hidden statics already resolved by {@link #isThreadsOwn}, shared by the class's methods. */
        private final Map<String, Boolean> threadOwners;

        /**
         * {@return whether an {@code invokedynamic} links a method reference to {@code interrupt()}
         * bound to one thread}, {@code self::interrupt} (#2118): {@code LambdaMetafactory.metafactory}
         * with a virtual {@code Thread.interrupt()V} target and the receiver, a {@code Thread} of any
         * subclass, as the one captured value. javac names {@code Thread} as the target's owner for
         * {@code w::interrupt} on a subclass that does not override {@code interrupt()}, and the
         * subclass for one that does, which counts as for a call (#2146 review). The link may be an
         * {@code altMetafactory} one with marker interfaces or bridges (#2146), but not a serializable
         * one ({@link #retargetableLink}). An unbound {@code Thread::interrupt} is {@link #unboundInterruptReference}, and
         * {@code super::interrupt} compiles to a synthetic method's {@code invokespecial}, which the
         * call path follows (#2146).
         */
        private boolean boundInterruptReference(String descriptor, Handle bootstrap, Object[] arguments) {
            if (!retargetableLink(bootstrap, arguments)
                    || !(arguments[1] instanceof Handle target) || target.getTag() != Opcodes.H_INVOKEVIRTUAL
                    || !"interrupt".equals(target.getName()) || !"()V".equals(target.getDesc())) {
                return false;
            }
            Type[] captured = Type.getArgumentTypes(descriptor);
            return interruptsAThread(target.getOwner())
                    && captured.length == 1 && captured[0].getSort() == Type.OBJECT;
        }

        /**
         * {@return whether an {@code invokedynamic} is a {@code LambdaMetafactory} link whose target
         * may be swapped for a hook} {@code metafactory}, or {@code altMetafactory} without
         * {@code FLAG_SERIALIZABLE}: marker interfaces and bridges keep their meaning with any target
         * (#2146). A serializable reference is left alone: its class's {@code $deserializeLambda$}
         * reads it back only when the target it names is the one javac linked, so a reference
         * retargeted to a hook would no longer deserialize.
         */
        private static boolean retargetableLink(Handle bootstrap, Object[] arguments) {
            if (!"java/lang/invoke/LambdaMetafactory".equals(bootstrap.getOwner())) {
                return false;
            }
            if ("metafactory".equals(bootstrap.getName())) {
                return arguments.length == 3;
            }
            return "altMetafactory".equals(bootstrap.getName()) && arguments.length >= 4
                    && arguments[3] instanceof Integer flags
                    && (flags & LambdaMetafactory.FLAG_SERIALIZABLE) == 0;
        }

        /** {@return whether a reference's {@code interrupt()V} target, owned by {@code owner}, is {@code Thread}'s} */
        private boolean interruptsAThread(String owner) {
            return "java/lang/Thread".equals(owner) || isThreadsOwn(Opcodes.INVOKEVIRTUAL, owner, "interrupt", "()V");
        }

        /**
         * {@return whether an {@code invokedynamic} links an unbound {@code Thread::interrupt}}, a
         * reference that captures nothing and takes the thread when it is applied
         * ({@code threads.forEach(Thread::interrupt)}, #2146): a {@link #retargetableLink} with a
         * virtual {@code interrupt()V} target owned by {@code Thread} or a subclass that
         * overrides it, no captured value, and an instantiated type taking one thread and returning
         * nothing. A serializable link is left alone, as for a bound reference.
         */
        private boolean unboundInterruptReference(String descriptor, Handle bootstrap, Object[] arguments) {
            if (!retargetableLink(bootstrap, arguments)
                    || !(arguments[1] instanceof Handle target) || target.getTag() != Opcodes.H_INVOKEVIRTUAL
                    || !"interrupt".equals(target.getName()) || !"()V".equals(target.getDesc())
                    || !interruptsAThread(target.getOwner()) || !(arguments[2] instanceof Type instantiated)) {
                return false;
            }
            Type[] taken = instantiated.getArgumentTypes();
            return Type.getArgumentTypes(descriptor).length == 0 && taken.length == 1
                    && taken[0].getSort() == Type.OBJECT && instantiated.getReturnType().getSort() == Type.VOID;
        }

        /**
         * {@return whether this call, owned by a class other than {@code Thread}, is
         * {@code Thread}'s own {@code interrupt()}, {@code interrupted()} or {@code currentThread()}}
         * (#2118)
         *
         * <p>javac names a {@code Thread} subclass as the owner of those calls made inside it or on
         * it. Only the exact shapes count, and a static only when no class between the owner and
         * {@code Thread} declares one of its own that hides it: a hiding {@code currentThread()}
         * may return another thread, a hiding {@code interrupted()} may not touch the flag. An
         * overriding {@code interrupt()} counts, as it does on a call owned by {@code Thread}.
         * {@code ForkJoinWorkerThread} is the one subclass under {@code java/} matched; an owner
         * that cannot be read, an array, or nothing, is not a thread.
         */
        private boolean isThreadsOwn(int opcode, String owner, String name, String descriptor) {
            boolean isStatic;
            if ((opcode == Opcodes.INVOKEVIRTUAL || opcode == Opcodes.INVOKESPECIAL)
                    && "interrupt".equals(name) && "()V".equals(descriptor)) {
                isStatic = false;
            } else if (opcode == Opcodes.INVOKESTATIC && (("interrupted".equals(name) && "()Z".equals(descriptor))
                    || ("currentThread".equals(name) && "()Ljava/lang/Thread;".equals(descriptor)))) {
                isStatic = true;
            } else {
                return false;
            }
            if ("java/util/concurrent/ForkJoinWorkerThread".equals(owner)) {
                return true;
            }
            if (owner.isEmpty() || owner.charAt(0) == '[' || owner.startsWith("java/")) {
                return false;
            }
            return threadOwners.computeIfAbsent(isStatic ? owner + '#' + name : owner, key -> {
                try {
                    TypeDescription type = typePool.describe(owner.replace('/', '.')).resolve();
                    if (!type.isAssignableTo(Thread.class)) {
                        return false;
                    }
                    // Erasures only, so a malformed generic signature on the way is never resolved.
                    for (TypeDescription t = type; isStatic && !"java.lang.Thread".equals(t.getName()); ) {
                        if (!t.getDeclaredMethods().filter(ElementMatchers.named(name)
                                .and(ElementMatchers.hasDescriptor(descriptor))).isEmpty()) {
                            return false;
                        }
                        TypeDescription.Generic superClass = t.getSuperClass();
                        if (superClass == null) {
                            break;
                        }
                        t = superClass.asErasure();
                    }
                    return true;
                } catch (RuntimeException | LinkageError e) { // NOPMD - an unresolvable type is not a weaving failure
                    return false;
                }
            });
        }

        /** {@return whether a catch of {@code caught}, empty for a finally, takes {@code thrown}; no when a type cannot be read} */
        private boolean takes(String caught, String thrown) {
            if (caught.isEmpty() || caught.equals(thrown)) {
                return true;
            }
            try {
                return typePool.describe(thrown.replace('/', '.')).resolve()
                        .isAssignableTo(typePool.describe(caught.replace('/', '.')).resolve());
            } catch (RuntimeException e) { // NOPMD - an unresolvable type is not a weaving failure
                return false;
            }
        }

        /** {@return whether a call with {@code descriptor} takes a {@code Throwable}, {@code Exception} or {@code InterruptedException}} */
        private static boolean takesAnException(String descriptor) {
            for (Type argument : Type.getArgumentTypes(descriptor)) {
                String name = argument.getInternalName();
                if ("java/lang/Throwable".equals(name) || "java/lang/Exception".equals(name)
                        || "java/lang/InterruptedException".equals(name)) {
                    return true;
                }
            }
            return false;
        }

        /** {@return the indexes control can pass to after the instruction at {@code at}} */
        private List<Integer> successors(int at) {
            List<Integer> next = new ArrayList<>(2);
            Insn insn = insns.get(at);
            int opcode = insn.opcode();
            for (Label label : insn.targets()) {
                Integer index = labelAt.get(label);
                if (index != null) {
                    next.add(index);
                }
            }
            boolean ends = opcode == Opcodes.GOTO || opcode == Opcodes.ATHROW
                    || opcode == Opcodes.TABLESWITCH || opcode == Opcodes.LOOKUPSWITCH
                    || (opcode >= Opcodes.IRETURN && opcode <= Opcodes.RETURN);
            if (!ends) {
                next.add(at + 1);
            }
            if (!mayThrowIntoAHandler(insn) || leadsStraightToAThrowOrARestore(at)) {
                return next;
            }
            for (Block block : blocks) {
                if (INTERRUPTED_EXCEPTION.equals(block.type())) {
                    continue;
                }
                Integer start = labelAt.get(block.start());
                Integer end = labelAt.get(block.end());
                Integer handler = labelAt.get(block.handler());
                if (start != null && end != null && handler != null && at >= start && at < end) {
                    next.add(handler);
                }
            }
            return next;
        }
    }
}
