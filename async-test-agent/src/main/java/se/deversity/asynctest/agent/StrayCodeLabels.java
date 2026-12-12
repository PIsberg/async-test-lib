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
            return new Dropping(factory.make(binaryRepresentation));
        }

        @Override
        public AsmClassReader make(byte[] binaryRepresentation, boolean experimental) {
            return new Dropping(factory.make(binaryRepresentation, experimental));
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
