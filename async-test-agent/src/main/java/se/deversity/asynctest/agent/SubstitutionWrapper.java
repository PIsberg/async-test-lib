package se.deversity.asynctest.agent;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.bytebuddy.asm.AsmVisitorWrapper;
import net.bytebuddy.description.field.FieldDescription;
import net.bytebuddy.description.field.FieldList;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.method.MethodList;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.dynamic.ClassFileLocator;
import net.bytebuddy.implementation.Implementation;
import net.bytebuddy.jar.asm.ClassReader;
import net.bytebuddy.jar.asm.ClassVisitor;
import net.bytebuddy.jar.asm.ClassWriter;
import net.bytebuddy.jar.asm.Label;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import net.bytebuddy.pool.TypePool;

import se.deversity.asynctest.agent.SubstitutionTable.Target;

/** Applies one table of {@link Target}s to every method of a woven class. */
record SubstitutionWrapper(List<Target> targets, boolean sparesTypeInitializer,
                                   @org.jspecify.annotations.Nullable ClassFileLocator supertypes)
        implements AsmVisitorWrapper {

    SubstitutionWrapper(List<Target> targets) {
        this(targets, false);
    }

    SubstitutionWrapper(List<Target> targets, boolean sparesTypeInitializer) {
        this(targets, sparesTypeInitializer, null);
    }

    /** {@return whether this table substitutes a no-argument {@code poll()}, whose call sites get verdicts (#1278)} */
    boolean judgesPolls() {
        for (Target target : targets) {
            if (!target.isStatic() && "poll".equals(target.methodName())
                    && "()Ljava/lang/Object;".equals(target.callSiteDescriptor())) {
                return true;
            }
        }
        return false;
    }

    /** {@return whether the class declares a private method, the only kind {@link InitializerHelpers#initializerOnlyHelpers} can spare} */
    private static boolean declaresAPrivateMethod(MethodList<?> methods) {
        for (MethodDescription method : methods) {
            if (method.isPrivate()) {
                return true;
            }
        }
        return false;
    }

    /** {@return the helpers {@link InitializerHelpers#initializerOnlyHelpers} spares, or none when the analysis fails, which weaves them all} */
    private static Set<String> sparedHelpers(byte[] bytes) {
        try {
            return InitializerHelpers.initializerOnlyHelpers(bytes);
        } catch (RuntimeException | LinkageError e) {
            return Set.of();
        }
    }

    /** {@return the poll verdicts of {@link QueuePollAnalysis}, or none when the analysis fails, which weaves every poll as checked} */
    private static Map<String, List<Boolean>> uncheckedPolls(byte[] bytes) {
        try {
            return QueuePollAnalysis.uncheckedByMethod(bytes);
        } catch (RuntimeException | LinkageError e) {
            return Map.of();
        }
    }

    /** {@return a visitor substituting each method of the class as it arrives} */
    private ClassVisitor streaming(TypeDescription instrumentedType, ClassVisitor classVisitor,
                                   TypePool typePool, Map<String, Boolean> assignable,
                                   Map<String, List<Boolean>> pollVerdicts,
                                   Set<String> initializerHelpers) {
        return new ClassVisitor(Opcodes.ASM9, classVisitor) {
            private @org.jspecify.annotations.Nullable String sourceFile;

            @Override
            public void visitSource(String source, String debug) {
                sourceFile = source;
                super.visitSource(source, debug);
            }

            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                                             String signature, String[] exceptions) {
                MethodVisitor delegate =
                        super.visitMethod(access, name, descriptor, signature, exceptions);
                // The collection table leaves a type initializer alone, as
                // FieldAccessWeaver does: it runs once, under the class's initialization
                // lock, before another thread can read what it built, so a table it
                // fills cannot race with the reads that follow. A private method only the
                // initializer reaches runs inside it the same way, so it is spared too
                // (FreeMarker's putBI, #1616); any other method it calls is substituted.
                // What the initializer keeps a reference to is called after it, though (#2381).
                if (delegate == null || (sparesTypeInitializer && initializerHelpers.contains(name + descriptor))) {
                    return delegate;
                }
                // A bridge calls the method that overrides the wider one with narrower types.
                // That call names a row's own type too, and its hook would call the wider one,
                // which is the bridge again, until the stack ran out.
                if ((access & Opcodes.ACC_BRIDGE) != 0) {
                    return delegate;
                }
                SubstitutingMethodVisitor substituting = new SubstitutingMethodVisitor(delegate, targets, typePool, assignable,
                        access, name, descriptor, instrumentedType.getInternalName(),
                        Collections.emptySet(), null)
                        .withUncheckedPolls(pollVerdicts.getOrDefault(name + descriptor, List.of()))
                        .from(sourceFile);
                return sparesTypeInitializer && "<clinit>".equals(name)
                        ? new KeptReferences(delegate, substituting, substituting::redirects) : substituting;
            }
        };
    }

    /** {@return whether this is the monitor table, the one that marks loops around waits} */
    boolean carriesTheLoopHook() {
        for (Target target : targets) {
            if (target.hasLoopBackEdgeHook()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Asks for {@code COMPUTE_MAXS}, never {@code COMPUTE_FRAMES}: a synchronized-method
     * variant loads the monitor on top of the call's own arguments, one value deeper than the
     * method was compiled for. The agent always weaves monitors next to these tables, and that
     * visitor asks too, but a table applied on its own must not depend on it (#796).
     */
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
        // Never substitute inside the library itself. AgentCollectionHooks.mapPut ends by
        // calling Map.put, so weaving it would replace that call with a call to itself. The
        // agent's global ignore already excludes the root; this guard keeps the property
        // local to the class that depends on it.
        if (instrumentedType.getName().startsWith(SubstitutionTable.LIBRARY_ROOT)) {
            return classVisitor;
        }
        // Owner-to-entry assignability answers, per woven class: owners repeat heavily
        // inside one class, and the pool lookup is the only non-trivial cost here.
        Map<String, Boolean> assignable = new HashMap<>();
        // Only the monitor table carries a back-edge hook, and only it pays for buffering.
        // Every other table emits each method as it arrives.
        Target loopHook = null;
        for (Target target : targets) {
            if (target.hasLoopBackEdgeHook()) {
                loopHook = target;
                break;
            }
        }
        if (loopHook == null) {
            boolean judgesPolls = judgesPolls();
            boolean sparesHelpers = sparesTypeInitializer && declaresAPrivateMethod(methods);
            if (!judgesPolls && !sparesHelpers) {
                return streaming(instrumentedType, classVisitor, typePool, assignable, Map.of(),
                        Set.of());
            }
            // A poll's verdict needs the whole method, so the class is buffered as handed to
            // this wrapper, analysed, then replayed through the substitution (#1278), as
            // FieldAccessWeaver does for its store verdicts (#1191). A method grown past 32 KB is
            // rewritten with the raised frame limits (#1992).
            ClassWriter buffer = FrameComputeLimits.raised(new ClassWriter(0));
            return new ClassVisitor(Opcodes.ASM9, buffer) {
                @Override
                public void visitEnd() {
                    super.visitEnd();
                    byte[] bytes = buffer.toByteArray();
                    new ClassReader(bytes).accept(streaming(instrumentedType, classVisitor, typePool,
                            assignable, judgesPolls ? uncheckedPolls(bytes) : Map.of(),
                            sparesHelpers ? sparedHelpers(bytes) : Set.of()), readerFlags);
                }
            };
        }
        // Past here the whole class is buffered and replayed at visitEnd, because a loop
        // around a wait can be in a method declared before the one that waits (#707) and a
        // MethodVisitor learns of the callee only as it passes. The cheaper shapes are both
        // unavailable: an AsmVisitorWrapper is handed a ClassVisitor and never the class
        // bytes, so there is nothing to run a second ClassReader over, and Byte Buddy's
        // shaded ASM ships no tree API to hold a method in. Buffering is bounded by one
        // class, which the format already bounds; what it costs is paid once per woven class.
        Target finalLoopHook = loopHook;
        Set<String> trackedNames = new HashSet<>();
        for (Target target : targets) {
            if (target.hasLoopBackEdgeHook()) {
                trackedNames.add(target.methodName());
            }
        }
        List<BufferedMethod> bufferedMethods = new ArrayList<>();
        return new ClassVisitor(Opcodes.ASM9, classVisitor) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                                             String signature, String[] exceptions) {
                BufferedMethod bm = new BufferedMethod(access, name, descriptor, signature,
                        exceptions, instrumentedType.getInternalName(), typePool, assignable);
                bufferedMethods.add(bm);
                return bm;
            }

            @Override
            public void visitEnd() {
                Set<String> declaredMethods = new HashSet<>();
                for (BufferedMethod bm : bufferedMethods) {
                    declaredMethods.add(bm.methodKey());
                }
                Set<String> waitingMethods = new HashSet<>();
                for (BufferedMethod bm : bufferedMethods) {
                    if (bm.directlyWaits() || callsAnInheritedWaitingMethod(bm, declaredMethods)) {
                        waitingMethods.add(bm.methodKey());
                    }
                }
                boolean changed = true;
                while (changed) {
                    changed = false;
                    for (BufferedMethod bm : bufferedMethods) {
                        String key = bm.methodKey();
                        if (!waitingMethods.contains(key)) {
                            for (String callee : bm.calledLocalMethods()) {
                                if (waitingMethods.contains(callee)) {
                                    waitingMethods.add(key);
                                    changed = true;
                                    break;
                                }
                            }
                        }
                    }
                }
                String ownerPrefix = instrumentedType.getInternalName() + ".";
                for (String m : waitingMethods) {
                    WaitingMethods.KNOWN_WAITING_METHODS.add(ownerPrefix + m);
                    boolean newToTheIndex = WaitingMethods.WAITING_OWNERS_BY_SIGNATURE
                            .computeIfAbsent(m, k -> java.util.concurrent.ConcurrentHashMap.newKeySet())
                            .add(instrumentedType.getInternalName());
                    if (newToTheIndex) {
                        // Callers woven before this class could not resolve the signature and
                        // carry no mark. Hand them over to be woven again (#715).
                        StaleCallerRetransformer.signatureBecameWaiting(
                                m, instrumentedType.getInternalName());
                    }
                }
                for (BufferedMethod bm : bufferedMethods) {
                    // A method that waits, here or through a helper of this class, is first
                    // replayed into nothing to learn which of its waits a marked loop
                    // encloses (#1555); the emitting replay confirms each as it returns. So is
                    // one that awaits a Condition, which is no waiting helper to its callers
                    // (#1732). Going by the name only costs a replay that finds nothing.
                    Set<Integer> enclosed = new HashSet<>();
                    Map<Label, Boolean> decided = Collections.emptyMap();
                    if ((waitingMethods.contains(bm.methodKey()) || bm.callsAnyOf(trackedNames))
                            && finalLoopHook.waitReturnedHookName() != null) {
                        SubstitutingMethodVisitor dry = new SubstitutingMethodVisitor(
                                new MethodVisitor(Opcodes.ASM9) { },
                                targets, typePool, assignable, bm.access(), bm.name(), bm.descriptor(),
                                instrumentedType.getInternalName(), waitingMethods, finalLoopHook)
                                .collectingEnclosedCalls(enclosed);
                        bm.replay(dry);
                        decided = dry.loopDecisions();
                    }
                    MethodVisitor downstream = super.visitMethod(bm.access(), bm.name(),
                            bm.descriptor(), bm.signature(), bm.exceptions());
                    SubstitutingMethodVisitor smv = new SubstitutingMethodVisitor(
                            downstream, targets, typePool, assignable, bm.access(), bm.name(),
                            bm.descriptor(), instrumentedType.getInternalName(), waitingMethods,
                            finalLoopHook)
                            .withEnclosedCalls(enclosed)
                            .withLoopDecisions(decided)
                            .withDeclaredMethods(declaredMethods);
                    bm.replay(smv);
                }
                super.visitEnd();
            }

            /*
             * {@return whether {@code bm} calls, under this class's own name, a method this
             * class does not declare and a woven supertype does that waits} The call compiles
             * to the subclass's name, as commons-pool2's {@code GenericObjectPool.create} calls
             * {@code BaseGenericObjectPool.wait(Object, Duration)} (#1607), so it reads as a
             * local call, and a local method nobody here declares can never be in the local
             * waiting set.
             */
            private boolean callsAnInheritedWaitingMethod(BufferedMethod bm, Set<String> declaredMethods) {
                for (String callee : bm.calledLocalMethods()) {
                    if (declaredMethods.contains(callee)) {
                        continue;
                    }
                    String self = instrumentedType.getInternalName();
                    if (WaitingMethods.reachesWaitingMethod(self, callee, typePool, assignable)) {
                        return true;
                    }
                    if (supertypes != null) {
                        WaitingMethods.learnWaitsOfDeclaringSupertype(instrumentedType, callee, supertypes);
                        if (WaitingMethods.reachesWaitingMethod(self, callee, typePool, assignable)) {
                            return true;
                        }
                    }
                }
                return false;
            }
        };
    }
}
