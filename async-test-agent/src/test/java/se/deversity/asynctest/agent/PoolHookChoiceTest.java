package se.deversity.asynctest.agent;

import com.example.agentfixture.PoolCallShapes;
import net.bytebuddy.ByteBuddy;
import net.bytebuddy.asm.AsmVisitorWrapper;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Both weavers send a pool call to the same hooks (#2121 review): the class-typed call to
 * {@code ownershipTaken} and {@code ownershipOffered}, and a call that may reach any implementation,
 * typed by {@code ObjectPool}, {@code KeyedObjectPool} or a {@code BaseObjectPool} subclass, to the
 * hooks that confirm the pool's class first. {@code FieldAccessWeaver} once chose the hook without
 * its type pool, so a {@code BaseObjectPool} subclass got the unconfirmed hooks under
 * {@code fields=true}: a take recorded for a pool that may lend without a lock.
 */
class PoolHookChoiceTest {

    private static final String TELEMETRY = "se/deversity/asynctest/telemetry/TelemetryRegistry";

    private static final List<String> CONFIRMED = List.of("ownershipTakenFromPool", "ownershipOfferedToPool");

    private static final Map<String, List<String>> EXPECTED = Map.of(
            "viaInterface", CONFIRMED,
            "viaKeyedInterface", CONFIRMED,
            "viaBaseSubclass", CONFIRMED,
            "viaClass", List.of("ownershipTaken", "ownershipOffered"));

    @Test
    void theDefaultModeWeaverPicksTheConfirmingHooksForEveryOpenType() {
        assertHooks(PoolHandOffWeaver.INSTANCE, "PoolHandOffWeaver");
    }

    @Test
    void theFieldWeaverPicksTheSameHooks() {
        assertHooks(AsyncTestAgent.fieldWeaving(), "FieldAccessWeaver");
    }

    /** Both modes tell the library when a factory's activateObject starts, bridge and all (#2208). */
    @Test
    void bothWeaversMarkTheEntryOfAFactoryCallback() throws Exception {
        for (AsmVisitorWrapper weaving : List.of(PoolHandOffWeaver.INSTANCE, AsyncTestAgent.fieldWeaving())) {
            assertEquals(List.of("poolCallbackEntered"),
                    callbackEntries("ResettingFactory", "activateObject", weaving));
            assertEquals(List.of("poolCallbackEntered"),
                    callbackEntries("ValidatingFactory", "validateObject", weaving));
            assertEquals(List.of("poolCallbackEntered", "poolCallbackEntered"),
                    callbackEntries("ResettingKeyedFactory", "activateObject", weaving),
                    "the method and the bridge the pool calls");
        }
    }

    private static List<String> callbackEntries(String factory, String method, AsmVisitorWrapper weaving)
            throws ClassNotFoundException {
        Class<?> type = Class.forName("com.example.agentfixture.ActivatingPoolBean$" + factory);
        byte[] woven = new ByteBuddy().redefine(type).visit(weaving).make().getBytes();
        return hooksIn(woven, method, "poolCallbackEntered");
    }

    private static void assertHooks(AsmVisitorWrapper weaving, String weaver) {
        byte[] woven = new ByteBuddy().redefine(PoolCallShapes.class).visit(weaving).make().getBytes();
        EXPECTED.forEach((method, hooks) -> assertEquals(hooks, ownershipHooksIn(woven, method),
                weaver + " in " + method));
    }

    /** {@return the ownership hooks {@code method} calls, in order} */
    private static List<String> ownershipHooksIn(byte[] woven, String method) {
        return hooksIn(woven, method, "ownership");
    }

    private static List<String> hooksIn(byte[] woven, String method, String prefix) {
        List<String> hooks = new ArrayList<>();
        new ClassReader(woven).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
                                             String[] exceptions) {
                if (!method.equals(name)) {
                    return null;
                }
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitMethodInsn(int opcode, String owner, String hook, String desc,
                                                boolean isInterface) {
                        if (TELEMETRY.equals(owner) && hook.startsWith(prefix)) {
                            hooks.add(hook);
                        }
                    }
                };
            }
        }, 0);
        return hooks;
    }
}
