package se.deversity.asynctest.agent;

import net.bytebuddy.jar.asm.ClassReader;
import net.bytebuddy.jar.asm.ClassVisitor;
import net.bytebuddy.jar.asm.ClassWriter;
import net.bytebuddy.jar.asm.Label;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import net.bytebuddy.jar.asm.Type;
import net.bytebuddy.utility.AsmClassReader;
import org.jspecify.annotations.Nullable;

import java.lang.instrument.ClassFileTransformer;
import java.lang.ref.WeakReference;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * With {@code synchronizedMethods=true}, turns each {@code synchronized} method of a class that loads into an
 * unsynchronized one whose body is a {@code synchronized} block on the same monitor (#2113).
 *
 * <p>The JVM takes the monitor of a {@code synchronized} method from its access flag, before the first instruction, so no
 * call the agent weaves can stand ahead of it. A controlled schedule then cannot keep a worker from blocking there, and
 * where several do, or where one enters again before the worker the monitor was handed to wakes, the JVM and not the seed
 * decides who goes on. A block has an instruction for its entry, and {@link FieldAccessWeaver} puts a scheduling point
 * before it.
 *
 * <p>It is a transformer of its own, ahead of Byte Buddy's, so every weaver sees blocks and none has to know. A weaver
 * could not do it: {@code disableClassFormatChanges()} holds for them all, and a modifier is part of the format. The JVM
 * refuses to change one in a loaded class, so:
 * <ul>
 *   <li>a class that was loaded before the agent came keeps its flags;
 *   <li>a class rewritten as it loaded is rewritten again whenever it is woven again, since its bytes start from the class
 *       file each time and have to match what is loaded.
 * </ul>
 *
 * <p>The shape is javac's for a {@code synchronized} block around a whole body: the monitor is let go before each return,
 * by instructions no handler covers once it is, and a handler of everything, which comes last in the table, lets go of it
 * where an exception leaves and throws that on. The one frame this adds is written here, and nothing has to be computed or
 * loaded for it: {@code this}, or nothing in a static method, and the exception. So a method is left as it is when local 0
 * does not hold {@code this} all the way through, by a store or by a frame that says so.
 *
 * @since 1.18.0
 */
final class SynchronizedMethodBlocks implements ClassFileTransformer {

    private static final AsmClassReader.Factory READERS =
            StrayCodeLabels.reading(AsmClassReader.Factory.Default.IMPLICIT);
    private static final Object[] ONE_THROWABLE = {"java/lang/Throwable"};
    private static final Object[] NOTHING = {};

    /** Which classes are woven, and so worth rewriting. */
    @FunctionalInterface
    interface Selection {

        /**
         * {@return whether the agent weaves the class}
         *
         * @param loader    the loader that defines it, never the bootstrap loader
         * @param name      its binary name
         * @param modifiers the access flags of its class file
         */
        boolean takes(ClassLoader loader, String name, int modifiers);
    }

    private final Selection selection;

    /** The loaders each class name was rewritten for, by reference: a loader may have an {@code equals} of its own. */
    private final Map<String, List<WeakReference<ClassLoader>>> rewritten = new ConcurrentHashMap<>();

    SynchronizedMethodBlocks(Selection selection) {
        this.selection = selection;
    }

    @Override
    public byte @Nullable [] transform(@Nullable ClassLoader loader, @Nullable String className,
                                       @Nullable Class<?> classBeingRedefined,
                                       @Nullable ProtectionDomain protectionDomain, byte[] classFile) {
        Optional<byte[]> blocks = Optional.empty();
        if (loader != null && className != null) {
            try {
                if (classBeingRedefined == null) {
                    blocks = atLoad(loader, className, classFile);
                } else if (wasRewritten(loader, className)) {
                    blocks = rewrite(classFile);
                }
            } catch (RuntimeException | LinkageError e) { // NOPMD AvoidCatchingGenericException - the JVM drops what a transformer throws, without a word
                System.err.println("[ASYNC-TEST-AGENT] Left the synchronized methods of " + className.replace('/', '.')
                        + " as they are, outside a controlled schedule: " + e);
            }
        }
        return blocks.orElse(null); // which is "unchanged" to the JVM, where an empty array is a broken class
    }

    private Optional<byte[]> atLoad(ClassLoader loader, String className, byte[] classFile) {
        if (!selection.takes(loader, className.replace('/', '.'), new ClassReader(classFile).getAccess())) {
            return Optional.empty();
        }
        Optional<byte[]> blocks = rewrite(classFile);
        if (blocks.isPresent()) {
            remember(loader, className);
        }
        return blocks;
    }

    private boolean wasRewritten(ClassLoader loader, String className) {
        for (WeakReference<ClassLoader> known : rewritten.getOrDefault(className, List.of())) {
            if (known.refersTo(loader)) {
                return true;
            }
        }
        return false;
    }

    private void remember(ClassLoader loader, String className) {
        List<WeakReference<ClassLoader>> loaders =
                rewritten.computeIfAbsent(className, name -> new CopyOnWriteArrayList<>());
        loaders.removeIf(known -> known.refersTo(null));
        loaders.add(new WeakReference<>(loader));
    }

    /**
     * {@return {@code classFile} with its {@code synchronized} methods as blocks, or nothing when it has none this can write
     * so}
     *
     * @param classFile the class as the JVM or an earlier agent handed it over
     */
    static Optional<byte[]> rewrite(byte[] classFile) {
        AsmClassReader reader = READERS.make(classFile);
        Candidates candidates = new Candidates();
        reader.accept(candidates, ClassReader.EXPAND_FRAMES);
        if (candidates.firstLines.isEmpty()) {
            return Optional.empty();
        }
        ClassWriter writer = FrameComputeLimits.raised(new ClassWriter(0));
        reader.accept(new Rewriting(writer, candidates), 0);
        return Optional.of(writer.toByteArray());
    }

    /** The class file version without the preview bits. */
    private static int major(int version) {
        return version & 0xFFFF;
    }

    /** Finds the methods that can be rewritten, by name and descriptor, and the line each starts at, 0 when unknown. */
    private static final class Candidates extends ClassVisitor {

        private final Map<String, Integer> firstLines = new HashMap<>();
        private String type = "";
        private int version;

        Candidates() {
            super(Opcodes.ASM9);
        }

        @Override
        public void visit(int version, int access, String name, @Nullable String signature, @Nullable String superName,
                          String @Nullable [] interfaces) {
            this.version = major(version);
            type = name;
        }

        @Override
        public @Nullable MethodVisitor visitMethod(int access, String name, String descriptor, @Nullable String signature,
                                                   String @Nullable [] exceptions) {
            boolean onClass = (access & Opcodes.ACC_STATIC) != 0;
            if ((access & Opcodes.ACC_SYNCHRONIZED) == 0 || (access & Opcodes.ACC_NATIVE) != 0
                    || (onClass && version < Opcodes.V1_5)) { // which has no constant for a class
                return null;
            }
            return new MethodVisitor(Opcodes.ASM9) {
                private boolean keepsThis = true;
                private int firstLine;

                @Override
                public void visitVarInsn(int opcode, int varIndex) {
                    if (varIndex == 0 && opcode >= Opcodes.ISTORE) {
                        keepsThis = false;
                    }
                }

                @Override
                public void visitFrame(int type, int numLocal, Object[] local, int numStack, Object[] stack) {
                    if (numLocal == 0 || !Candidates.this.type.equals(local[0])) {
                        keepsThis = false;
                    }
                }

                @Override
                public void visitLineNumber(int line, Label start) {
                    firstLine = firstLine == 0 ? line : firstLine;
                }

                @Override
                public void visitEnd() {
                    if (onClass || keepsThis) {
                        firstLines.put(name + descriptor, firstLine);
                    }
                }
            };
        }
    }

    /** Takes the flag from each candidate and puts its body in a block. */
    private static final class Rewriting extends ClassVisitor {

        private final Candidates candidates;

        Rewriting(ClassVisitor next, Candidates candidates) {
            super(Opcodes.ASM9, next);
            this.candidates = candidates;
        }

        @Override
        public MethodVisitor visitMethod(int access, String name, String descriptor, @Nullable String signature,
                                         String @Nullable [] exceptions) {
            Integer firstLine = candidates.firstLines.get(name + descriptor);
            if (firstLine == null) {
                return super.visitMethod(access, name, descriptor, signature, exceptions);
            }
            return new Block(super.visitMethod(access & ~Opcodes.ACC_SYNCHRONIZED, name, descriptor, signature, exceptions),
                    candidates.type, (access & Opcodes.ACC_STATIC) != 0, candidates.version >= Opcodes.V1_6, firstLine);
        }
    }

    /** Writes one method's body as a {@code synchronized} block. Its delegate is the writer, which places every label it is given. */
    private static final class Block extends MethodVisitor {

        private final String type;
        private final boolean onClass;
        private final boolean hasFrames;
        private final int firstLine;
        /** Where the monitor is held: from each start to the end of the same index. */
        private final List<Label> starts = new ArrayList<>();
        private final List<Label> ends = new ArrayList<>();

        Block(MethodVisitor writer, String type, boolean onClass, boolean hasFrames, int firstLine) {
            super(Opcodes.ASM9, writer);
            this.type = type;
            this.onClass = onClass;
            this.hasFrames = hasFrames;
            this.firstLine = firstLine;
        }

        private Label here() {
            Label label = new Label();
            super.visitLabel(label);
            return label;
        }

        private void monitor(int opcode) {
            if (onClass) {
                super.visitLdcInsn(Type.getObjectType(type));
            } else {
                super.visitVarInsn(Opcodes.ALOAD, 0);
            }
            super.visitInsn(opcode);
        }

        @Override
        public void visitCode() {
            super.visitCode();
            if (firstLine > 0) {
                super.visitLineNumber(firstLine, here()); // or a report would name the entry with no line
            }
            monitor(Opcodes.MONITORENTER);
            starts.add(here());
        }

        @Override
        public void visitInsn(int opcode) {
            if (opcode < Opcodes.IRETURN || opcode > Opcodes.RETURN) {
                super.visitInsn(opcode);
                return;
            }
            monitor(Opcodes.MONITOREXIT);
            ends.add(here());
            super.visitInsn(opcode);
            starts.add(here());
        }

        @Override
        public void visitMaxs(int maxStack, int maxLocals) {
            Label caught = here();
            ends.add(caught);
            if (hasFrames) {
                super.visitFrame(Opcodes.F_FULL, onClass ? 0 : 1, onClass ? NOTHING : new Object[] {type}, 1, ONE_THROWABLE);
            }
            monitor(Opcodes.MONITOREXIT);
            Label released = here();
            super.visitInsn(Opcodes.ATHROW);
            for (int i = 0; i < starts.size(); i++) {
                if (starts.get(i).getOffset() < ends.get(i).getOffset()) { // nothing follows a last return
                    super.visitTryCatchBlock(starts.get(i), ends.get(i), caught, null);
                }
            }
            super.visitTryCatchBlock(caught, released, caught, null); // as javac has it: until the monitor is let go
            super.visitMaxs(Math.max(maxStack + 1, 2), maxLocals);
        }
    }
}
