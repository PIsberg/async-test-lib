package se.deversity.asynctest.agent;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.JumpInsnNode;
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
 * handed nothing, and an object it knew before it still shares with everybody else that did. A
 * compiler says so with a {@code POP} behind the call, which a hook put in the place of the call cannot see; so the
 * calls are looked up before they are woven, each by its place among those of its method.
 */
final class DroppedAnswers {

    private static final String NAME = "getAndSet";

    private static final byte[] NAME_BYTES = NAME.getBytes(StandardCharsets.US_ASCII);

    /** How far an answer is followed: a jump may lead back to itself. */
    private static final int MOST_STEPS = 16;

    /** What a label is among the instructions. */
    private static final int NO_INSTRUCTION = -1;

    private DroppedAnswers() {
    }

    /** {@return whether a call of {@code name} takes a place in the count, the weaver's and this one's} */
    static boolean isCounted(String name) {
        return NAME.equals(name) || "getAndSetAcquire".equals(name); // one that only releases is handed nothing either way
    }

    /**
     * {@return by method name and descriptor, which of its {@code getAndSet} calls leave an answer nobody looks at}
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
                    if (isDropped(call)) {
                        dropped.computeIfAbsent(method.name + method.desc, key -> new BitSet()).set(place);
                    }
                    place++;
                }
            }
        }
        return dropped;
    }

    /**
     * {@return whether the answer of {@code call} goes nowhere but to a {@code POP}} javac puts that right behind the
     * call. kotlinc casts the answer first, or jumps to a {@code POP} that two branches share.
     */
    private static boolean isDropped(AbstractInsnNode call) {
        AbstractInsnNode next = call.getNext();
        for (int steps = 0; next != null && steps < MOST_STEPS; steps++) {
            switch (next.getOpcode()) {
                case Opcodes.POP -> {
                    return true;
                }
                case Opcodes.GOTO -> next = ((JumpInsnNode) next).label;
                case Opcodes.CHECKCAST, Opcodes.NOP, NO_INSTRUCTION -> next = next.getNext();
                default -> {
                    return false;
                }
            }
        }
        return false;
    }
}
