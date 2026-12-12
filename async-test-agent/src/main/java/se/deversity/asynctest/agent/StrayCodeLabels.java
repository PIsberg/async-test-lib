package se.deversity.asynctest.agent;

import net.bytebuddy.jar.asm.AnnotationVisitor;
import net.bytebuddy.jar.asm.ClassVisitor;
import net.bytebuddy.jar.asm.Label;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import net.bytebuddy.jar.asm.TypePath;
import net.bytebuddy.utility.AsmClassReader;
import org.jspecify.annotations.Nullable;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Drops a local variable type annotation whose range starts or ends at a label the method never
 * placed, as Byte Buddy reads the class, before any weaver sees it (#2024).
 *
 * <p>javac attached two {@code @Nullable} annotations of a lambda to Calcite 1.42.0's
 * {@code SqlFunctions.<clinit>}, ranges 8 to 63 and 54 to 63, where 54 and 63 are each inside a
 * {@code putstatic}. ASM reads such a range and makes a label for each end, but places labels only
 * at instruction boundaries, so a writer gets a label it never saw placed and writes its offset as
 * 0: the length {@code 0 - start} wraps to {@code 65536 - start}. A weaver that buffers the class
 * failed to read its own buffer back ("Index 65536 out of bounds") and left the class unwoven, and
 * every other mode handed on a class no ASM reader after it could read. No reflection API returns a
 * local variable's type annotations, so dropping a malformed one changes nothing at run time. A
 * LocalVariableTable entry in the same state needs no filter: HotSpot refuses the class.
 */
final class StrayCodeLabels extends ClassVisitor {

    private StrayCodeLabels(ClassVisitor next) {
        super(Opcodes.ASM9, next);
    }

    /**
     * {@return a factory making the readers of {@code factory}, whose classes reach a visitor without
     * their stray ranges}
     *
     * @param factory the factory Byte Buddy would use
     */
    static AsmClassReader.Factory reading(AsmClassReader.Factory factory) {
        return new Reading(factory);
    }

    @Override
    public @Nullable MethodVisitor visitMethod(int access, String name, String descriptor,
                                               @Nullable String signature,
                                               String @Nullable [] exceptions) {
        MethodVisitor next = super.visitMethod(access, name, descriptor, signature, exceptions);
        return next == null ? null : new PlacedLabels(next);
    }

    /** Remembers the labels the code placed; the annotations come after the code, so every one is known. */
    private static final class PlacedLabels extends MethodVisitor {
        private final Set<Label> placed = new HashSet<>();

        PlacedLabels(MethodVisitor next) {
            super(Opcodes.ASM9, next);
        }

        @Override
        public void visitLabel(Label label) {
            placed.add(label);
            super.visitLabel(label);
        }

        @Override
        public @Nullable AnnotationVisitor visitLocalVariableAnnotation(int typeRef,
                                                                        @Nullable TypePath typePath,
                                                                        Label[] start, Label[] end,
                                                                        int[] index, String descriptor,
                                                                        boolean visible) {
            for (int i = 0; i < start.length; i++) {
                if (!placed.contains(start[i]) || !placed.contains(end[i])) {
                    return null;
                }
            }
            return super.visitLocalVariableAnnotation(typeRef, typePath, start, end, index, descriptor, visible);
        }
    }

    private record Reading(AsmClassReader.Factory factory) implements AsmClassReader.Factory {

        @Override
        public AsmClassReader make(byte[] binaryRepresentation) {
            return new Dropping(factory.make(withoutStrayRanges(binaryRepresentation)));
        }

        @Override
        public AsmClassReader make(byte[] binaryRepresentation, boolean experimental) {
            return new Dropping(factory.make(withoutStrayRanges(binaryRepresentation), experimental));
        }
    }

    /**
     * {@return {@code classFile} without the local variable type annotations whose range runs past
     * the end of their method's code, or {@code classFile} itself when it has none} (#2120)
     *
     * <p>A class another ASM-based agent already rewrote, JaCoCo's {@code Instrumenter} among them,
     * carries a stray range already wrapped: the end it never placed went out as offset 0, so
     * {@code start + length} is 65536. ASM's {@code ClassReader} fails on that while reading the
     * annotation, before any visitor can drop it, so it is cut out of the bytes here. Only a class
     * whose constant pool names a type annotation attribute is walked further than its constant pool;
     * a class file this cannot read is handed on as it is, for the reader to judge.
     *
     * @param classFile the class as the JVM or the previous agent handed it over
     */
    static byte[] withoutStrayRanges(byte[] classFile) {
        try {
            byte[] repaired = new ClassFileRepair(classFile).repair();
            return repaired == null ? classFile : repaired;
        } catch (RuntimeException unreadable) { // NOPMD AvoidCatchingGenericException - ASM judges a class this cannot walk
            return classFile;
        }
    }

    /**
     * Walks a class file far enough to copy it with each local variable type annotation of a method's
     * code dropped when its range runs past the code (#2120). Everything else is copied byte for byte.
     */
    private static final class ClassFileRepair {
        private static final int LOCAL_VARIABLE = 0x40;
        private static final int RESOURCE_VARIABLE = 0x41;

        private final byte[] in;
        private final java.io.ByteArrayOutputStream out;
        private int code = -1;
        private int visibleTypeAnnotations = -1;
        private int invisibleTypeAnnotations = -1;
        private boolean changed;

        ClassFileRepair(byte[] in) {
            this.in = in;
            this.out = new java.io.ByteArrayOutputStream(in.length);
        }

        private int u1(int at) {
            return in[at] & 0xFF;
        }

        private int u2(int at) {
            return (in[at] & 0xFF) << 8 | in[at + 1] & 0xFF;
        }

        private int u4(int at) {
            return (in[at] & 0xFF) << 24 | (in[at + 1] & 0xFF) << 16 | (in[at + 2] & 0xFF) << 8 | in[at + 3] & 0xFF;
        }

        /** {@return the repaired class, or null when nothing needed dropping} */
        byte @Nullable [] repair() {
            if (u4(0) != 0xCAFEBABE) {
                return null;
            }
            int at = constantPool(10, u2(8));
            if (visibleTypeAnnotations < 0 && invisibleTypeAnnotations < 0 || code < 0) {
                return null; // no type annotation anywhere: the common case, one constant pool walk
            }
            at += 6; // access, this, super
            at += 2 + 2 * u2(at); // interfaces
            at = skipMembers(at); // fields hold no code
            out.write(in, 0, at);
            int methods = u2(at);
            at += 2;
            out.write(in, at - 2, 2);
            for (int m = 0; m < methods; m++) {
                out.write(in, at, 6); // access, name, descriptor
                at += 6;
                int attributes = u2(at);
                out.write(in, at, 2);
                at += 2;
                for (int a = 0; a < attributes; a++) {
                    int length = u4(at + 2);
                    if (u2(at) == code) {
                        writeCode(at, length);
                    } else {
                        out.write(in, at, 6 + length);
                    }
                    at += 6 + length;
                }
            }
            out.write(in, at, in.length - at); // the class's own attributes
            return changed ? out.toByteArray() : null;
        }

        /** {@return where the entry after the constant pool starts}, noting the attribute names this repair needs */
        private int constantPool(int at, int count) {
            int i = 1;
            while (i < count) {
                int tag = u1(at);
                int index = i;
                i += tag == 5 || tag == 6 ? 2 : 1; // a long or a double takes two entries
                switch (tag) {
                    case 1 -> {
                        int length = u2(at + 1);
                        if (isUtf8(at + 3, length, "Code")) {
                            code = index;
                        } else if (isUtf8(at + 3, length, "RuntimeVisibleTypeAnnotations")) {
                            visibleTypeAnnotations = index;
                        } else if (isUtf8(at + 3, length, "RuntimeInvisibleTypeAnnotations")) {
                            invisibleTypeAnnotations = index;
                        }
                        at += 3 + length;
                    }
                    case 3, 4, 9, 10, 11, 12, 17, 18 -> at += 5;
                    case 5, 6 -> at += 9;
                    case 7, 8, 16, 19, 20 -> at += 3;
                    case 15 -> at += 4;
                    default -> throw new IllegalArgumentException("constant pool tag " + tag);
                }
            }
            return at;
        }

        private boolean isUtf8(int at, int length, String ascii) {
            if (length != ascii.length()) {
                return false;
            }
            for (int i = 0; i < length; i++) {
                if (in[at + i] != ascii.charAt(i)) {
                    return false;
                }
            }
            return true;
        }

        /** {@return where the members starting at {@code at}, with their count, end} */
        private int skipMembers(int at) {
            int members = u2(at);
            at += 2;
            for (int m = 0; m < members; m++) {
                at += 6;
                int attributes = u2(at);
                at += 2;
                for (int a = 0; a < attributes; a++) {
                    at += 6 + u4(at + 2);
                }
            }
            return at;
        }

        /** Writes the Code attribute at {@code at}, its type annotation attributes repaired. */
        private void writeCode(int at, int length) {
            int body = at + 6;
            int codeLength = u4(body + 4);
            int afterCode = body + 8 + codeLength;
            int afterExceptions = afterCode + 2 + 8 * u2(afterCode);
            java.io.ByteArrayOutputStream rewritten = new java.io.ByteArrayOutputStream(length);
            rewritten.write(in, body, afterExceptions - body);
            int attributes = u2(afterExceptions);
            rewritten.write(in, afterExceptions, 2);
            int next = afterExceptions + 2;
            for (int a = 0; a < attributes; a++) {
                int name = u2(next);
                int attributeLength = u4(next + 2);
                if (name == visibleTypeAnnotations || name == invisibleTypeAnnotations) {
                    byte[] annotations = typeAnnotations(next + 6, attributeLength, codeLength);
                    rewritten.write(in, next, 2);
                    writeU4(rewritten, annotations.length);
                    rewritten.writeBytes(annotations);
                } else {
                    rewritten.write(in, next, 6 + attributeLength);
                }
                next += 6 + attributeLength;
            }
            out.write(in, at, 2);
            writeU4(out, rewritten.size());
            rewritten.writeTo(out);
        }

        /** {@return the type annotations at {@code at}, without a local variable one whose range runs past the code} */
        private byte[] typeAnnotations(int at, int length, int codeLength) {
            int count = u2(at);
            java.io.ByteArrayOutputStream kept = new java.io.ByteArrayOutputStream(length);
            int keptCount = 0;
            int next = at + 2;
            for (int i = 0; i < count; i++) {
                int start = next;
                int target = u1(next);
                boolean stray = false;
                next++;
                if (target == LOCAL_VARIABLE || target == RESOURCE_VARIABLE) {
                    int ranges = u2(next);
                    next += 2;
                    for (int r = 0; r < ranges; r++) {
                        int from = u2(next);
                        int to = from + u2(next + 2);
                        stray |= from > codeLength || to > codeLength;
                        next += 6;
                    }
                } else {
                    next += targetInfoLength(target);
                }
                next += 1 + 2 * u1(next); // type_path
                next = skipAnnotation(next);
                if (stray) {
                    changed = true;
                } else {
                    kept.write(in, start, next - start);
                    keptCount++;
                }
            }
            if (next != at + length) {
                throw new IllegalArgumentException("type annotations end at " + next + ", not " + (at + length));
            }
            java.io.ByteArrayOutputStream annotations = new java.io.ByteArrayOutputStream(kept.size() + 2);
            annotations.write(keptCount >>> 8);
            annotations.write(keptCount);
            kept.writeTo(annotations);
            return annotations.toByteArray();
        }

        /** {@return the length of a target_info other than a local variable's, by its target_type} */
        private static int targetInfoLength(int target) {
            return switch (target) {
                case 0x00, 0x01, 0x16 -> 1;
                case 0x10, 0x11, 0x12, 0x17, 0x42, 0x43, 0x44, 0x45, 0x46 -> 2;
                case 0x13, 0x14, 0x15 -> 0;
                case 0x47, 0x48, 0x49, 0x4A, 0x4B -> 3;
                default -> throw new IllegalArgumentException("target_type " + target);
            };
        }

        /** {@return where the annotation starting at {@code at} ends} */
        private int skipAnnotation(int at) {
            int pairs = u2(at + 2);
            int next = at + 4;
            for (int p = 0; p < pairs; p++) {
                next = skipElementValue(next + 2);
            }
            return next;
        }

        private int skipElementValue(int at) {
            int tag = u1(at);
            return switch (tag) {
                case 'B', 'C', 'D', 'F', 'I', 'J', 'S', 'Z', 's', 'c' -> at + 3;
                case 'e' -> at + 5;
                case '@' -> skipAnnotation(at + 1);
                case '[' -> {
                    int values = u2(at + 1);
                    int next = at + 3;
                    for (int v = 0; v < values; v++) {
                        next = skipElementValue(next);
                    }
                    yield next;
                }
                default -> throw new IllegalArgumentException("element_value tag " + tag);
            };
        }

        private static void writeU4(java.io.ByteArrayOutputStream to, int value) {
            to.write(value >>> 24);
            to.write(value >>> 16);
            to.write(value >>> 8);
            to.write(value);
        }
    }

    /** A reader handing each visitor the class through {@link StrayCodeLabels}. */
    private record Dropping(AsmClassReader reader) implements AsmClassReader {

        @Override
        public <T> @Nullable T unwrap(Class<T> type) {
            return reader.unwrap(type);
        }

        @Override
        public int getModifiers() {
            return reader.getModifiers();
        }

        @Override
        public String getInternalName() {
            return reader.getInternalName();
        }

        @Override
        public @Nullable String getSuperClassInternalName() {
            return reader.getSuperClassInternalName();
        }

        @Override
        public List<String> getInterfaceInternalNames() {
            return reader.getInterfaceInternalNames();
        }

        @Override
        public void accept(ClassVisitor classVisitor, int flags) {
            reader.accept(new StrayCodeLabels(classVisitor), flags);
        }
    }
}
