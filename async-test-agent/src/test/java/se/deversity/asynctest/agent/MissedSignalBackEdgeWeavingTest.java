package se.deversity.asynctest.agent;

import com.example.agentfixture.WaitLoopShapesSample;
import net.bytebuddy.ByteBuddy;
import net.bytebuddy.dynamic.ClassFileLocator;
import net.bytebuddy.pool.TypePool;
import net.bytebuddy.jar.asm.ClassReader;
import net.bytebuddy.jar.asm.ClassVisitor;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AgentMonitorHooks;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Which wait shapes get a loop back-edge mark, read off the woven bytecode (#707).
 *
 * <p>The marks decide whether {@code MissedSignalDetector} reads a wait as a predicate loop's or as
 * the missed-signal bug, and the rule has two halves that no runtime fixture can separate. A wait
 * whose loop never comes back over it is reported whether or not the back-edge is marked, because
 * nothing ever reaches the mark; and the shape the second half exists for,
 * {@link WaitLoopShapesSample#endlessWait}, does not terminate, so it cannot be a fixture at all.
 * Counting the emitted {@code loopBackEdge} calls sees the decision directly.
 *
 * <p>The two halves, each with the shape that fails without it:
 *
 * <ul>
 *   <li>the back-edge is an unconditional {@code goto}. javac puts a {@code while} loop's test at
 *       the top and closes the loop with a {@code goto}; {@code do { wait(); } while (!ready)}
 *       closes it with the test itself. Without this, {@code doWhileLoop} is marked.</li>
 *   <li>a conditional jump stands between the loop's head and the wait, so the thread reads
 *       something before it blocks. Without this, {@code continueLoop} and {@code endlessWait}
 *       are marked.</li>
 * </ul>
 *
 * <p>The runtime consequences are pinned by {@code LoopWaitHandOffBean} and its siblings; this is
 * the gate that keeps the weaver's own answer honest when a shape is added.
 */
class MissedSignalBackEdgeWeavingTest {

    private static Map<String, Integer> marksByMethod;

    /** How many wait-returned calls each method got, after the waits a marked loop encloses (#1555). */
    private static Map<String, Integer> returnsByMethod;

    @BeforeAll
    static void weaveTheShapes() {
        byte[] woven = new ByteBuddy()
                .redefine(WaitLoopShapesSample.class)
                .visit(CollectionAccessWeaver.monitorSubstitutions(AgentMonitorHooks.class).get(0))
                .make()
                .getBytes();

        Map<String, Integer> counts = new LinkedHashMap<>();
        Map<String, Integer> returns = new LinkedHashMap<>();
        new ClassReader(woven).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                                             String signature, String[] exceptions) {
                counts.putIfAbsent(name, 0);
                returns.putIfAbsent(name, 0);
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitMethodInsn(int opcode, String owner, String method,
                                                String desc, boolean isInterface) {
                        if (opcode == Opcodes.INVOKESTATIC
                                && "loopBackEdge".equals(method) && "()V".equals(desc)) {
                            counts.merge(name, 1, Integer::sum);
                        }
                        if (opcode == Opcodes.INVOKESTATIC
                                && "loopWaitReturned".equals(method) && "()V".equals(desc)) {
                            returns.merge(name, 1, Integer::sum);
                        }
                    }
                };
            }
        }, ClassReader.SKIP_FRAMES);
        marksByMethod = counts;
        returnsByMethod = returns;
    }

    @Test
    @DisplayName("a predicate loop around a wait is marked, in the same method and across one")
    void predicateLoopsAreMarked() {
        assertEquals(1, marksByMethod.get("whileLoop"),
                "while (!ready) { ...; wait(); } is the shape a correct wait belongs in: its "
                        + "back-edge is the goto that closes the loop, and the predicate is read "
                        + "before the wait. Marks were " + marksByMethod);
        assertEquals(1, marksByMethod.get("deadlineLoop"),
                "while (!ready) { wait(t); if (late) return; } closes with the deadline test, a "
                        + "conditional jump back to the head, and reads ready before it waits (#1551). "
                        + "Marks were " + marksByMethod);
        assertEquals(1, marksByMethod.get("crossMethodLoop"),
                "the loop is here and the wait is in awaitOnce, which is declared afterwards. "
                        + "Recognising it is the whole reason the monitor wrapper buffers a class "
                        + "before emitting it; a single pass marks nothing. Marks were "
                        + marksByMethod);
    }

    @Test
    @DisplayName("a do/while behind an entry guard on its own predicate is marked (#1605)")
    void guardedDoWhilesAreMarked() {
        for (String guarded : new String[] {"guardedDoWhile", "guardedDoWhileCatchingTheInterrupt",
                "wrappedDoWhile", "nullGuardedDoWhile", "wrappedNullDoWhile", "wrappedNonNullDoWhile"}) {
            assertEquals(1, marksByMethod.get(guarded), guarded + " reads the predicate before it "
                    + "first waits, in the guard in front of the loop, and again on every wakeup: "
                    + "cache2k's Entry.waitForProcessing is this shape. Marks were " + marksByMethod);
        }
    }

    @Test
    @DisplayName("a guarded loop whose deadline test comes last is marked, and its wait confirms itself (#1725)")
    void guardedDeadlineLastLoopsAreMarked() {
        for (String guarded : new String[] {"deadlineLastLoop", "sshdAwait", "deadlineLastWithMoreBody",
                "wrappedDeadlineLastLoop"}) {
            assertEquals(1, marksByMethod.get(guarded), guarded + " reads its predicate before the first "
                    + "wait and after each one; only the deadline closes the loop. Marks were " + marksByMethod);
            assertEquals(1, returnsByMethod.get(guarded), guarded + " leaves through the predicate test, "
                    + "before the back-edge, so the wait must confirm itself. Returns were " + returnsByMethod);
        }
        assertEquals(2, marksByMethod.get("continueAfterTheTest"),
                "both jumps back of a guarded loop whose test after the wait leaves are marked, the "
                        + "continue and the closing goto (#1733). Marks were " + marksByMethod);
        assertEquals(1, marksByMethod.get("conditionDeadlineLast"),
                "the same loop around a Condition, guarded under its lock. Marks were " + marksByMethod);
    }

    @Test
    @DisplayName("the interrupt weaver's probe between a receiver and its call does not cost a loop its mark (#2117 review)")
    void theInterruptProbeLeavesTheMarkAlone() throws Exception {
        assertEquals(1, marksByMethod.get("calledPredicateDeadlineLast"),
                "without a probe, the predicate read through isReady() marks the loop. Marks were " + marksByMethod);
        // The probe goes between ALOAD 0 and the isReady() call, where the interrupt weaver puts it
        // inside a range a loop-leaving catch protects; it takes and leaves nothing.
        String name = WaitLoopShapesSample.class.getName();
        net.bytebuddy.jar.asm.ClassWriter writer = new net.bytebuddy.jar.asm.ClassWriter(0);
        new ClassReader(ClassFileLocator.ForClassLoader.read(WaitLoopShapesSample.class)).accept(
                new ClassVisitor(Opcodes.ASM9, writer) {
                    @Override
                    public MethodVisitor visitMethod(int access, String method, String descriptor,
                                                     String signature, String[] exceptions) {
                        MethodVisitor next = super.visitMethod(access, method, descriptor, signature, exceptions);
                        if (!"calledPredicateDeadlineLast".equals(method)) {
                            return next;
                        }
                        return new MethodVisitor(Opcodes.ASM9, next) {
                            @Override
                            public void visitMethodInsn(int opcode, String owner, String callee, String desc,
                                                        boolean isInterface) {
                                if ("isReady".equals(callee)) {
                                    super.visitMethodInsn(Opcodes.INVOKESTATIC, "se/deversity/asynctest/AgentThreadHooks",
                                            "interruptCallProtected", "()V", false);
                                }
                                super.visitMethodInsn(opcode, owner, callee, desc, isInterface);
                            }
                        };
                    }
                }, 0);
        ClassFileLocator locator = new ClassFileLocator.Compound(
                ClassFileLocator.Simple.of(name, writer.toByteArray()), ClassFileLocator.ForClassLoader.ofSystemLoader());
        byte[] woven = new ByteBuddy()
                .redefine(TypePool.Default.of(locator).describe(name).resolve(), locator)
                .visit(CollectionAccessWeaver.monitorSubstitutions(AgentMonitorHooks.class).get(0))
                .make()
                .getBytes();
        int[] marks = new int[1];
        int[] probes = new int[1];
        new ClassReader(woven).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String method, String descriptor,
                                             String signature, String[] exceptions) {
                if (!"calledPredicateDeadlineLast".equals(method)) {
                    return null;
                }
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitMethodInsn(int opcode, String owner, String callee,
                                                String desc, boolean isInterface) {
                        if (opcode == Opcodes.INVOKESTATIC && "loopBackEdge".equals(callee) && "()V".equals(desc)) {
                            marks[0]++;
                        }
                        if (InterruptHandlerWeaver.isProbe(opcode, owner, callee, desc)) {
                            probes[0]++;
                        }
                    }
                };
            }
        }, 0);
        assertEquals(2, probes[0], "both isReady() calls carry a probe");
        assertEquals(1, marks[0], "the probe takes and leaves nothing, so isReady() is still read as the "
                + "predicate the jump tests");
    }

    @Test
    @DisplayName("a deadline-last loop whose predicate does not cover every wait is not marked (#1725)")
    void deadlineLastLoopsWithAGapAreNotMarked() {
        for (String gap : new String[] {"unguardedDeadlineLast", "otherGuardDeadlineLast",
                "otherObjectGuardDeadlineLast", "oppositeGuardDeadlineLast", "guardOutsideTheMonitor",
                "sidesteppedGuard", "sometimesUncheckedWakeup", "ifGuardedInACountingLoop", "interruptSkipsTheTest",
                "twoWaitsPerRead", "catchSidestepsTheGuard", "waitAheadOfTheLoop", "halfHeartedGuard",
                "reassignedObject", "guardOutsideTheLock", "relockedAfterTheTest", "continueBeforeTheWork"}) {
            assertEquals(0, marksByMethod.get(gap), gap + " can wait without having read its predicate. "
                    + "Marks were " + marksByMethod);
            assertEquals(0, returnsByMethod.get(gap), gap + ": " + returnsByMethod);
        }
    }

    @Test
    @DisplayName("a Condition's await in a marked loop confirms itself on return too (#1732)")
    void enclosedConditionAwaitsAreConfirmedOnReturn() {
        for (String loop : new String[] {"conditionDeadlineLast", "conditionLoopLeftEarly", "conditionLoopGivingUp"}) {
            assertEquals(1, marksByMethod.get(loop), loop + ": " + marksByMethod);
            assertEquals(1, returnsByMethod.get(loop), loop + " can leave before its back-edge, and its "
                    + "method calls no Object.wait: the await must confirm itself. Returns were " + returnsByMethod);
        }
        for (String unmarked : new String[] {"conditionIfGuarded", "conditionAwaitedInAHelper", "conditionAwaitOnce"}) {
            assertEquals(0, marksByMethod.get(unmarked), unmarked + ": " + marksByMethod);
            assertEquals(0, returnsByMethod.get(unmarked), unmarked + " is no marked loop: " + returnsByMethod);
        }
    }

    @Test
    @DisplayName("an if in front of a do/while that does not guard its predicate is not marked (#1605)")
    void unrelatedGuardsDoNotMark() {
        assertEquals(0, marksByMethod.get("unrelatedIfThenDoWhile"),
                "the if in front falls into the loop whichever way it goes, so the wait still "
                        + "comes before any read of ready. Marks were " + marksByMethod);
        assertEquals(0, marksByMethod.get("otherGuardThenDoWhile"),
                "the guard returns on bail, not on ready, so it says nothing about the predicate "
                        + "the loop waits for. Marks were " + marksByMethod);
    }

    @Test
    @DisplayName("a wait entered before the predicate is read is not marked, in any shape")
    void waitsAheadOfTheirPredicateAreNotMarked() {
        assertEquals(0, marksByMethod.get("doWhileLoop"),
                "do { ...; wait(); } while (!ready) enters wait before it has read ready, so a "
                        + "notify nobody heard strands the first wait of the round. Its back-edge "
                        + "is the predicate test, a conditional jump, not a goto. Marks were "
                        + marksByMethod);
        assertEquals(0, marksByMethod.get("doWhileAlwaysWaits"),
                "the same shape with the deadline clamping the wait instead of guarding it, "
                        + "which is what DoWhileWaitHandOffBean runs so that it reaches wait on "
                        + "every run. The ternary is a conditional jump in front of the wait, so "
                        + "only the goto rule refuses this one. Marks were " + marksByMethod);
        assertEquals(0, marksByMethod.get("continueLoop"),
                "a loop closed by continue does have a goto back-edge, but nothing is read "
                        + "between the loop's head and the wait. Marks were " + marksByMethod);
        assertEquals(0, marksByMethod.get("endlessWait"),
                "while (true) { wait(); } has the goto and no predicate at all. Nothing runs this "
                        + "shape, which is why the gate reads the bytecode. Marks were "
                        + marksByMethod);
        assertEquals(0, marksByMethod.get("breakThenDoWhile"),
                "a break in front of a do/while leaves a goto immediately before the loop head, "
                        + "which is the rotated loop's signature minus the part that matters: the "
                        + "goto jumps clear of the loop rather than into its test. Marks were "
                        + marksByMethod);
        assertEquals(0, marksByMethod.get("ifGuarded"),
                "if (!ready) wait() has no backward jump: the case the mark exists to tell apart. "
                        + "Marks were " + marksByMethod);
        assertEquals(0, marksByMethod.get("awaitOnce"),
                "the helper holds the wait and no loop; the mark belongs to its caller. Marks "
                        + "were " + marksByMethod);
    }

    @Test
    @DisplayName("a wait a marked loop encloses confirms itself on return, so an exit past the goto counts (#1555)")
    void enclosedWaitsAreConfirmedOnReturn() {
        assertEquals(1, returnsByMethod.get("deadlineLoopWithMoreBody"),
                "while (!ready) { wait(t); if (late) return; work(); } leaves by the return past the "
                        + "goto that closes the loop: the wait must confirm itself as it returns. "
                        + "Returns were " + returnsByMethod);
        assertEquals(1, returnsByMethod.get("whileLoop"), "every marked loop's wait gets one: " + returnsByMethod);
        assertEquals(1, returnsByMethod.get("crossMethodLoop"),
                "so does a call into a waiting helper a marked loop encloses: " + returnsByMethod);
        for (String unmarked : new String[] {"doWhileLoop", "doWhileAlwaysWaits", "continueLoop",
                "endlessWait", "breakThenDoWhile", "ifGuarded", "awaitOnce"}) {
            assertEquals(0, returnsByMethod.get(unmarked),
                    unmarked + " is not a marked loop, so its wait must not confirm itself: " + returnsByMethod);
        }
    }
}
