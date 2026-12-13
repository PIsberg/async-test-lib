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
 *
 * <p>A class an earlier ASM-based agent already wrote carries such a range wrapped, ending past its
 * code, and fails in the reader itself, before any visitor; {@link #withoutStrayRanges} cuts those
 * out of the bytes first (#2120).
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
     * {@return {@code classFile} without the local or resource variable type annotations whose range
     * runs past the end of their method's code, or {@code classFile} itself when it has none} (#2120)
     *
     * <p>A class another ASM-based agent already rewrote, JaCoCo's {@code Instrumenter} among them,
     * carries a stray range already wrapped: the end it never placed went out as offset 0, so
     * {@code start + length} is 65536. ASM's {@code ClassReader} fails on that while reading the
     * annotation, before any visitor can drop it, so it is cut out of the bytes here. A class whose
     * constant pool names no type annotation attribute costs one constant pool walk; one that names
     * one is walked once more, looking and copying nothing, and copied only when a range has to go.
     * A class file this cannot read is handed on as it is, for the reader to judge.
     *
     * @param classFile the class as the JVM or the previous agent handed it over
     */
    static byte[] withoutStrayRanges(byte[] classFile) {
        try {
            return new ClassFileRepair(classFile).repair();
        } catch (RuntimeException unreadable) { // NOPMD AvoidCatchingGenericException - ASM judges a class this cannot walk
            return classFile;
        }
    }

    /**
     * Walks a class file far enough to copy it with each local or resource variable type annotation
     * of a method's code dropped when its range runs past the code (#2120). A first walk only looks;
     * a class with nothing to drop is handed back as it came, with no copy made, and only one with
     * something to drop is walked again to copy it, everything but the dropped annotations byte for
     * byte. Every length is checked against the file before it is used, so a malformed class ends
     * the walk with an exception rather than an allocation of whatever size it declares.
     */
    private static final class ClassFileRepair {
        private static final int LOCAL_VARIABLE = 0x40;
        private static final int RESOURCE_VARIABLE = 0x41;
        private static final byte[] NONE = new byte[0];

        private final byte[] in;
        /** The constant pool indices naming {@code Code} and the two type annotation attributes; two each, for a pool that repeats one. */
        private final int[] code = {-1, -1};
        private final int[] typeAnnotations = {-1, -1, -1, -1};
        /** Where the copy goes, or {@code null} while the first walk only looks. */
        private java.io.@Nullable ByteArrayOutputStream out;
        private boolean changed;

        ClassFileRepair(byte[] in) {
            this.in = in;
        }

        private int u1(int at) {
            return in[at] & 0xFF;
        }

        private int u2(int at) {
            return (in[at] & 0xFF) << 8 | (in[at + 1] & 0xFF);
        }

        private int u4(int at) {
            return (in[at] & 0xFF) << 24 | (in[at + 1] & 0xFF) << 16 | (in[at + 2] & 0xFF) << 8 | (in[at + 3] & 0xFF);
        }

        /** {@return the length of the attribute at {@code at}}, checked to end inside {@code limit} */
        private int attributeLength(int at, int limit) {
            int length = u4(at + 2);
            if (length < 0 || at + 6 + length > limit) {
                throw new IllegalArgumentException("attribute at " + at + " runs past " + limit);
            }
            return length;
        }

        private void copy(int from, int length) {
            if (out != null) {
                out.write(in, from, length);
            }
        }

        /** {@return the repaired class, or the class itself when nothing needed dropping} */
        byte[] repair() {
            if (u4(0) != 0xCAFEBABE) {
                return in;
            }
            int afterPool = constantPool(10, u2(8));
            if (code[0] < 0 || typeAnnotations[0] < 0) {
                return in; // no type annotation in any code: the common case, one constant pool walk
            }
            walk(afterPool);
            if (!changed) {
                return in;
            }
            out = new java.io.ByteArrayOutputStream(in.length);
            walk(afterPool);
            return out.toByteArray();
        }

        /** Walks the class from the end of its constant pool, copying when {@link #out} is set. */
        private void walk(int afterPool) {
            int at = afterPool + 6; // access, this, super
            at += 2 + 2 * u2(at); // interfaces
            at = skipMembers(at); // fields hold no code
            copy(0, at);
            int methods = u2(at);
            copy(at, 2);
            at += 2;
            for (int m = 0; m < methods; m++) {
                copy(at, 6); // access, name, descriptor
                at += 6;
                int attributes = u2(at);
                copy(at, 2);
                at += 2;
                for (int a = 0; a < attributes; a++) {
                    int length = attributeLength(at, in.length);
                    if (is(code, u2(at))) {
                        writeCode(at, length);
                    } else {
                        copy(at, 6 + length);
                    }
                    at += 6 + length;
                }
            }
            copy(at, in.length - at); // the class's own attributes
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
                            note(code, index);
                        } else if (isUtf8(at + 3, length, "RuntimeVisibleTypeAnnotations")
                                || isUtf8(at + 3, length, "RuntimeInvisibleTypeAnnotations")) {
                            note(typeAnnotations, index);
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

        /** Notes {@code index} in the first free slot of {@code indices}; a third repeat of a name is not followed. */
        private static void note(int[] indices, int index) {
            for (int i = 0; i < indices.length; i++) {
                if (indices[i] < 0) {
                    indices[i] = index;
                    return;
                }
            }
        }

        private static boolean is(int[] indices, int index) {
            for (int noted : indices) {
                if (noted == index) {
                    return true;
                }
            }
            return false;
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
                    at += 6 + attributeLength(at, in.length);
                }
            }
            return at;
        }

        /** Walks the Code attribute at {@code at}, copying it with its type annotation attributes repaired. */
        private void writeCode(int at, int length) {
            int body = at + 6;
            int end = body + length;
            int codeLength = u4(body + 4);
            if (codeLength < 0 || body + 8 + codeLength > end) {
                throw new IllegalArgumentException("code at " + body + " runs past its attribute");
            }
            int afterCode = body + 8 + codeLength;
            int afterExceptions = afterCode + 2 + 8 * u2(afterCode);
            java.io.ByteArrayOutputStream rewritten = out == null ? null : new java.io.ByteArrayOutputStream(length);
            if (rewritten != null) {
                rewritten.write(in, body, afterExceptions + 2 - body);
            }
            int attributes = u2(afterExceptions);
            int next = afterExceptions + 2;
            for (int a = 0; a < attributes; a++) {
                int attributeLength = attributeLength(next, end);
                if (is(typeAnnotations, u2(next))) {
                    byte[] kept = typeAnnotations(next + 6, attributeLength, codeLength);
                    if (rewritten != null) {
                        rewritten.write(in, next, 2);
                        writeU4(rewritten, kept.length);
                        rewritten.writeBytes(kept);
                    }
                } else if (rewritten != null) {
                    rewritten.write(in, next, 6 + attributeLength);
                }
                next += 6 + attributeLength;
            }
            if (next != end) {
                throw new IllegalArgumentException("code attributes end at " + next + ", not " + end);
            }
            if (out != null && rewritten != null) {
                out.write(in, at, 2);
                writeU4(out, rewritten.size());
                out.writeBytes(rewritten.toByteArray());
            }
        }

        /**
         * {@return the type annotations at {@code at} without a local or resource variable one whose
         * range runs past the code, or an empty array while the first walk only looks}
         */
        private byte[] typeAnnotations(int at, int length, int codeLength) {
            int count = u2(at);
            java.io.ByteArrayOutputStream kept = out == null ? null : new java.io.ByteArrayOutputStream(length);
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
                        // ASM makes a label for each end and has codeLength + 1 of them: an end past
                        // the code is the read that fails, and an end at codeLength is fine.
                        stray |= u2(next) + u2(next + 2) > codeLength;
                        next += 6;
                    }
                } else {
                    next += targetInfoLength(target);
                }
                next += 1 + 2 * u1(next); // type_path
                next = skipAnnotation(next);
                if (stray) {
                    changed = true;
                } else if (kept != null) {
                    kept.write(in, start, next - start);
                    keptCount++;
                }
            }
            if (next != at + length) {
                throw new IllegalArgumentException("type annotations end at " + next + ", not " + (at + length));
            }
            if (kept == null) {
                return NONE;
            }
            java.io.ByteArrayOutputStream annotations = new java.io.ByteArrayOutputStream(kept.size() + 2);
            annotations.write(keptCount >>> 8);
            annotations.write(keptCount);
            annotations.writeBytes(kept.toByteArray());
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
