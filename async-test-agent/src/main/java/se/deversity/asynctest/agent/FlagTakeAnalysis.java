package se.deversity.asynctest.agent;

import org.jspecify.annotations.Nullable;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.LimitExceededException;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.InsnList;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TryCatchBlockNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.AnalyzerException;
import org.objectweb.asm.tree.analysis.BasicInterpreter;
import org.objectweb.asm.tree.analysis.BasicValue;
import org.objectweb.asm.tree.analysis.Frame;
import org.objectweb.asm.tree.analysis.Interpreter;
import org.objectweb.asm.tree.analysis.Value;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Finds the stores that take a boolean flag: {@code busy = true} where the method has just found
 * {@code busy} to be {@code false} (#2270).
 *
 * <p>A data-flow pass over each method that stores a boolean instance field. At every instruction it knows
 * what the branches taken to get there say about a flag of an object, so a look whose answer changes nothing
 * says nothing. An object is known by where its reference came from: an argument, the instruction that made or
 * fetched it, or a field or array element loaded from such an object. What was found is forgotten
 * <ul>
 *   <li>at anything that may let another thread change the flag under the lock, or take the lock only then: a
 *       {@code synchronized} block, a wait, a lock's own methods, any call outside {@code java.*} and one that
 *       is given a callback;</li>
 *   <li>at a store to that field, whichever object it is in;</li>
 *   <li>where two paths meet that do not agree, the way back to the start of a loop and the ways into a
 *       {@code catch} included.</li>
 * </ul>
 *
 * <p>A store of a constant to an object made in the same method, with none of that since, takes the flag too
 * when the class has a store of the same value that takes the same field: a pool that lends what it has just
 * added. The woven code then compares it with what the constructor left there, because a store that changes
 * nothing, {@code item.inUse = false}, lends nothing.
 *
 * <p>A {@code Thread} field is such a flag as well (#2273): {@code owner = Thread.currentThread()} takes it where
 * the method has just found {@code owner} to be {@code null} or the current thread, which are both ways to find
 * that no other thread has it.
 *
 * <p>A method that cannot be analysed has no such store, which can report an access and never hide one.
 */
final class FlagTakeAnalysis {

    private static final String THREAD = "Ljava/lang/Thread;";

    private static final Pattern CALLBACK =
            Pattern.compile("Ljava/(util/function/|lang/Runnable;|util/concurrent/Callable;|util/Comparator;).*\\)");

    private FlagTakeAnalysis() { }

    /**
     * The stores of one method that take a flag, each by its place among the method's {@code PUTFIELD}s of a
     * boolean or a {@code Thread}.
     *
     * @param looked those that store the opposite of what the method found, or the current thread where it found
     *               that no other has the object
     * @param ofNew  those to an object the method made, which take the flag if they change it
     */
    record Takes(BitSet looked, BitSet ofNew) {
        Takes() {
            this(new BitSet(), new BitSet());
        }
    }

    /** One store: the field and value it takes when {@code looked} or when {@code isNew}. */
    private record Store(String method, int ordinal, String field, int value, boolean looked, boolean isNew) { }

    /**
     * {@return by method name and descriptor, the stores that take a flag}
     *
     * @param classBytes the class file's bytes, as they are about to be woven
     */
    static Map<String, Takes> takesByMethod(byte[] classBytes) {
        if (!storesAFlag(classBytes)) {
            return Map.of();
        }
        ClassNode type = new ClassNode();
        new ClassReader(classBytes).accept(type, ClassReader.SKIP_DEBUG);
        List<Store> stores = new ArrayList<>();
        for (MethodNode method : type.methods) {
            if (mayLookAndStore(method)) {
                analyze(type.name, method, stores);
            }
        }
        Set<String> taken = new HashSet<>();
        for (Store store : stores) {
            if (store.looked()) {
                taken.add(store.field() + store.value());
            }
        }
        if (taken.isEmpty()) {
            return Map.of(); // a new object's flag counts only beside a take, so the rest need no analysis
        }
        for (MethodNode method : type.methods) {
            if (!mayLookAndStore(method) && mayStoreToANewObject(method)) {
                analyze(type.name, method, stores);
            }
        }
        Map<String, Takes> takes = new HashMap<>();
        for (Store store : stores) {
            Takes found = takes.computeIfAbsent(store.method(), name -> new Takes());
            if (store.looked()) {
                found.looked.set(store.ordinal());
            } else if (store.isNew() && taken.contains(store.field() + store.value())) {
                found.ofNew.set(store.ordinal());
            }
        }
        takes.values().removeIf(found -> found.looked.isEmpty() && found.ofNew.isEmpty());
        return takes;
    }

    /** {@return whether the instruction stores a flag, a boolean or a Thread instance field: what the ordinals count} */
    static boolean isFlagStore(int opcode, String descriptor) {
        return opcode == Opcodes.PUTFIELD && isFlag(descriptor);
    }

    private static boolean isFlag(String descriptor) {
        return "Z".equals(descriptor) || THREAD.equals(descriptor);
    }

    private static boolean storesAFlag(byte[] classBytes) {
        boolean[] found = new boolean[1];
        new ClassReader(classBytes).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public @Nullable MethodVisitor visitMethod(int access, String name, String descriptor,
                                                       @Nullable String signature, String @Nullable [] exceptions) {
                return found[0] ? null : new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitFieldInsn(int opcode, String owner, String field, String type) {
                        found[0] |= isFlagStore(opcode, type);
                    }
                };
            }
        }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return found[0];
    }

    /** {@return whether the method loads a flag, branches, and stores what may take it to a field so named} */
    private static boolean mayLookAndStore(MethodNode method) {
        Set<String> loaded = new HashSet<>();
        boolean branches = false;
        for (AbstractInsnNode insn : method.instructions) {
            if (insn instanceof FieldInsnNode field && field.getOpcode() == Opcodes.GETFIELD
                    && isFlag(field.desc)) {
                loaded.add(field.name);
            }
            branches |= switch (insn.getOpcode()) {
                case Opcodes.IFEQ, Opcodes.IFNE, Opcodes.IFNULL, Opcodes.IFNONNULL,
                     Opcodes.IF_ACMPEQ, Opcodes.IF_ACMPNE -> true;
                default -> false;
            };
        }
        return branches && !loaded.isEmpty() && storesAConstantTo(loaded, method);
    }

    private static boolean mayStoreToANewObject(MethodNode method) {
        for (AbstractInsnNode insn : method.instructions) {
            if (insn.getOpcode() == Opcodes.NEW) {
                return storesAConstantTo(null, method);
            }
        }
        return false;
    }

    private static boolean storesAConstantTo(@Nullable Set<String> names, MethodNode method) {
        for (AbstractInsnNode insn : method.instructions) {
            if (!(insn instanceof FieldInsnNode field) || !isFlagStore(field.getOpcode(), field.desc)
                    || (names != null && !names.contains(field.name)) || insn.getPrevious() == null) {
                continue;
            }
            int before = insn.getPrevious().getOpcode();
            if (THREAD.equals(field.desc) ? names != null && before != Opcodes.ACONST_NULL
                    : before == Opcodes.ICONST_0 || before == Opcodes.ICONST_1) {
                return true;
            }
        }
        return false;
    }

    private static void analyze(String owner, MethodNode method, List<Store> stores) {
        Frame<Known>[] frames;
        try {
            Symbols symbols = new Symbols(method.instructions);
            frames = new FlagAnalyzer(symbols).analyzeAndComputeMaxs(owner, method);
        } catch (AnalyzerException | LimitExceededException unanalysable) {
            return; // this method only: the others keep theirs
        }
        int ordinal = 0;
        for (int i = 0; i < method.instructions.size(); i++) {
            if (method.instructions.get(i) instanceof FieldInsnNode put && isFlagStore(put.getOpcode(), put.desc)) {
                if (frames[i] instanceof FlagFrame before) { // null for code nothing reaches
                    Known value = before.getStack(before.getStackSize() - 1);
                    Known target = before.getStack(before.getStackSize() - 2);
                    boolean isOwner = THREAD.equals(put.desc);
                    if (isOwner ? value.constant == 1 : value.constant >= 0) {
                        Integer found = before.found.get(keyOf(target, put));
                        stores.add(new Store(method.name + method.desc, ordinal, put.owner + '.' + put.name,
                                value.constant, found != null && found != value.constant,
                                !isOwner && before.made.contains(target.source)));
                    }
                }
                ordinal++;
            }
        }
    }

    private static String keyOf(Known object, FieldInsnNode field) {
        return object.source + '#' + field.name;
    }

    /** {@return whether after this call a flag may have changed, or a lock be held that was not} */
    private static boolean forgets(MethodInsnNode call) {
        if (!call.owner.startsWith("java/") || call.owner.startsWith("java/util/concurrent/locks/")
                || call.owner.startsWith("java/util/function/") || "java/lang/Runnable".equals(call.owner)
                || "java/util/concurrent/Callable".equals(call.owner)) {
            return true;
        }
        if (CALLBACK.matcher(call.desc).find() || call.owner.startsWith("java/util/stream/")
                || "run".equals(call.name) || call.name.startsWith("complete")) {
            return true; // runs code of the user's, given to it now or before
        }
        return call.name.startsWith("wait") || call.name.startsWith("await") || call.name.startsWith("acquire")
                || call.name.startsWith("tryAcquire") || "join".equals(call.name)
                || ("get".equals(call.name) && call.owner.contains("Future"));
    }

    /**
     * A value: its type, where it came from, its value when it is a small constant, and for a flag just loaded
     * which one. For a thread the constant is 0 for {@code null} and 1 for the current one.
     */
    private record Known(BasicValue type, String source, int constant, @Nullable String flag, int loadedAt)
            implements Value {

        Known(BasicValue type, String source) {
            this(type, source, -1, null, -1);
        }

        @Override
        public int getSize() {
            return type.getSize();
        }

        boolean isUninitialized() {
            return BasicValue.UNINITIALIZED_VALUE.equals(type);
        }
    }

    /** Names each value by the instruction it came from; types come from {@link BasicInterpreter}. */
    private static final class Symbols extends Interpreter<Known> {
        private static final Known UNKNOWN = new Known(BasicValue.UNINITIALIZED_VALUE, "?");

        private final BasicInterpreter types = new BasicInterpreter();
        private final InsnList code;
        /** The frame whose instruction is being executed: it knows when loads of a field were last the same. */
        private @Nullable FlagFrame at;

        Symbols(InsnList code) {
            super(Opcodes.ASM9);
            this.code = code;
        }

        private String here(AbstractInsnNode insn) {
            return "@" + code.indexOf(insn) + ';';
        }

        private String since(FieldInsnNode loaded) {
            return at == null ? "" : loaded.desc.length() == 1 ? at.numbersSince : at.since;
        }

        private @Nullable Known known(@Nullable BasicValue type, AbstractInsnNode insn) {
            return type == null ? null : new Known(type, here(insn));
        }

        @Override
        public @Nullable Known newValue(@Nullable Type type) {
            if (type == null) {
                return UNKNOWN;
            }
            BasicValue value = types.newValue(type);
            return value == null ? null : new Known(value, "?");
        }

        @Override
        public Known newParameterValue(boolean isInstanceMethod, int local, Type type) {
            return new Known(types.newValue(type), "arg" + local + ';');
        }

        @Override
        public Known newExceptionValue(TryCatchBlockNode block, Frame<Known> handler, Type type) {
            return new Known(types.newValue(type), here(block.handler));
        }

        @Override
        public Known newOperation(AbstractInsnNode insn) throws AnalyzerException {
            BasicValue type = types.newOperation(insn);
            int opcode = insn.getOpcode();
            if (opcode == Opcodes.ICONST_0 || opcode == Opcodes.ICONST_1) {
                return new Known(type, "const" + opcode + ';', opcode - Opcodes.ICONST_0, null, -1);
            }
            if (opcode == Opcodes.ACONST_NULL) {
                return new Known(type, "null;", 0, null, -1);
            }
            if (insn instanceof FieldInsnNode field) {
                return new Known(type, field.owner + '.' + field.name + since(field) + ';');
            }
            return new Known(type, here(insn));
        }

        @Override
        public Known copyOperation(AbstractInsnNode insn, Known value) {
            return value;
        }

        @Override
        public @Nullable Known unaryOperation(AbstractInsnNode insn, Known value) throws AnalyzerException {
            BasicValue type = types.unaryOperation(insn, value.type);
            if (type == null) {
                return null;
            }
            if (insn.getOpcode() == Opcodes.CHECKCAST) {
                return new Known(type, value.source);
            }
            if (insn instanceof FieldInsnNode field && field.getOpcode() == Opcodes.GETFIELD) {
                if (isFlag(field.desc)) {
                    return new Known(type, here(insn), -1, keyOf(value, field), code.indexOf(insn));
                }
                return new Known(type, value.source + '.' + field.name + since(field) + ';');
            }
            return new Known(type, here(insn));
        }

        @Override
        public @Nullable Known binaryOperation(AbstractInsnNode insn, Known first, Known second)
                throws AnalyzerException {
            BasicValue type = types.binaryOperation(insn, first.type, second.type);
            if (insn.getOpcode() == Opcodes.AALOAD) {
                return new Known(type, first.source + '[' + second.source + (at == null ? "" : at.since) + ';');
            }
            return known(type, insn);
        }

        @Override
        public @Nullable Known ternaryOperation(AbstractInsnNode insn, Known first, Known second, Known third) {
            return null;
        }

        @Override
        public @Nullable Known naryOperation(AbstractInsnNode insn, List<? extends Known> values)
                throws AnalyzerException {
            BasicValue type = types.naryOperation(insn, null);
            if (type != null && insn instanceof MethodInsnNode call && "java/lang/Thread".equals(call.owner)
                    && "currentThread".equals(call.name)) {
                return new Known(type, "current;", 1, null, -1);
            }
            return known(type, insn);
        }

        @Override
        public void returnOperation(AbstractInsnNode insn, Known value, Known expected) {
            // what a method returns takes no flag
        }

        @Override
        public Known merge(Known first, Known second) {
            throw new IllegalStateException("FlagFrame merges");
        }
    }

    private static final class FlagAnalyzer extends Analyzer<Known> {
        private final Symbols symbols;
        private int frames;

        FlagAnalyzer(Symbols symbols) {
            super(symbols);
            this.symbols = symbols;
        }

        @Override
        protected Frame<Known> newFrame(int locals, int stack) {
            frames++;
            return new FlagFrame(locals, stack, frames, symbols);
        }

        @Override
        protected Frame<Known> newFrame(Frame<? extends Known> frame) {
            frames++;
            return new FlagFrame(frame, frames, symbols);
        }
    }

    /** What is known before one instruction. */
    private static final class FlagFrame extends Frame<Known> {
        /** How often a state may be replaced by one that knows more or other things. */
        private static final int MOST_REPLACED = 6;

        /**
         * Names what differs between the paths that meet here. Such a name, like one after an instruction, is
         * used again in the next round of a loop; nothing known of the last round's object goes with it, because
         * the way into the loop does not know it.
         */
        private final String meeting;
        /** The value the branches taken show each flag to have, by object and field. */
        private final Map<String, Integer> found = new HashMap<>();
        /** The loads of a flag whose answer still holds, by instruction. */
        private final Set<Integer> loads = new HashSet<>();
        /** The objects this method made and did nothing with since that could show them to another thread. */
        private final Set<String> made = new HashSet<>();
        /** Where a field or an array element may last have got another reference. */
        private String since = "";
        /** The same for a primitive field, such as the index of an array element. */
        private String numbersSince = "";
        /** The flag the branch being executed tests. */
        private @Nullable String tested;
        /** What was known of it before that branch, one frame serving both ways. */
        private @Nullable Integer foundBefore;
        private final int id;
        private final Symbols symbols;
        /** The last instruction executed on this frame and the way its branch went, else {@code null}. */
        private @Nullable String executed;
        private boolean isHandler;
        /** The way the first state came here, and once there is a second way, the last state of each. */
        private String firstWay = "";
        private @Nullable Map<String, FlagFrame> arrivals;
        private int changes;

        FlagFrame(int locals, int stack, int id, Symbols symbols) {
            super(locals, stack);
            this.symbols = symbols;
            this.id = id;
            meeting = "meet" + id + ':';
        }

        FlagFrame(Frame<? extends Known> frame, int id, Symbols symbols) {
            super(frame.getLocals(), -1); // the copying one calls init before the fields exist; the stack grows
            this.symbols = symbols;
            this.id = id;
            meeting = "meet" + id + ':';
            super.init(frame);
            copyFacts(frame);
            if (frame instanceof FlagFrame other) {
                firstWay = other.way();
            }
        }

        @Override
        public Frame<Known> init(Frame<? extends Known> frame) {
            super.init(frame);
            copyFacts(frame);
            return this;
        }

        /** {@return which edge a state on this frame arrives by} */
        private String way() {
            return isHandler ? "catch" : executed == null ? "frame" + id : executed;
        }

        private void copyFacts(Frame<? extends Known> frame) {
            if (frame instanceof FlagFrame other) {
                found.clear();
                found.putAll(other.found);
                loads.clear();
                loads.addAll(other.loads);
                made.clear();
                made.addAll(other.made);
                since = other.since;
                numbersSince = other.numbersSince;
            }
        }

        private void forgetAll(String where) {
            found.clear();
            loads.clear();
            made.clear();
            since = where;
            numbersSince = where;
        }

        /** The analyzer empties the stack of a state only to hand it to a handler. */
        @Override
        public void clearStack() {
            super.clearStack();
            isHandler = true;
        }

        @Override
        public void execute(AbstractInsnNode insn, Interpreter<Known> interpreter) throws AnalyzerException {
            String here = symbols.here(insn);
            executed = here;
            int opcode = insn.getOpcode();
            tested = null;
            if (opcode == Opcodes.IFEQ || opcode == Opcodes.IFNE) {
                Known condition = getStack(getStackSize() - 1);
                tested = loads.contains(condition.loadedAt) ? condition.flag : null;
            } else if (opcode == Opcodes.IFNULL || opcode == Opcodes.IFNONNULL) {
                tested = ownerIn(getStack(getStackSize() - 1));
            } else if (opcode == Opcodes.IF_ACMPEQ || opcode == Opcodes.IF_ACMPNE) {
                Known one = getStack(getStackSize() - 2);
                Known other = getStack(getStackSize() - 1);
                // compared with the current thread, or written as a comparison with null
                tested = other.constant >= 0 ? ownerIn(one) : one.constant >= 0 ? ownerIn(other) : null;
            }
            foundBefore = tested == null ? null : found.get(tested);
            String constructed = null;
            if (insn instanceof MethodInsnNode call) {
                if ("<init>".equals(call.name)) {
                    constructed = getStack(getStackSize() - 1 - Type.getArgumentTypes(call.desc).length).source;
                }
                if (forgets(call)) {
                    forgetAll(here);
                }
            } else if (opcode == Opcodes.MONITORENTER) {
                forgetAll(here);
            } else if (opcode == Opcodes.AASTORE || opcode == Opcodes.PUTFIELD || opcode == Opcodes.PUTSTATIC) {
                stored(insn, here);
            }
            symbols.at = this;
            super.execute(insn, interpreter);
            if (constructed != null) {
                made.add(constructed);
            }
            if (insn instanceof FieldInsnNode field && opcode == Opcodes.GETFIELD && isFlag(field.desc)) {
                loads.add(symbols.code.indexOf(insn));
            }
        }

        /** {@return the flag a thread was loaded from, while its answer holds, or {@code null}} */
        private @Nullable String ownerIn(Known thread) {
            return loads.contains(thread.loadedAt) ? thread.flag : null;
        }

        private void stored(AbstractInsnNode insn, String here) {
            if (insn instanceof FieldInsnNode owner && isFlagStore(owner.getOpcode(), owner.desc)) {
                loads.clear(); // any object may be the one stored to
                found.keySet().removeIf(key -> key.endsWith('#' + owner.name));
            }
            if (insn instanceof FieldInsnNode field && field.desc.length() == 1) {
                if (!"Z".equals(field.desc)) {
                    numbersSince = here;
                }
                return;
            }
            since = here;
        }

        @Override
        public void initJumpTarget(int opcode, @Nullable LabelNode target) {
            if (executed != null) {
                executed = executed.substring(0, executed.indexOf(';') + 1) + (target == null ? "on" : "jump");
            }
            if (tested == null) {
                return;
            }
            boolean jumps = target != null;
            switch (opcode) {
                case Opcodes.IFEQ, Opcodes.IFNULL -> found.put(tested, jumps ? 0 : 1);
                case Opcodes.IFNE, Opcodes.IFNONNULL -> found.put(tested, jumps ? 1 : 0);
                default -> {
                    // The current thread's, or nobody's: no other thread has it either way. Not the current
                    // one's says nothing that was not known, and this frame may come from the other way.
                    if (jumps == (opcode == Opcodes.IF_ACMPEQ)) {
                        found.put(tested, 0);
                    } else if (foundBefore == null) {
                        found.remove(tested);
                    } else {
                        found.put(tested, foundBefore);
                    }
                }
            }
        }

        /**
         * Takes in the state one edge brings. An edge that brought another state before replaces that one: a loop
         * is gone through again with better names, and met with the old ones each instruction in it would look
         * like a place where paths meet. What a handler's calls bring is one edge, met as it comes. After
         * {@link #MOST_REPLACED} changes a state is only met with what arrives, so that it settles.
         */
        @Override
        public boolean merge(Frame<? extends Known> frame, Interpreter<Known> interpreter) throws AnalyzerException {
            if (getStackSize() != frame.getStackSize() || !(frame instanceof FlagFrame other)) {
                throw new AnalyzerException(null, "Incompatible stack heights");
            }
            String way = other.way();
            FlagFrame arriving = other;
            FlagFrame caughtBefore = arrivals != null ? arrivals.get(way) : way.equals(firstWay) ? this : null;
            if (other.isHandler && caughtBefore != null) {
                arriving = new FlagFrame(caughtBefore, id, symbols);
                arriving.meet(other);
            }
            FlagFrame met = null;
            if (changes >= MOST_REPLACED) {
                met = new FlagFrame(this, id, symbols);
                met.meet(other);
            } else if (arrivals == null && way.equals(firstWay)) {
                met = arriving;
            } else {
                if (arrivals == null) {
                    arrivals = new LinkedHashMap<>();
                    arrivals.put(firstWay, new FlagFrame(this, id, symbols));
                }
                arrivals.put(way, new FlagFrame(arriving, id, symbols));
                for (FlagFrame arrival : arrivals.values()) {
                    if (met == null) {
                        met = new FlagFrame(arrival, id, symbols);
                    } else {
                        met.meet(arrival);
                    }
                }
            }
            if (met == null || isSameAs(met)) {
                return false;
            }
            init(met);
            changes++;
            return true;
        }

        private boolean isSameAs(FlagFrame other) {
            for (int i = 0; i < getLocals(); i++) {
                if (!getLocal(i).equals(other.getLocal(i))) {
                    return false;
                }
            }
            for (int i = 0; i < getStackSize(); i++) {
                if (!getStack(i).equals(other.getStack(i))) {
                    return false;
                }
            }
            return found.equals(other.found) && loads.equals(other.loads) && made.equals(other.made)
                    && since.equals(other.since)
                    && numbersSince.equals(other.numbersSince);
        }

        /** Keeps of this state what {@code other} agrees with. */
        private void meet(FlagFrame other) {
            for (int i = 0; i < getLocals(); i++) {
                setLocal(i, meet(getLocal(i), other.getLocal(i), i));
            }
            for (int i = 0; i < getStackSize(); i++) {
                setStack(i, meet(getStack(i), other.getStack(i), getLocals() + i));
            }
            found.entrySet().removeIf(fact -> !fact.getValue().equals(other.found.get(fact.getKey())));
            loads.retainAll(other.loads);
            made.retainAll(other.made);
            if (!since.equals(other.since)) {
                since = meeting;
            }
            if (!numbersSince.equals(other.numbersSince)) {
                numbersSince = meeting;
            }
        }

        private Known meet(Known mine, Known theirs, int slot) {
            if (mine.equals(theirs)) {
                return mine;
            }
            BasicValue type = symbols.types.merge(mine.type, theirs.type);
            if (BasicValue.UNINITIALIZED_VALUE.equals(type)) {
                return mine.isUninitialized() ? mine : Symbols.UNKNOWN;
            }
            return new Known(type, mine.source.equals(theirs.source) ? mine.source : meeting + slot + ';');
        }
    }
}
