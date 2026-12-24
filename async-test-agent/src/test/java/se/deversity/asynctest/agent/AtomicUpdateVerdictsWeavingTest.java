package se.deversity.asynctest.agent;

import com.example.agentfixture.SequenceNumberPoolBean;
import com.example.agentfixture.UpdatedSequenceNumberBean;
import net.bytebuddy.ByteBuddy;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.dynamic.ClassFileLocator;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * The weaver hands an arithmetic update no read of its method decides to the {@code Unrelated} twin,
 * which the detector takes as a swap, and keeps the check-then-act hook where a read decides it
 * (#1611). Both directions are read off the woven bytes.
 */
class AtomicUpdateVerdictsWeavingTest {

    private static final String BEAN = "com/example/agentfixture/SequenceNumberPoolBean";
    private static final String TELEMETRY = "se/deversity/asynctest/telemetry/TelemetryRegistry";

    @Test
    void aChangeCounterBumpedOnEveryPathTakesTheUnrelatedTwins() throws IOException {
        assertEquals(List.of("incrementAndGetAtomicLongUnrelated", "getAndIncrementAtomicIntegerUnrelated"),
                updateHooksIn(woven(), "release"));
    }

    @Test
    void anUpdateAReadDecidesKeepsTheCheckThenActHook() throws IOException {
        byte[] woven = woven();
        assertEquals(List.of("incrementAndGetAtomicInteger"), updateHooksIn(woven, "admit"));
        assertEquals(List.of("addAndGetAtomicInteger"), updateHooksIn(woven, "admitThroughAHelper"));
        assertEquals(List.of("getAndAddAtomicInteger"), updateHooksIn(woven, "admitOnIntValue"));
    }

    @Test
    void updaterAndHandleBumpsOnEveryPathTakeTheUnrelatedTwins() throws IOException {
        assertEquals(List.of("incrementAndGetLongUpdaterUnrelated", "getAndIncrementIntUpdaterUnrelated",
                        "intUpdateAsStatement getAndAddUnrelated"), // its answer is ignored, so the hook is told the form
                updateHooksIn(woven(UpdatedSequenceNumberBean.class), "release"));
    }

    @Test
    void updaterAndHandleUpdatesAReadDecidesKeepTheCheckThenActHooks() throws IOException {
        byte[] woven = woven(UpdatedSequenceNumberBean.class);
        assertEquals(List.of("incrementAndGetIntUpdater"), updateHooksIn(woven, "admit"));
        assertEquals(List.of("getAndAddInt"), updateHooksIn(woven, "admitThroughTheHandle"));
    }

    private static byte[] woven() throws IOException {
        return woven(SequenceNumberPoolBean.class);
    }

    private static byte[] woven(Class<?> bean) throws IOException {
        byte[] original;
        try (InputStream in = bean.getClassLoader().getResourceAsStream(
                bean.getName().replace('.', '/') + ".class")) {
            assertNotNull(in, "fixture class must be on the test class path");
            original = in.readAllBytes();
        }
        return new ByteBuddy()
                .redefine(TypeDescription.ForLoadedType.of(bean),
                        ClassFileLocator.Simple.of(bean.getName(), original))
                .visit(AsyncTestAgent.fieldWeaving())
                .make()
                .getBytes();
    }

    /** {@return the arithmetic-update hooks the woven method calls, in order, each with the form it is told, if any} */
    private static List<String> updateHooksIn(byte[] woven, String method) {
        List<String> hooks = new ArrayList<>();
        new ClassReader(woven).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
                                             String[] exceptions) {
                if (!method.equals(name)) {
                    return null;
                }
                return new MethodVisitor(Opcodes.ASM9) {
                    private Object constant = "";

                    @Override
                    public void visitLdcInsn(Object value) {
                        constant = value;
                    }

                    @Override
                    public void visitMethodInsn(int opcode, String owner, String hook, String desc,
                                                boolean isInterface) {
                        if (TELEMETRY.equals(owner) && hook.matches("(incrementAndGet|getAndIncrement|"
                                + "decrementAndGet|getAndDecrement|addAndGet|getAndAdd)(Acquire|Release)?"
                                + "(Atomic|IntUpdater|LongUpdater|Int|Long).*")) {
                            hooks.add(hook);
                        } else if (TELEMETRY.equals(owner) && hook.endsWith("UpdateAsStatement")) {
                            hooks.add(hook + " " + constant);
                        }
                    }
                };
            }
        }, 0);
        return hooks;
    }
}
