package se.deversity.asynctest.agent;

import net.bytebuddy.jar.asm.ClassWriter;
import net.bytebuddy.pool.TypePool;
import net.bytebuddy.utility.AsmClassReader;
import net.bytebuddy.utility.AsmClassWriter;

/**
 * Raises the limits ASM puts on recomputing a method's frames, which a method the weavers grow past
 * 32 KB needs (#1992).
 *
 * <p>A jump that no longer fits in 16 bits makes ASM rewrite the method with wide jumps and
 * recompute its frames, and ASM 9.11 (shaded by Byte Buddy) stops that at 100 million operations
 * and 10 MB allocated per method, a guard against hostile class files. The classes woven here are
 * ones the test JVM loads and runs anyway, and the defaults are too low for a large method: Neo4j 2026.10.2's {@code LogicalPlan2PlanDescription}
 * (29,500 bytes of Scala) needed between 1 and 2 billion operations and between 64 and 256 MB under
 * {@code fields=true}, and failed with "Too many operations", leaving the class unwoven. These
 * limits are about five times what it needed; weaving it takes about 0.5 s longer than the failure
 * did. The bytes are allocated and dropped as the computation goes, not held: a method of 5,000
 * locals wove under a 64 MB heap. A method past them, or one that grows past 64 KB, still fails
 * and stays unwoven.
 */
final class FrameComputeLimits {

    /** The bytes the frame computation of one method may allocate in total. */
    static final int MAX_BYTES = 1 << 30;

    /** The operations the frame computation of one method may take. */
    static final long MAX_OPERATIONS = 10_000_000_000L;

    private FrameComputeLimits() {
    }

    /**
     * {@return {@code writer}, its limits raised}
     *
     * @param writer a writer no method has been visited on yet: each method takes a copy as it starts
     */
    static ClassWriter raised(ClassWriter writer) {
        writer.setComputeLimits(MAX_BYTES, MAX_OPERATIONS);
        return writer;
    }

    /**
     * {@return a factory making the writers of {@code factory}, an ASM writer's limits raised}
     *
     * @param factory the factory Byte Buddy would use; a writer that is not ASM's, the JDK class-file
     *                API's, is handed over as it is
     */
    static AsmClassWriter.Factory raising(AsmClassWriter.Factory factory) {
        return new Raising(factory);
    }

    private record Raising(AsmClassWriter.Factory factory) implements AsmClassWriter.Factory {

        @Override
        public AsmClassWriter make(int flags) {
            return raise(factory.make(flags));
        }

        @Override
        public AsmClassWriter make(int flags, AsmClassReader classReader) {
            return raise(factory.make(flags, classReader));
        }

        @Override
        public AsmClassWriter make(int flags, TypePool typePool) {
            return raise(factory.make(flags, typePool));
        }

        @Override
        public AsmClassWriter make(int flags, AsmClassReader classReader, TypePool typePool) {
            return raise(factory.make(flags, classReader, typePool));
        }

        private static AsmClassWriter raise(AsmClassWriter writer) {
            if (writer.getVisitor() instanceof ClassWriter asm) {
                raised(asm);
            }
            return writer;
        }
    }
}
