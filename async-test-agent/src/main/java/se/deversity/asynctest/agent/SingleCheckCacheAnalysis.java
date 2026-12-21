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
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.AnalyzerException;
import org.objectweb.asm.tree.analysis.BasicInterpreter;
import org.objectweb.asm.tree.analysis.BasicValue;
import org.objectweb.asm.tree.analysis.Frame;
import org.objectweb.asm.tree.analysis.Interpreter;
import org.objectweb.asm.tree.analysis.Value;

import java.util.ArrayList;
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
 *   <li>stores only a value a call or an array element went into, and neither the field's own value
 *       nor {@code this}: a constant is a state, and a call handed {@code this} may read the
 *       field;</li>
 *   <li>returns the value it read, which a method that starts something once does not;</li>
 *   <li>hands neither the value it read nor {@code this} to anything else.</li>
 * </ul>
 *
 * <p>Everything it cannot show keeps the field's finding: a getter called on {@code this} in the
 * computation, a loop that starts from the value read, a cache of another object's field. Limited to
 * fields of 32 bits or fewer, which cannot tear; a {@code boolean} is a flag, never a cached result.
 */
final class SingleCheckCacheAnalysis {

    /** The value is {@code this}. */
    private static final int THIS = 1;
    /** Built from a field the method both reads and writes. */
    private static final int READ = 2;
    /** A call's result or an array element went into it. */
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
            Set<String> fields = cachesIn(candidates.owner, candidates.fields, method);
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

    private static Set<String> cachesIn(String owner, Set<String> fields, MethodNode method) {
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
        caches.removeIf(field -> reads.get(field) != 1);
        // One field per method: with two, the value returned says nothing about which was cached.
        if (caches.size() != 1 || readAndWritten.size() != 1) {
            return Set.of();
        }
        String field = caches.iterator().next();
        return isCache(owner, field, method) ? Set.of(field) : Set.of();
    }

    private static boolean isCache(String owner, String field, MethodNode method) {
        Flow flow = new Flow(owner, field);
        Frame<Word>[] frames;
        try {
            frames = new Analyzer<>(flow).analyzeAndComputeMaxs(owner, method);
        } catch (AnalyzerException e) {
            return false; // keeps the finding
        }
        if (flow.leaked || !flow.returnedTheRead) {
            return false;
        }
        for (int i = 0; i < method.instructions.size(); i++) {
            if (method.instructions.get(i) instanceof FieldInsnNode access
                    && owner.equals(access.owner) && field.equals(access.name)
                    && !accessesTheCache(access, frames[i])) {
                return false;
            }
        }
        return true;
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
        /** Whether {@code this} or the value read went anywhere but the field and the return. */
        boolean leaked;
        /** Whether some return hands back the value read. */
        boolean returnedTheRead;

        Flow(String owner, String field) {
            super(Opcodes.ASM9);
            this.owner = owner;
            this.field = field;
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
            if (insn.getOpcode() == Opcodes.PUTSTATIC || insn.getOpcode() == Opcodes.ATHROW) {
                noteLeak(value);
            }
            if (result == null) {
                return null;
            }
            if (insn instanceof FieldInsnNode access) {
                return new Word(result, isTheField(access) ? READ : 0);
            }
            return new Word(result, value.sources());
        }

        @Override
        public @Nullable Word binaryOperation(AbstractInsnNode insn, Word value1, Word value2)
                throws AnalyzerException {
            if (insn instanceof FieldInsnNode access && !isTheField(access)) {
                noteLeak(value2);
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

        private void noteLeak(Word value) {
            leaked |= (value.sources() & (THIS | READ)) != 0;
        }
    }
}
