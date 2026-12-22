package se.deversity.asynctest.agent;

import org.jspecify.annotations.Nullable;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.IincInsnNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LookupSwitchInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TableSwitchInsnNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.AnalyzerException;
import org.objectweb.asm.tree.analysis.BasicInterpreter;
import org.objectweb.asm.tree.analysis.BasicValue;
import org.objectweb.asm.tree.analysis.Frame;
import org.objectweb.asm.tree.analysis.Interpreter;
import org.objectweb.asm.tree.analysis.Value;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Finds the racy single-check cache of a primitive in a class's own bytes: the shape of
 * {@code String.hashCode()}, whose lost store costs one recomputation and nothing else (#1252).
 *
 * <p>That every racing writer stored the same value does not make a field such a cache: threads that
 * all read 0 and all store {@code count + 1} agree on 1, and that is the lost update at its worst. So
 * the value alone is not evidence, and this decides what the code says about it. A field of
 * {@code this} is a cache in a method when the method
 *
 * <ul>
 *   <li>reads it exactly once, so what it returns is what it checked;</li>
 *   <li>uses the value read in one test only, a comparison with a constant, and stores only on one side
 *       of it: a second branch on it makes what is stored depend on the state it saw;</li>
 *   <li>stores only a value a call, an array element or a {@code final} field of {@code this} went
 *       into, and neither the field's own value nor {@code this}: a constant is a state, and a call
 *       handed {@code this} may read the field;</li>
 *   <li>returns the value it read where it did not store, and the value it stored wherever it did: a
 *       method that starts something once and answers what it saw does not;</li>
 *   <li>makes no call that side whose result is dropped or that has none, and puts no computed value in
 *       another field: such a call is there for its effect, which would happen once per racing
 *       thread;</li>
 *   <li>hands neither the value it read nor {@code this} to anything else.</li>
 * </ul>
 *
 * <p>Everything it cannot show keeps the field's finding: a getter called on {@code this} in the
 * computation, a loop that starts from the value read, a cache of another object's field, a method
 * with a {@code catch} or a {@code finally}. What it cannot see is an effect inside the computing call
 * itself: {@code port = server.bind()} reads as a computation. Limited to
 * fields of 32 bits or fewer, which cannot tear; a {@code boolean} is a flag, never a cached result.
 */
final class SingleCheckCacheAnalysis {

    /** The value is {@code this}. */
    private static final int THIS = 1;
    /** Built from a field the method both reads and writes. */
    private static final int READ = 2;
    /** A call's result, an array element or a {@code final} field of {@code this} went into it. */
    private static final int COMPUTED = 4;
    /** Something other than {@code this} may stand in its place. */
    private static final int NOT_ONLY_THIS = 8;

    private SingleCheckCacheAnalysis() {}

    /** {@return whether a field of this access and descriptor can be such a cache} */
    static boolean canBeCache(int access, String descriptor) {
        return (access & (Opcodes.ACC_STATIC | Opcodes.ACC_FINAL)) == 0 && isSmallInteger(descriptor);
    }

    private static boolean isSmallInteger(String descriptor) {
        return switch (descriptor) {
            case "I", "S", "C", "B" -> true;
            default -> false;
        };
    }

    /**
     * {@return the names of the fields each method caches a value in, keyed by the method's
     * {@code name + descriptor}; methods that cache nothing are left out}
     *
     * @param classBytes the class file's bytes, exactly as the weaver is about to read them
     */
    static Map<String, Set<String>> cachesByMethod(byte[] classBytes) {
        Candidates candidates = new Candidates();
        new ClassReader(classBytes).accept(candidates, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        Map<String, Set<String>> caches = new HashMap<>();
        for (MethodNode method : candidates.methods) {
            Set<String> fields = cachesIn(candidates, method);
            if (!fields.isEmpty()) {
                caches.put(method.name + method.desc, fields);
            }
        }
        return caches;
    }

    /** Collects the fields that can be a cache and the methods that could return one. */
    private static final class Candidates extends ClassVisitor {

        private String owner = "";
        private final Set<String> fields = new HashSet<>();
        private final Set<String> finals = new HashSet<>();
        private final List<MethodNode> methods = new ArrayList<>();

        Candidates() {
            super(Opcodes.ASM9);
        }

        @Override
        public void visit(int version, int access, String name, @Nullable String signature,
                          @Nullable String superName, String @Nullable [] interfaces) {
            owner = name;
        }

        @Override
        public @Nullable FieldVisitor visitField(int access, String name, String descriptor,
                                                 @Nullable String signature, @Nullable Object value) {
            if (canBeCache(access, descriptor)) {
                fields.add(name);
            } else if ((access & (Opcodes.ACC_STATIC | Opcodes.ACC_FINAL)) == Opcodes.ACC_FINAL) {
                finals.add(name);
            }
            return null;
        }

        @Override
        public @Nullable MethodVisitor visitMethod(int access, String name, String descriptor,
                                                   @Nullable String signature,
                                                   String @Nullable [] exceptions) {
            // Any other method is skipped unread: it cannot return the value it cached.
            if ((access & (Opcodes.ACC_STATIC | Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0
                    || !isSmallInteger(Type.getReturnType(descriptor).getDescriptor())) {
                return null;
            }
            MethodNode method = new MethodNode(Opcodes.ASM9, access, name, descriptor, signature, exceptions);
            methods.add(method);
            return method;
        }
    }

    private static Set<String> cachesIn(Candidates type, MethodNode method) {
        String owner = type.owner;
        Set<String> fields = type.fields;
        Map<String, Integer> reads = new HashMap<>();
        Set<String> written = new HashSet<>();
        for (AbstractInsnNode insn : method.instructions) {
            if (insn instanceof FieldInsnNode access && owner.equals(access.owner) && fields.contains(access.name)) {
                if (access.getOpcode() == Opcodes.GETFIELD) {
                    reads.merge(access.name, 1, Integer::sum);
                } else if (access.getOpcode() == Opcodes.PUTFIELD) {
                    written.add(access.name);
                }
            }
        }
        Set<String> readAndWritten = new HashSet<>(reads.keySet());
        readAndWritten.retainAll(written);
        if (readAndWritten.isEmpty()) {
            return Set.of();
        }
        Set<String> caches = new HashSet<>(readAndWritten);
        caches.removeIf(field -> !Integer.valueOf(1).equals(reads.get(field)));
        // One field per method: with two, the value returned says nothing about which was cached.
        if (caches.size() != 1 || readAndWritten.size() != 1) {
            return Set.of();
        }
        String field = caches.iterator().next();
        return isCache(type, field, method) ? Set.of(field) : Set.of();
    }

    private static boolean isCache(Candidates type, String field, MethodNode method) {
        if (!method.tryCatchBlocks.isEmpty()) {
            return false; // a handler's paths are not followed below
        }
        Flow flow = new Flow(type.owner, field, type.finals);
        Frame<Word>[] frames;
        try {
            frames = new Analyzer<>(flow).analyzeAndComputeMaxs(type.owner, method);
        } catch (AnalyzerException e) {
            return false; // keeps the finding
        }
        if (flow.leaked || !flow.returnedTheRead) {
            return false;
        }
        Set<AbstractInsnNode> stores = new HashSet<>();
        for (int i = 0; i < method.instructions.size(); i++) {
            if (method.instructions.get(i) instanceof FieldInsnNode access
                    && type.owner.equals(access.owner) && field.equals(access.name)) {
                if (!accessesTheCache(access, frames[i])) {
                    return false;
                }
                if (access.getOpcode() == Opcodes.PUTFIELD) {
                    stores.add(access);
                }
            }
        }
        JumpInsnNode check = soleCheckOfTheRead(method, frames);
        return check != null && storesOnlyOnAMiss(method, check, stores)
                && stores.stream().allMatch(SingleCheckCacheAnalysis::returnsWhatItStored);
    }

    /** {@return the one branch the value read decides, against a constant, or {@code null}} */
    private static @Nullable JumpInsnNode soleCheckOfTheRead(MethodNode method, Frame<Word>[] frames) {
        JumpInsnNode check = null;
        for (int i = 0; i < method.instructions.size(); i++) {
            AbstractInsnNode insn = method.instructions.get(i);
            int operands = operandsOfABranch(insn);
            Frame<Word> before = frames[i];
            if (before == null || operands == 0) {
                continue;
            }
            int top = before.getStackSize() - 1;
            boolean onTop = (before.getStack(top).sources() & READ) != 0;
            boolean below = operands == 2 && (before.getStack(top - 1).sources() & READ) != 0;
            if (!onTop && !below) {
                continue;
            }
            if (check != null || !(insn instanceof JumpInsnNode jump)
                    || (operands == 2 && (onTop || !isConstant(insn.getPrevious())))) {
                return null;
            }
            check = jump;
        }
        return check;
    }

    /** {@return how many values a branching instruction takes, 0 for any other} */
    private static int operandsOfABranch(AbstractInsnNode insn) {
        int opcode = insn.getOpcode();
        if (opcode >= Opcodes.IF_ICMPEQ && opcode <= Opcodes.IF_ACMPNE) {
            return 2;
        }
        boolean one = (opcode >= Opcodes.IFEQ && opcode <= Opcodes.IFLE)
                || opcode == Opcodes.IFNULL || opcode == Opcodes.IFNONNULL
                || opcode == Opcodes.TABLESWITCH || opcode == Opcodes.LOOKUPSWITCH;
        return one ? 1 : 0;
    }

    private static boolean isConstant(@Nullable AbstractInsnNode insn) {
        return insn != null && ((insn.getOpcode() >= Opcodes.ICONST_M1 && insn.getOpcode() <= Opcodes.ICONST_5)
                || insn.getOpcode() == Opcodes.BIPUSH || insn.getOpcode() == Opcodes.SIPUSH
                || insn.getOpcode() == Opcodes.LDC);
    }

    /** {@return whether every store is reached through one side of {@code check} only, and that side calls nothing for its effect} */
    private static boolean storesOnlyOnAMiss(MethodNode method, JumpInsnNode check, Set<AbstractInsnNode> stores) {
        if (!Collections.disjoint(reachable(method.instructions.getFirst(), check), stores)) {
            return false;
        }
        Set<AbstractInsnNode> taken = reachable(check.label, null);
        Set<AbstractInsnNode> notTaken = reachable(check.getNext(), null);
        boolean onTaken = !Collections.disjoint(taken, stores);
        boolean onNotTaken = !Collections.disjoint(notTaken, stores);
        return onTaken != onNotTaken
                && (onTaken ? taken : notTaken).stream().noneMatch(SingleCheckCacheAnalysis::isCalledForItsEffect);
    }

    /** {@return whether the instruction is a call, other than a constructor's, whose result is missing or dropped} */
    private static boolean isCalledForItsEffect(AbstractInsnNode insn) {
        if (!(insn instanceof MethodInsnNode call) || "<init>".equals(call.name)) {
            return false;
        }
        AbstractInsnNode next = insn.getNext();
        return call.desc.endsWith(")V")
                || (next != null && (next.getOpcode() == Opcodes.POP || next.getOpcode() == Opcodes.POP2));
    }

    /** {@return the instructions reached from {@code start}}, without going on past {@code barrier} */
    private static Set<AbstractInsnNode> reachable(@Nullable AbstractInsnNode start,
                                                   @Nullable AbstractInsnNode barrier) {
        Set<AbstractInsnNode> seen = new HashSet<>();
        Deque<AbstractInsnNode> work = new ArrayDeque<>();
        if (start != null) {
            work.add(start);
        }
        while (!work.isEmpty()) {
            AbstractInsnNode insn = work.remove();
            if (insn.equals(barrier) || !seen.add(insn)) {
                continue;
            }
            work.addAll(successors(insn));
        }
        return seen;
    }

    private static List<AbstractInsnNode> successors(AbstractInsnNode insn) {
        List<AbstractInsnNode> next = new ArrayList<>();
        if (insn instanceof JumpInsnNode jump) {
            next.add(jump.label);
        } else if (insn instanceof TableSwitchInsnNode table) {
            next.add(table.dflt);
            next.addAll(table.labels);
        } else if (insn instanceof LookupSwitchInsnNode lookup) {
            next.add(lookup.dflt);
            next.addAll(lookup.labels);
        }
        int opcode = insn.getOpcode();
        boolean fallsThrough = opcode != Opcodes.GOTO && opcode != Opcodes.ATHROW
                && opcode != Opcodes.TABLESWITCH && opcode != Opcodes.LOOKUPSWITCH
                && (opcode < Opcodes.IRETURN || opcode > Opcodes.RETURN);
        if (fallsThrough && insn.getNext() != null) {
            next.add(insn.getNext());
        }
        return next;
    }

    /** One point of a path from the store: the locals holding the stored value, and whether it was just loaded. */
    private record Step(AbstractInsnNode at, Set<Integer> locals, boolean loaded) { }

    /**
     * {@return whether every return after {@code store} returns the value it stored} Followed through
     * the locals the value is copied to; a value taken any other way is not known to be the stored one.
     */
    private static boolean returnsWhatItStored(AbstractInsnNode store) {
        AbstractInsnNode before = store.getPrevious();
        Set<Integer> locals = Set.of();
        boolean kept = false;
        if (before instanceof VarInsnNode local && (local.getOpcode() == Opcodes.ILOAD
                || (local.getOpcode() == Opcodes.ISTORE && local.getPrevious() != null
                        && local.getPrevious().getOpcode() == Opcodes.DUP))) {
            locals = Set.of(local.var);
        } else if (before != null && before.getOpcode() == Opcodes.DUP_X1) {
            kept = true; // return hash = compute();
        } else {
            return false;
        }
        Set<Step> seen = new HashSet<>();
        Deque<Step> work = new ArrayDeque<>();
        if (store.getNext() != null) {
            work.add(new Step(store.getNext(), locals, kept));
        }
        while (!work.isEmpty()) {
            Step step = work.remove();
            if (!seen.add(step)) {
                continue;
            }
            if (step.at.getOpcode() == Opcodes.IRETURN && !step.loaded) {
                return false;
            }
            Step after = after(step);
            for (AbstractInsnNode next : successors(step.at)) {
                work.add(new Step(next, after.locals, after.loaded));
            }
        }
        return true;
    }

    /** {@return what is known once {@code step}'s instruction has run} */
    private static Step after(Step step) {
        AbstractInsnNode insn = step.at;
        if (insn.getOpcode() < 0 || insn.getOpcode() == Opcodes.GOTO) {
            return step; // a label, or a jump that takes nothing
        }
        Set<Integer> locals = step.locals;
        boolean loaded = false;
        if (insn instanceof VarInsnNode local) {
            loaded = local.getOpcode() == Opcodes.ILOAD && locals.contains(local.var);
            if (local.getOpcode() >= Opcodes.ISTORE) {
                Set<Integer> kept = new HashSet<>(locals);
                kept.remove(local.var);
                if (local.getOpcode() == Opcodes.LSTORE || local.getOpcode() == Opcodes.DSTORE) {
                    kept.remove(local.var + 1);
                }
                if (step.loaded && local.getOpcode() == Opcodes.ISTORE) {
                    kept.add(local.var);
                }
                locals = kept;
            }
        } else if (insn instanceof IincInsnNode increment && locals.contains(increment.var)) {
            Set<Integer> kept = new HashSet<>(locals);
            kept.remove(increment.var);
            locals = kept;
        }
        return new Step(insn, locals, loaded);
    }

    /** {@return whether the access is on {@code this} and, for a store, puts a computed value there} */
    private static boolean accessesTheCache(FieldInsnNode access, @Nullable Frame<Word> before) {
        if (before == null) {
            return false; // dead code, nothing known
        }
        int top = before.getStackSize() - 1;
        if (access.getOpcode() == Opcodes.GETFIELD) {
            return before.getStack(top).sources() == THIS;
        }
        int stored = before.getStack(top).sources();
        return before.getStack(top - 1).sources() == THIS
                && (stored & COMPUTED) != 0 && (stored & (READ | THIS)) == 0;
    }

    /** A value's type as ASM's basic analysis sees it, and what it was built from. */
    private record Word(BasicValue type, int sources) implements Value {
        @Override
        public int getSize() {
            return type.getSize();
        }
    }

    /** Follows {@code this}, the field's value and computed values through one method. */
    private static final class Flow extends Interpreter<Word> {

        private final BasicInterpreter basic = new BasicInterpreter();
        private final String owner;
        private final String field;
        private final Set<String> finals;
        /** Whether {@code this} or the value read went anywhere but the field and the return. */
        boolean leaked;
        /** Whether some return hands back the value read. */
        boolean returnedTheRead;

        Flow(String owner, String field, Set<String> finals) {
            super(Opcodes.ASM9);
            this.owner = owner;
            this.field = field;
            this.finals = finals;
        }

        @Override
        public @Nullable Word newValue(@Nullable Type type) {
            BasicValue value = basic.newValue(type);
            return value == null ? null : new Word(value, 0);
        }

        @Override
        public @Nullable Word newParameterValue(boolean isInstanceMethod, int local, Type type) {
            Word value = newValue(type);
            return value != null && isInstanceMethod && local == 0 ? new Word(value.type(), THIS) : value;
        }

        @Override
        public Word newOperation(AbstractInsnNode insn) throws AnalyzerException {
            return new Word(basic.newOperation(insn), 0);
        }

        @Override
        public Word copyOperation(AbstractInsnNode insn, Word value) throws AnalyzerException {
            return new Word(basic.copyOperation(insn, value.type()), value.sources());
        }

        @Override
        public @Nullable Word unaryOperation(AbstractInsnNode insn, Word value) throws AnalyzerException {
            BasicValue result = basic.unaryOperation(insn, value.type());
            if (insn.getOpcode() == Opcodes.PUTSTATIC) {
                noteKeptElsewhere(value);
            } else if (insn.getOpcode() == Opcodes.ATHROW) {
                noteLeak(value);
            }
            if (result == null) {
                return null;
            }
            if (insn instanceof FieldInsnNode access) {
                boolean settled = value.sources() == THIS && owner.equals(access.owner) && finals.contains(access.name);
                return new Word(result, isTheField(access) ? READ : settled ? COMPUTED : 0);
            }
            return new Word(result, value.sources());
        }

        @Override
        public @Nullable Word binaryOperation(AbstractInsnNode insn, Word value1, Word value2)
                throws AnalyzerException {
            if (insn instanceof FieldInsnNode access && !isTheField(access)) {
                noteKeptElsewhere(value2);
            }
            BasicValue result = basic.binaryOperation(insn, value1.type(), value2.type());
            if (result == null) {
                return null;
            }
            int opcode = insn.getOpcode();
            int element = opcode >= Opcodes.IALOAD && opcode <= Opcodes.SALOAD ? COMPUTED : 0;
            return new Word(result, value1.sources() | value2.sources() | element);
        }

        @Override
        public @Nullable Word ternaryOperation(AbstractInsnNode insn, Word array, Word index, Word value)
                throws AnalyzerException {
            noteLeak(value);
            basic.ternaryOperation(insn, array.type(), index.type(), value.type());
            return null;
        }

        @Override
        public @Nullable Word naryOperation(AbstractInsnNode insn, List<? extends Word> values)
                throws AnalyzerException {
            List<BasicValue> types = new ArrayList<>(values.size());
            for (Word value : values) {
                noteLeak(value);
                types.add(value.type());
            }
            BasicValue result = basic.naryOperation(insn, types);
            return result == null ? null : new Word(result, COMPUTED);
        }

        @Override
        public void returnOperation(AbstractInsnNode insn, Word value, Word expected)
                throws AnalyzerException {
            basic.returnOperation(insn, value.type(), expected.type());
            returnedTheRead |= (value.sources() & READ) != 0;
        }

        @Override
        public Word merge(Word value1, Word value2) {
            int sources = value1.sources() | value2.sources();
            if (((value1.sources() ^ value2.sources()) & THIS) != 0) {
                sources |= NOT_ONLY_THIS;
            }
            BasicValue type = basic.merge(value1.type(), value2.type());
            // The same instance when nothing changed, which is how the analyzer knows to stop.
            return sources == value1.sources() && type.equals(value1.type())
                    ? value1 : new Word(type, sources);
        }

        private boolean isTheField(FieldInsnNode access) {
            return owner.equals(access.owner) && field.equals(access.name);
        }

        /** A computed value put in another field is a result kept there, by each racing thread in turn. */
        private void noteKeptElsewhere(Word value) {
            noteLeak(value);
            leaked |= (value.sources() & COMPUTED) != 0;
        }

        private void noteLeak(Word value) {
            leaked |= (value.sources() & (THIS | READ)) != 0;
        }
    }
}
