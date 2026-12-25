package se.deversity.asynctest.agent;

import net.bytebuddy.jar.asm.Handle;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import net.bytebuddy.jar.asm.Type;

import java.util.Set;

/**
 * Makes a {@code VarHandle} call that gives or asks for a number or a flag an {@code invokedynamic} of the same name and
 * stack, which {@code TelemetryRegistry.handleCall} links (#1317).
 *
 * <p>The descriptor of such a call is the call site's own, and says neither what the handle reaches nor which of the
 * conversions the JDK makes are possible. The bootstrap is given the call as the program wrote it, and what it links asks
 * the handle.
 */
final class HandleCalls {

    private static final String VAR_HANDLE = "java/lang/invoke/VarHandle";

    private static final Handle BOOTSTRAP = new Handle(Opcodes.H_INVOKESTATIC, "se/deversity/asynctest/telemetry/TelemetryRegistry",
            "handleCall", "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;)Ljava/lang/invoke/CallSite;", false);

    private static final Set<String> READS = Set.of("getVolatile", "getAcquire");

    private static final Set<String> STORES = Set.of("set", "setOpaque", "setVolatile", "setRelease",
            "getAndSet", "getAndSetAcquire", "getAndSetRelease",
            "getAndAdd", "getAndAddAcquire", "getAndAddRelease",
            "getAndBitwiseOr", "getAndBitwiseOrAcquire", "getAndBitwiseOrRelease",
            "getAndBitwiseAnd", "getAndBitwiseAndAcquire", "getAndBitwiseAndRelease",
            "getAndBitwiseXor", "getAndBitwiseXorAcquire", "getAndBitwiseXorRelease");

    private static final Set<String> SWAPS = Set.of("compareAndSet", "weakCompareAndSetPlain",
            "weakCompareAndSet", "weakCompareAndSetAcquire", "weakCompareAndSetRelease",
            "compareAndExchange", "compareAndExchangeAcquire", "compareAndExchangeRelease");

    private static final Set<String> BOXES = Set.of("java/lang/Boolean", "java/lang/Byte", "java/lang/Short", "java/lang/Character",
            "java/lang/Integer", "java/lang/Long", "java/lang/Float", "java/lang/Double");

    /** What the JDK takes for an index: an {@code int}, whatever is widened to one, and a box of those. */
    private static final Set<String> INDEXES = Set.of("I", "S", "C", "B", "java/lang/Integer", "java/lang/Short", "java/lang/Character", "java/lang/Byte");

    /** The type javac gives a {@code null}. */
    private static final Type NULL = Type.getObjectType("java/lang/Void");

    private HandleCalls() {
    }

    /** Emits the call. The handle, first of its operands, was the receiver of the one it stands for. */
    static void link(MethodVisitor method, String name, String descriptor) {
        method.visitInvokeDynamicInsn(name, "(L" + VAR_HANDLE + ";" + descriptor.substring(1), BOOTSTRAP);
    }

    /**
     * {@return whether the call is one to link: of a form that orders threads or stores, giving or asking for primitive
     * or boxed values, on a static field, a field of an object, or an element by its index} A swap may give two of
     * different types, or a {@code null} and one.
     */
    static boolean isLinked(int opcode, String owner, String name, String descriptor) {
        int values = SWAPS.contains(name) ? 2 : STORES.contains(name) ? 1 : READS.contains(name) ? 0 : -1;
        if (values < 0 || opcode != Opcodes.INVOKEVIRTUAL || !VAR_HANDLE.equals(owner)) {
            return false;
        }
        Type[] arguments = Type.getArgumentTypes(descriptor);
        int coordinates = arguments.length - values;
        if (coordinates < 0 || coordinates > 2
                || (coordinates > 0 && arguments[0].getSort() < Type.ARRAY)
                || (coordinates > 1 && !isIndex(arguments[1]))) {
            return false;
        }
        if (values == 0) {
            return isNumberOrFlag(Type.getReturnType(descriptor));
        }
        boolean linked = false;
        for (int i = coordinates; i < arguments.length; i++) {
            if (isNumberOrFlag(arguments[i])) {
                linked = true;
            } else if (!NULL.equals(arguments[i])) {
                return false;
            }
        }
        return linked;
    }

    private static boolean isIndex(Type type) {
        return INDEXES.contains(type.getSort() == Type.OBJECT ? type.getInternalName() : type.getDescriptor());
    }

    private static boolean isNumberOrFlag(Type type) {
        return type.getSort() == Type.OBJECT ? BOXES.contains(type.getInternalName()) : type.getSort() != Type.VOID && type.getSort() < Type.ARRAY;
    }
}
