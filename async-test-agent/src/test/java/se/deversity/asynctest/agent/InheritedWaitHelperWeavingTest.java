package se.deversity.asynctest.agent;

import com.example.agentfixture.InheritedWaitPool;
import com.example.agentfixture.InheritedWaitPoolBase;
import com.example.agentfixture.LateInheritedWaitBase;
import com.example.agentfixture.LateInheritedWaitPool;
import net.bytebuddy.ByteBuddy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import net.bytebuddy.jar.asm.ClassReader;
import net.bytebuddy.jar.asm.ClassVisitor;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import se.deversity.asynctest.AgentMonitorHooks;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A wait helper a subclass inherits and calls under its own name (#1607).
 *
 * <p>commons-pool2 2.13.1's {@code GenericObjectPool.create(Duration)} loops
 * {@code while (create == null)} around {@code wait(makeObjectCountLock, remaining)}, which
 * {@code BaseGenericObjectPool} declares; the bytecode names {@code GenericObjectPool} as the owner.
 * The weaver read a call on the class's own name as a call to a method the class declares, so the
 * class's own methods that wait only through such a helper were not known to wait, and a subclass
 * woven before its superclass, the order load-time weaving delivers, was never woven again. The
 * loop then read as an {@code if}, and {@code SpuriousWakeupDetector} reported the pool at FACT.
 */
class InheritedWaitHelperWeavingTest {

    @AfterEach
    void restoreTheProductionAction() {
        StaleCallerRetransformer.useRetransformer(null);
    }

    @Test
    @DisplayName("a loop around a helper inherited under the class's own name is marked, and an if around it is not")
    void anInheritedHelperCalledUnderTheOwnNameIsResolved() {
        weave(InheritedWaitPoolBase.class);
        Map<String, Integer> marks = countMarks(weave(InheritedWaitPool.class));
        assertEquals(1, marks.get("loopOnInheritedHelper"), "the guarded loop: " + marks);
        assertEquals(0, marks.get("awaitOnceThroughInherited"), "an if is not a loop: " + marks);
        assertEquals(1, marks.get("loopAroundAWaitingMethod"),
                "a method that waits only through the inherited helper waits, so a loop around it "
                        + "is a wait loop: " + marks);
    }

    @Test
    @DisplayName("a subclass woven before its superclass is woven again, and marked, once the superclass registers")
    void aSubclassWovenFirstIsRewoven() {
        Set<String> asked = new LinkedHashSet<>();
        StaleCallerRetransformer.useRetransformer(asked::addAll);

        Map<String, Integer> before = countMarks(weave(LateInheritedWaitPool.class));
        assertEquals(0, before.get("loopOnLateInheritedHelper"),
                "the premise: with the superclass unknown the loop cannot be marked: " + before);

        weave(LateInheritedWaitBase.class);
        String sub = LateInheritedWaitPool.class.getName().replace('.', '/');
        assertTrue(asked.contains(sub),
                "registering the superclass's waiting method must hand back the subclass that "
                        + "called it under its own name. Handed back: " + asked);

        Map<String, Integer> after = countMarks(weave(LateInheritedWaitPool.class));
        assertEquals(1, after.get("loopOnLateInheritedHelper"), "after the re-weave: " + after);
    }

    @Test
    @DisplayName("commons-pool2's create loop around the inherited wait is marked and confirms the wait")
    void thePoolsCreateLoopIsMarked() {
        weave(InheritedWaitPoolBase.class);
        byte[] woven = weave(com.example.agentfixture.InheritedWaitCreateLoop.class);
        Map<String, Integer> marks = countMarks(woven);
        Map<String, Integer> returned = countCalls(woven, "loopWaitReturned");
        assertTrue(marks.get("create") >= 1,
                "every back-edge of while (create == null), which javac may compile as several: " + marks);
        assertEquals(1, returned.get("create"), "the wait the loop encloses is confirmed as it returns: " + returned);
    }

    /** {@return how many static calls of the named ()V hook the woven class carries, per method} */
    private static Map<String, Integer> countCalls(byte[] woven, String hook) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        new ClassReader(woven).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                                             String signature, String[] exceptions) {
                counts.putIfAbsent(name, 0);
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitMethodInsn(int opcode, String owner, String method,
                                                String desc, boolean isInterface) {
                        if (opcode == Opcodes.INVOKESTATIC && hook.equals(method) && "()V".equals(desc)) {
                            counts.merge(name, 1, Integer::sum);
                        }
                    }
                };
            }
        }, ClassReader.SKIP_FRAMES);
        return counts;
    }

    @Test
    @DisplayName("a subclass woven with its loader, before its superclass ever is, reads the superclass's waits itself")
    void aSubclassWovenFirstUnderJavaagentReadsItsSuperclass() {
        Map<String, Integer> marks = countMarks(new ByteBuddy()
                .redefine(com.example.agentfixture.EarlyInheritedWaitPool.class)
                .visit(CollectionAccessWeaver.forLoader(
                        CollectionAccessWeaver.monitorSubstitutions(AgentMonitorHooks.class).get(0),
                        com.example.agentfixture.EarlyInheritedWaitPool.class.getClassLoader()))
                .make()
                .getBytes());
        assertEquals(1, marks.get("loopOnEarlyInheritedHelper"),
                "under -javaagent the transformer cannot retransform, so the subclass is woven "
                        + "once, before its superclass: it has to learn the helper waits from the "
                        + "superclass's bytes. Marks were " + marks);
        assertEquals(0, marks.get("loopOnInheritedPause"),
                "a sibling helper of the same superclass that never waits stays unmarked: " + marks);
    }

    @Test
    @DisplayName("the superclass read walks past a parent that declares nothing, and follows the helper's own calls")
    void aGrandparentsIndirectWaitIsRead() {
        Map<String, Integer> marks = countMarks(new ByteBuddy()
                .redefine(com.example.agentfixture.DeepInheritedWaitPool.class)
                .visit(CollectionAccessWeaver.forLoader(
                        CollectionAccessWeaver.monitorSubstitutions(AgentMonitorHooks.class).get(0),
                        com.example.agentfixture.DeepInheritedWaitPool.class.getClassLoader()))
                .make()
                .getBytes());
        assertEquals(1, marks.get("loopOnDeepInheritedHelper"),
                "waitOnDeepLock is declared two levels up and waits through a private method of "
                        + "its class. Marks were " + marks);
    }

    /** {@return the class woven with the monitor table, which is the table carrying the hook} */
    private static byte[] weave(Class<?> type) {
        return new ByteBuddy()
                .redefine(type)
                .visit(CollectionAccessWeaver.monitorSubstitutions(AgentMonitorHooks.class).get(0))
                .make()
                .getBytes();
    }

    /** {@return how many loop back-edge marks the woven class carries, per method} */
    private static Map<String, Integer> countMarks(byte[] woven) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        new ClassReader(woven).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                                             String signature, String[] exceptions) {
                counts.putIfAbsent(name, 0);
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitMethodInsn(int opcode, String owner, String method,
                                                String desc, boolean isInterface) {
                        if (opcode == Opcodes.INVOKESTATIC
                                && "loopBackEdge".equals(method) && "()V".equals(desc)) {
                            counts.merge(name, 1, Integer::sum);
                        }
                    }
                };
            }
        }, ClassReader.SKIP_FRAMES);
        return counts;
    }
}
