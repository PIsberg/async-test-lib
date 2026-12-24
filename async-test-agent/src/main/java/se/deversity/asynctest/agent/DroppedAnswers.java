package se.deversity.asynctest.agent;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import java.nio.charset.StandardCharsets;
import java.util.BitSet;
import java.util.HashMap;
import java.util.Map;

/**
 * Finds the {@code getAndSet} calls whose answer the program throws away: {@code live.getAndSet(fresh)} written as a
 * statement, or as the body of a {@code Runnable}.
 *
 * <p>Whoever looks at what a {@code getAndSet} returned was handed the object that left the slot. Whoever does not was
 * handed nothing, and an object it knew before it still shares with everybody else that did. javac says so with a
 * {@code POP} right after the call, which a hook put in the place of the call cannot see; so the calls are looked up
 * before they are woven, each by its place among those of its method.
 */
final class DroppedAnswers {

    private static final String NAME = "getAndSet";

    private static final byte[] NAME_BYTES = NAME.getBytes(StandardCharsets.US_ASCII);

    private DroppedAnswers() {
    }

    /** {@return whether a call of {@code name} takes a place in the count, the weaver's and this one's} */
    static boolean isCounted(String name) {
        return NAME.equals(name);
    }

    /**
     * {@return by method name and descriptor, which of its {@code getAndSet} calls are followed by a {@code POP}}
     *
     * @param classBytes the class file's bytes, as they are about to be woven
     */
    static Map<String, BitSet> byMethod(byte[] classBytes) {
        if (!AtomicStoreTaintAnalysis.contains(classBytes, NAME_BYTES)) {
            return Map.of();
        }
        ClassNode type = new ClassNode();
        new ClassReader(classBytes).accept(type, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        Map<String, BitSet> dropped = new HashMap<>();
        for (MethodNode method : type.methods) {
            int place = 0;
            for (AbstractInsnNode insn : method.instructions) {
                if (insn instanceof MethodInsnNode call && isCounted(call.name)) {
                    if (call.getNext() != null && call.getNext().getOpcode() == Opcodes.POP) {
                        dropped.computeIfAbsent(method.name + method.desc, key -> new BitSet()).set(place);
                    }
                    place++;
                }
            }
        }
        return dropped;
    }
}
