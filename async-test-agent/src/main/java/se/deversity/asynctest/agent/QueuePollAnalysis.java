package se.deversity.asynctest.agent;

import org.jspecify.annotations.Nullable;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.AnalyzerException;
import org.objectweb.asm.tree.analysis.BasicInterpreter;
import org.objectweb.asm.tree.analysis.BasicValue;
import org.objectweb.asm.tree.analysis.Interpreter;
import org.objectweb.asm.tree.analysis.Value;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Decides, for each {@code poll()} call in a class's own bytes, whether the call site dereferences
 * the result without testing it for {@code null} (#1278). {@code queue.poll().run()} and
 * {@code Job job = queue.poll(); job.run();} rely on a check made before them, as {@code remove()}
 * does; {@code if (job != null)} and {@code while ((job = queue.poll()) != null)} are the safe take.
 *
 * <p>A taint pass over ASM's basic types, as {@link AtomicStoreTaintAnalysis} is: each value carries
 * the polls it came from, through stores, loads, {@code DUP}s and casts. A poll is unchecked only
 * when its value was dereferenced (a call's receiver, a field or array access, a monitor, a throw)
 * and never reached anything that could test it: a null or reference comparison, an
 * {@code instanceof}, an argument of any call, a return, or a store into a field or an array. So
 * every doubt reads as checked, which keeps the documented fix silent; a poll whose value is
 * discarded is checked too. A method the analysis fails on has every poll checked.
 *
 * <p>Both the analysis and the weaver count {@link #isPoll} calls in instruction order, so a
 * verdict's ordinal means the same call to each. The weaver hands this the bytes it was itself
 * given (#1191).
 */
final class QueuePollAnalysis {

    private static final byte[] POLL_BYTES = "poll".getBytes(StandardCharsets.US_ASCII);

    /** Polls past this many in one method are never judged unchecked: one bit each in a long. */
    private static final int MAX_POLLS = 63;

    /** The hooks for the methods of a {@code Thread}, which take it first (#2290). */
    private static final Set<String> CALLS_ON_A_THREAD = Set.of("threadStart", "threadJoin", "threadIsAlive", "threadGetState",
            "threadInterrupt", "threadIsInterrupted", "threadSetDaemon", "threadSetContextClassLoader");

    private QueuePollAnalysis() {}

    /**
     * {@return whether the call is a no-argument {@code poll()} returning an object, on any
     * receiver}; the one predicate the analysis and the weaver count polls with. A
     * {@code DelayQueue}'s returns a {@code Delayed}
     *
     * @param opcode     the call's opcode
     * @param name       the method name
     * @param descriptor the method descriptor
     */
    static boolean isPoll(int opcode, String name, String descriptor) {
        return (opcode == Opcodes.INVOKEVIRTUAL || opcode == Opcodes.INVOKEINTERFACE)
                && "poll".equals(name) && descriptor.startsWith("()L");
    }

    /**
     * {@return per method, keyed by {@code name + descriptor}, whether each {@link #isPoll} call is
     * unchecked, in instruction order; a method with no such call is absent}
     *
     * @param classBytes the class file's bytes, as the weaver was handed them
     */
    static Map<String, List<Boolean>> uncheckedByMethod(byte[] classBytes) {
        Map<String, List<Boolean>> byMethod = new HashMap<>();
        if (!contains(classBytes, POLL_BYTES)) {
            return byMethod;
        }
        ClassNode cn = new ClassNode();
        new ClassReader(classBytes).accept(cn, ClassReader.SKIP_DEBUG);
        for (MethodNode m : cn.methods) {
            List<MethodInsnNode> polls = new ArrayList<>();
            for (AbstractInsnNode insn : m.instructions) {
                if (insn instanceof MethodInsnNode call && isPoll(call.getOpcode(), call.name, call.desc)) {
                    polls.add(call);
                }
            }
            if (!polls.isEmpty()) {
                byMethod.put(m.name + m.desc, verdicts(cn, m, polls));
            }
        }
        return byMethod;
    }

    private static List<Boolean> verdicts(ClassNode cn, MethodNode m, List<MethodInsnNode> polls) {
        // Declared as IdentityHashMap so no reader takes it for an equals map (Error Prone IdentityHashMapUsage).
        @SuppressWarnings("PMD.LooseCoupling")
        IdentityHashMap<AbstractInsnNode, Integer> ordinals = new IdentityHashMap<>();
        for (int i = 0; i < polls.size() && i < MAX_POLLS; i++) {
            ordinals.put(polls.get(i), i);
        }
        PollInterpreter interpreter = new PollInterpreter(ordinals);
        boolean analysed;
        try {
            // Computes the maxs itself: an outer weaver may have inserted values the method's max_stack
            // does not count, and the class writer recomputes it only later (#1964 review).
            new Analyzer<>(interpreter).analyzeAndComputeMaxs(cn.name, m);
            analysed = true;
        } catch (AnalyzerException | RuntimeException e) {
            analysed = false;
        }
        List<Boolean> verdicts = new ArrayList<>(polls.size());
        for (int i = 0; i < polls.size(); i++) {
            long bit = i < MAX_POLLS ? 1L << i : 0L;
            verdicts.add(analysed && (interpreter.dereferenced & bit) != 0
                    && (interpreter.checked & bit) == 0);
        }
        return verdicts;
    }

    /**
     * {@return whether {@code call} is a hook the interrupt weaver inserts before
     * {@code Thread.interrupt()} with a copy of its receiver (#2098)}: its own name, not every hook,
     * since a hook that replaces a call takes its arguments as that call did.
     */
    private static boolean copiesTheReceiver(MethodInsnNode call) {
        return call.getOpcode() == Opcodes.INVOKESTATIC && "interruptSetOnThread".equals(call.name)
                && call.owner.endsWith("/AgentThreadHooks");
    }

    /**
     * {@return whether {@code call} is a hook that the thread table of {@link CollectionAccessWeaver} put in place of a call
     * on a thread} Its first argument is the receiver of that call then, which it dereferences as the call did.
     */
    private static boolean replacesACallOnAThread(MethodInsnNode call) {
        return call.getOpcode() == Opcodes.INVOKESTATIC && CALLS_ON_A_THREAD.contains(call.name)
                && call.owner.endsWith("/AgentThreadHooks");
    }

    /** {@return whether {@code call} is the hook {@code PoolTaskWeaver} inserts before a cast, which returns its argument} */
    private static boolean passesItsArgumentOn(MethodInsnNode call) {
        return call.getOpcode() == Opcodes.INVOKESTATIC && PoolTaskWeaver.VIEW_HOOK.equals(call.name)
                && call.owner.endsWith("/AgentConcurrencyUtilHooks");
    }

    private static boolean contains(byte[] haystack, byte[] needle) {
        outer:
        for (int i = 0; i <= haystack.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return true;
        }
        return false;
    }

    /** A value as ASM's basic analysis sees it, and the polls it came from, one bit each. */
    private record Polled(BasicValue type, long polls) implements Value {
        @Override
        public int getSize() {
            return type.getSize();
        }
    }

    /** The taint rules: every use of a polled value is a dereference, a check, or a pass-through. */
    private static final class PollInterpreter extends Interpreter<Polled> {

        private final BasicInterpreter basic = new BasicInterpreter();
        @SuppressWarnings("PMD.LooseCoupling") // identity on purpose, as in verdicts
        private final IdentityHashMap<AbstractInsnNode, Integer> ordinals;
        /** Polls whose value some instruction dereferenced. */
        long dereferenced;
        /** Polls whose value reached something that could test it. */
        long checked;

        @SuppressWarnings("PMD.LooseCoupling") // identity on purpose, as in verdicts
        PollInterpreter(IdentityHashMap<AbstractInsnNode, Integer> ordinals) {
            super(Opcodes.ASM9);
            this.ordinals = ordinals;
        }

        @Override
        public @Nullable Polled newValue(@Nullable Type type) {
            BasicValue value = basic.newValue(type);
            return value == null ? null : new Polled(value, 0L);
        }

        @Override
        public Polled newOperation(AbstractInsnNode insn) throws AnalyzerException {
            return new Polled(basic.newOperation(insn), 0L);
        }

        @Override
        public Polled copyOperation(AbstractInsnNode insn, Polled value) throws AnalyzerException {
            return new Polled(basic.copyOperation(insn, value.type()), value.polls());
        }

        @Override
        public @Nullable Polled unaryOperation(AbstractInsnNode insn, Polled value) throws AnalyzerException {
            BasicValue result = basic.unaryOperation(insn, value.type());
            switch (insn.getOpcode()) {
                case Opcodes.CHECKCAST -> {
                    return new Polled(result, value.polls());
                }
                case Opcodes.GETFIELD, Opcodes.ARRAYLENGTH, Opcodes.ATHROW,
                     Opcodes.MONITORENTER, Opcodes.MONITOREXIT -> dereferenced |= value.polls();
                // IFNULL, IFNONNULL, INSTANCEOF test it; PUTSTATIC lets it escape.
                default -> checked |= value.polls();
            }
            return result == null ? null : new Polled(result, 0L);
        }

        @Override
        public @Nullable Polled binaryOperation(AbstractInsnNode insn, Polled value1, Polled value2)
                throws AnalyzerException {
            BasicValue result = basic.binaryOperation(insn, value1.type(), value2.type());
            int opcode = insn.getOpcode();
            if (opcode == Opcodes.PUTFIELD || (opcode >= Opcodes.IALOAD && opcode <= Opcodes.SALOAD)) {
                dereferenced |= value1.polls();
                checked |= value2.polls();
            } else {
                checked |= value1.polls() | value2.polls();
            }
            return result == null ? null : new Polled(result, 0L);
        }

        @Override
        public @Nullable Polled ternaryOperation(AbstractInsnNode insn, Polled value1, Polled value2,
                                                 Polled value3) throws AnalyzerException {
            BasicValue result = basic.ternaryOperation(insn, value1.type(), value2.type(), value3.type());
            dereferenced |= value1.polls();
            checked |= value2.polls() | value3.polls();
            return result == null ? null : new Polled(result, 0L);
        }

        @Override
        public @Nullable Polled naryOperation(AbstractInsnNode insn, List<? extends Polled> values)
                throws AnalyzerException {
            List<BasicValue> types = new ArrayList<>(values.size());
            for (Polled value : values) {
                types.add(value.type());
            }
            BasicValue result = basic.naryOperation(insn, types);
            int opcode = insn.getOpcode();
            if (insn instanceof MethodInsnNode call && passesItsArgumentOn(call)) {
                // The cast hook PoolTaskWeaver puts before a CHECKCAST hands back what it was given, so
                // a poll behind it is the same poll (#2242 review).
                return result == null ? null : new Polled(result, values.get(0).polls());
            }
            if (insn instanceof MethodInsnNode call && copiesTheReceiver(call)) {
                // A copy of the receiver the next call dereferences, handed to an observing hook an
                // outer weaver inserted: no test of it (#2098 review).
                return result == null ? null : new Polled(result, 0L);
            }
            boolean hasReceiver = opcode == Opcodes.INVOKEVIRTUAL || opcode == Opcodes.INVOKEINTERFACE
                    || opcode == Opcodes.INVOKESPECIAL
                    || (insn instanceof MethodInsnNode hook && replacesACallOnAThread(hook));
            for (int i = 0; i < values.size(); i++) {
                if (hasReceiver && i == 0) {
                    dereferenced |= values.get(i).polls();
                } else {
                    checked |= values.get(i).polls();
                }
            }
            if (result == null) {
                return null;
            }
            Integer ordinal = ordinals.get(insn);
            return new Polled(result, ordinal == null ? 0L : 1L << ordinal);
        }

        @Override
        public void returnOperation(AbstractInsnNode insn, Polled value, Polled expected)
                throws AnalyzerException {
            basic.returnOperation(insn, value.type(), expected.type());
            checked |= value.polls();
        }

        @Override
        public Polled merge(Polled value1, Polled value2) {
            return new Polled(basic.merge(value1.type(), value2.type()), value1.polls() | value2.polls());
        }
    }
}
