package se.deversity.asynctest.agent;

import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import net.bytebuddy.jar.asm.Handle;
import net.bytebuddy.jar.asm.Label;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import net.bytebuddy.jar.asm.Type;
import org.jspecify.annotations.Nullable;

/**
 * Tells the library that a method compared the value an increment gave it with another number, and
 * found them equal (#2266): {@code if (done.incrementAndGet() == parties)}.
 *
 * <p>Whoever brings a count to N comes after the other N - 1 in every schedule, but the increment's hook
 * sees only the values, and a statistic passes N as well. So the comparison is marked instead. Before an
 * {@code int} comparison one of whose operands is a count, both operands are copied and handed to
 * {@code TelemetryRegistry.countCompared}, which looks whether they are equal. For a count that includes
 * the caller, {@code >=}, and {@code <} for its other branch, are followed too; {@code >} and {@code <=}
 * are not, since a limit that is met exactly has let everybody in and says nothing about who is done.
 * {@code getAndIncrement() >= n} is that limit once more, so what a counter held before is followed into
 * {@code ==} and {@code !=} only.
 *
 * <p>A count in an {@code AtomicLong}, or one compared with a {@code long}, is compared by {@code LCMP} and a
 * jump on what that leaves. The {@code LCMP} is replaced by {@code compareCount}, which answers the same and
 * remembers whether the count was met, and {@code countFound} is put before the jump, where the form of the
 * comparison is known.
 *
 * <p>A thread that takes a permit asks for the sign of what a decrement gave it (#2292): {@code if (permits.decrementAndGet() >=
 * 0)}, or {@code getAndDecrement() > 0}. Before the jump on it stands {@code permitAsked}; which sign means a permit the library
 * knows from the step itself, so both branches of the test look alike here.
 *
 * <p>Insert-only and branch-free: {@code DUP2}, a constant and a {@code void} call, or a call in the place of
 * {@code LCMP} that takes and leaves what it does, so the frames stay
 * valid and only {@code maxStack} grows. Where the count is on the stack is followed through one straight
 * run of instructions, and through the one local it was last stored in. What the walk cannot follow is
 * forgotten, which leaves the comparison unmarked.
 *
 * <p>The walk reads the code as it is written, not as it runs, and a call or a loop may count something
 * else before the comparison. So every count is given a number of its own, handed to {@code countMade}
 * right after it, and the comparison names the count it is about: the library knows whether that is still
 * the last thing the thread counted. Only the local a count is stored in at once is followed, since that one
 * is written again whenever the count is made again. A method that calls itself between the count and the
 * comparison is not seen through: two counters that return the same number there pass for one.
 */
final class CountedUpWeaver extends MethodVisitor {

    private static final String REGISTRY = "se/deversity/asynctest/telemetry/TelemetryRegistry";

    private static final String ATOMIC = "java/util/concurrent/atomic/AtomicInteger";

    private static final String UPDATER = "java/util/concurrent/atomic/AtomicIntegerFieldUpdater";

    private static final Set<String> OWNERS = Set.of(ATOMIC, UPDATER,
            "java/util/concurrent/atomic/AtomicLong", "java/util/concurrent/atomic/AtomicLongFieldUpdater");

    private static final Set<String> COUNTS =
            Set.of("incrementAndGet", "getAndIncrement", "addAndGet", "getAndAdd");

    private static final Set<String> TAKES = Set.of("decrementAndGet", "getAndDecrement");

    /** Neither on the stack nor in a local. */
    private static final int NOWHERE = -1;

    /** How many slots lie above the count on the stack, or {@link #NOWHERE}. */
    private int above = NOWHERE;

    /** The local the count was last stored in, or {@link #NOWHERE}. */
    private int local = NOWHERE;

    /** Whether the count on the stack is a {@code long}, two slots of its own. */
    private boolean wide;

    /** Whether the count in the local is one. */
    private boolean localWide;

    /**
     * How many slots lay above the count when the instruction just written compared two longs, one of them
     * the count, or {@link #NOWHERE}: the jump that follows says which comparison it was.
     */
    private int comparedUnder = NOWHERE;

    /** Whether the slots just above the count are a copy of it, as in {@code (n = count()) == all}. */
    private boolean copied;

    /** Whether the count on the stack came out of the local, which may be older than the count's last run. */
    private boolean reloaded;

    /** Whether the count is what the counter held before the caller's own step. */
    private boolean before;

    /** Whether that step lowered the counter: the sign of the count is what is followed then, and not a number it is equal to. */
    private boolean lowered;

    /** Whether the two slots above a {@code long} count are a zero. */
    private boolean zeroAbove;

    /** Whether the instruction just written compared a {@code long} count that was lowered with zero. */
    private boolean signLeft;

    /** The number of the count that is followed, unique among all woven classes. */
    private int site;

    CountedUpWeaver(MethodVisitor delegate) {
        super(Opcodes.ASM9, delegate);
    }

    /** The next instruction takes {@code taken} slots and leaves {@code left}. */
    private void moved(int taken, int left) {
        above = above >= taken ? above - taken + left : NOWHERE;
        copied = false;
        comparedUnder = NOWHERE;
        zeroAbove = false;
        signLeft = false;
    }

    private void lost() {
        above = NOWHERE;
        copied = false;
        comparedUnder = NOWHERE;
        zeroAbove = false;
        signLeft = false;
    }

    @Override
    public void visitMethodInsn(int opcode, String owner, String name, String descriptor, boolean isInterface) {
        super.visitMethodInsn(opcode, owner, name, descriptor, isInterface);
        int sizes = Type.getArgumentsAndReturnSizes(descriptor);
        moved((sizes >> 2) - (opcode == Opcodes.INVOKESTATIC ? 1 : 0), sizes & 3);
        boolean takes = TAKES.contains(name);
        if (opcode == Opcodes.INVOKEVIRTUAL && OWNERS.contains(owner) && (takes || COUNTS.contains(name))) {
            lowered = takes;
            above = 0;
            wide = (sizes & 3) == 2;
            reloaded = false;
            local = NOWHERE; // one count is followed at a time
            before = name.startsWith("getAnd");
            site = Sites.next();
            super.visitLdcInsn(site);
            super.visitInsn(before ? Opcodes.ICONST_1 : Opcodes.ICONST_0);
            super.visitMethodInsn(Opcodes.INVOKESTATIC, REGISTRY, "countMade", "(IZ)V", false);
        }
    }

    @Override
    public void visitJumpInsn(int opcode, Label label) {
        if (lowered) {
            boolean asks = switch (opcode) {
                case Opcodes.IFLT, Opcodes.IFGE -> !before;
                case Opcodes.IFGT, Opcodes.IFLE -> before;
                default -> false;
            };
            if (asks && (wide ? signLeft : above == 0)) {
                super.visitLdcInsn(site);
                super.visitMethodInsn(Opcodes.INVOKESTATIC, REGISTRY, "permitAsked", "(I)V", false);
            }
            lost();
            super.visitJumpInsn(opcode, label);
            return;
        }
        boolean complete = switch (opcode) {
            case Opcodes.IF_ICMPEQ, Opcodes.IF_ICMPNE -> above == 0 || above == 1;
            case Opcodes.IF_ICMPLT, Opcodes.IF_ICMPGE -> above == 1 && !before; // count >= n, count < n
            case Opcodes.IF_ICMPGT, Opcodes.IF_ICMPLE -> above == 0 && !before; // n <= count, n > count
            default -> false;
        };
        if (complete) {
            super.visitInsn(Opcodes.DUP2);
            super.visitLdcInsn(site);
            super.visitMethodInsn(Opcodes.INVOKESTATIC, REGISTRY, "countCompared", "(III)V", false);
        }
        boolean met = switch (opcode) { // the forms of above, on what comparing two longs left
            case Opcodes.IFEQ, Opcodes.IFNE -> comparedUnder != NOWHERE;
            case Opcodes.IFLT, Opcodes.IFGE -> comparedUnder == 2 && !before;
            case Opcodes.IFGT, Opcodes.IFLE -> comparedUnder == 0 && !before;
            default -> false;
        };
        if (met) {
            super.visitLdcInsn(site);
            super.visitMethodInsn(Opcodes.INVOKESTATIC, REGISTRY, "countFound", "(I)V", false);
        }
        lost();
        super.visitJumpInsn(opcode, label);
    }

    /** Another branch may arrive here with a comparison of its own on the stack. */
    @Override
    public void visitLabel(Label label) {
        comparedUnder = NOWHERE;
        signLeft = false;
        super.visitLabel(label);
    }

    @Override
    public void visitInsn(int opcode) {
        if (opcode == Opcodes.LCMP && lowered) {
            boolean withZero = wide && above == 2 && zeroAbove;
            lost();
            signLeft = withZero;
            super.visitInsn(opcode);
            return;
        }
        if (opcode == Opcodes.LCMP && wide && (above == 0 || above == 2)) {
            int under = above;
            super.visitLdcInsn(site);
            super.visitMethodInsn(Opcodes.INVOKESTATIC, REGISTRY, "compareCount", "(JJI)I", false);
            lost();
            comparedUnder = under;
            return;
        }
        if (opcode >= Opcodes.ICONST_M1 && opcode <= Opcodes.ICONST_5) {
            moved(0, 1);
        } else if (opcode == Opcodes.LCONST_0 || opcode == Opcodes.LCONST_1) {
            boolean next = above == 0;
            moved(0, 2);
            zeroAbove = next && opcode == Opcodes.LCONST_0;
        } else if (opcode == Opcodes.I2L) {
            if (above == 0) {
                wide = true; // the count itself, about to meet a long
                copied = false;
            } else {
                moved(1, 2);
            }
        } else if (opcode == Opcodes.LADD || opcode == Opcodes.LSUB || opcode == Opcodes.LMUL
                || opcode == Opcodes.LDIV) {
            moved(4, 2);
        } else if (opcode == Opcodes.LALOAD) {
            moved(2, 2);
        } else if (opcode == Opcodes.DUP2 && above == 0 && wide) {
            above = 2;
            copied = true;
        } else if (opcode == Opcodes.DUP && above == 0) {
            above = 1;
            copied = true;
        } else if (opcode == Opcodes.IADD || opcode == Opcodes.ISUB || opcode == Opcodes.IMUL
                || opcode == Opcodes.IDIV || opcode == Opcodes.IALOAD) {
            moved(2, 1);
        } else if (opcode == Opcodes.ARRAYLENGTH) {
            moved(1, 1);
        } else if (opcode != Opcodes.NOP) {
            lost();
        }
        super.visitInsn(opcode);
    }

    @Override
    public void visitVarInsn(int opcode, int varIndex) {
        switch (opcode) {
            case Opcodes.ILOAD, Opcodes.LLOAD -> {
                moved(0, opcode == Opcodes.LLOAD ? 2 : 1);
                if (varIndex == local) {
                    above = 0;
                    wide = localWide;
                    reloaded = true;
                }
            }
            case Opcodes.ALOAD -> moved(0, 1);
            case Opcodes.ISTORE -> {
                if ((above == 0 || copied) && !reloaded) {
                    keptIn(varIndex, false);
                } else {
                    overwritten(varIndex);
                    moved(1, 0);
                }
            }
            case Opcodes.LSTORE -> {
                if ((above == 0 || copied) && !reloaded) {
                    keptIn(varIndex, true);
                } else {
                    overwritten(varIndex);
                    overwritten(varIndex + 1);
                    moved(2, 0);
                }
            }
            case Opcodes.ASTORE -> {
                overwritten(varIndex);
                moved(1, 0);
            }
            case Opcodes.DSTORE -> {
                overwritten(varIndex);
                overwritten(varIndex + 1);
                lost();
            }
            case Opcodes.FSTORE -> {
                overwritten(varIndex);
                lost();
            }
            default -> lost();
        }
        super.visitVarInsn(opcode, varIndex);
    }

    /** The count, or the copy of it above it, goes into a local. */
    private void keptIn(int varIndex, boolean asLong) {
        local = varIndex;
        localWide = asLong;
        above = copied ? 0 : NOWHERE;
        copied = false;
        comparedUnder = NOWHERE;
    }

    private void overwritten(int varIndex) {
        if (varIndex == local || (localWide && varIndex == local + 1)) {
            local = NOWHERE;
        }
    }

    @Override
    public void visitIincInsn(int varIndex, int increment) {
        overwritten(varIndex);
        super.visitIincInsn(varIndex, increment);
    }

    @Override
    public void visitIntInsn(int opcode, int operand) {
        if (opcode == Opcodes.NEWARRAY) {
            moved(1, 1);
        } else {
            moved(0, 1);
        }
        super.visitIntInsn(opcode, operand);
    }

    @Override
    public void visitLdcInsn(Object value) {
        moved(0, value instanceof Long || value instanceof Double ? 2 : 1);
        super.visitLdcInsn(value);
    }

    @Override
    public void visitFieldInsn(int opcode, String owner, String name, String descriptor) {
        int size = Type.getType(descriptor).getSize();
        switch (opcode) {
            case Opcodes.GETSTATIC -> moved(0, size);
            case Opcodes.GETFIELD -> moved(1, size);
            case Opcodes.PUTSTATIC -> moved(size, 0);
            default -> moved(1 + size, 0);
        }
        super.visitFieldInsn(opcode, owner, name, descriptor);
    }

    @Override
    public void visitTypeInsn(int opcode, String type) {
        moved(opcode == Opcodes.NEW ? 0 : 1, 1);
        super.visitTypeInsn(opcode, type);
    }

    @Override
    public void visitInvokeDynamicInsn(String name, String descriptor, Handle bootstrapMethodHandle,
                                       Object... bootstrapMethodArguments) {
        lost();
        super.visitInvokeDynamicInsn(name, descriptor, bootstrapMethodHandle, bootstrapMethodArguments);
    }

    @Override
    public void visitMultiANewArrayInsn(String descriptor, int numDimensions) {
        lost();
        super.visitMultiANewArrayInsn(descriptor, numDimensions);
    }

    @Override
    public void visitTableSwitchInsn(int min, int max, Label dflt, Label... labels) {
        lost();
        super.visitTableSwitchInsn(min, max, dflt, labels);
    }

    @Override
    public void visitLookupSwitchInsn(Label dflt, int @Nullable [] keys, Label[] labels) {
        lost();
        super.visitLookupSwitchInsn(dflt, keys, labels);
    }

    /** Numbers the counts of all woven classes, which several threads may be loading. */
    private static final class Sites {

        private static final AtomicInteger LAST = new AtomicInteger();

        static int next() {
            return LAST.incrementAndGet();
        }
    }
}
