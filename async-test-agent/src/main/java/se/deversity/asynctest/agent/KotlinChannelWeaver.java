package se.deversity.asynctest.agent;

import net.bytebuddy.asm.AsmVisitorWrapper;
import net.bytebuddy.description.field.FieldDescription;
import net.bytebuddy.description.field.FieldList;
import net.bytebuddy.description.method.MethodList;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.implementation.Implementation;
import net.bytebuddy.jar.asm.ClassVisitor;
import net.bytebuddy.jar.asm.ClassWriter;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import net.bytebuddy.jar.asm.Type;
import net.bytebuddy.pool.TypePool;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Set;

/**
 * Hands each kotlinx {@code FlowCollector.emit}, {@code SendChannel.send} and {@code close}, and
 * {@code ReceiveChannel.receive} and {@code cancel} a woven class makes to the library, so a
 * collector emitted into by two coroutines at once, and a coroutine left suspended in {@code send}
 * or {@code receive} on a channel nobody closed, are reported with nothing recorded
 * ({@code KOTLIN_FLOW_AND_CHANNEL_CONCURRENCY}, #2194).
 *
 * <p>Each call is replaced by an {@code INVOKESTATIC} of a hook that takes the same stack, the
 * Kotlin types written as {@code Object}, and returns the same result; the hook makes the original
 * call through a handle, so no frame changes and no branch is added. A bare {@code close()} or
 * {@code cancel()} compiles to the interface's static {@code $default} bridge, which is replaced the
 * same way. kotlinc names the receiver's static type as the owner, so {@code send} is matched on
 * {@code SendChannel}, {@code Channel} and {@code ProducerScope}, and {@code receive} on
 * {@code ReceiveChannel}, {@code Channel} and {@code ActorScope}; an {@code emit} made on the
 * concrete collector class, not through {@code FlowCollector}, is not seen.
 *
 * <p>A suspending call that suspends returns {@code COROUTINE_SUSPENDED} to the call site and
 * finishes at the next step of the continuation it was given, so the hook leaves the wait open on
 * that continuation and the woven coroutine step ends it. That step is woven only with
 * {@code fields=true}, so this weaver runs with it, like {@link CoroutineCatchWeaver}.
 *
 * <p>kotlinx is not on the agent's class path, so, as with {@link KotlinMutexWeaver}, a call is
 * matched by owner, name and descriptor. kotlin's and kotlinx's own classes are left unwoven.
 */
final class KotlinChannelWeaver implements AsmVisitorWrapper {

    private static final String OBJ = "Ljava/lang/Object;";
    private static final String CONTINUATION = "Lkotlin/coroutines/Continuation;";
    private static final String CHANNELS = "kotlinx/coroutines/channels/";
    private static final String SEND_CHANNEL = CHANNELS + "SendChannel";
    private static final String RECEIVE_CHANNEL = CHANNELS + "ReceiveChannel";
    private static final Set<String> SENDERS = Set.of(SEND_CHANNEL, CHANNELS + "Channel", CHANNELS + "ProducerScope");
    private static final Set<String> RECEIVERS = Set.of(RECEIVE_CHANNEL, CHANNELS + "Channel", CHANNELS + "ActorScope");
    private static final Set<String> CANCELLERS = Set.of(RECEIVE_CHANNEL, CHANNELS + "Channel");

    /** One substituted call: what the call site says, and the hook it becomes. */
    record Row(int opcode, Set<String> owners, String name, String descriptor, String hook, String hookDescriptor) {
    }

    /** The calls as kotlinx 1.11 compiles them. */
    static final List<Row> ROWS = List.of(
            new Row(Opcodes.INVOKEINTERFACE, Set.of("kotlinx/coroutines/flow/FlowCollector"), "emit",
                    "(" + OBJ + CONTINUATION + ")" + OBJ, "flowEmit", "(" + OBJ + OBJ + OBJ + ")" + OBJ),
            new Row(Opcodes.INVOKEINTERFACE, SENDERS, "send",
                    "(" + OBJ + CONTINUATION + ")" + OBJ, "channelSend", "(" + OBJ + OBJ + OBJ + ")" + OBJ),
            new Row(Opcodes.INVOKEINTERFACE, RECEIVERS, "receive",
                    "(" + CONTINUATION + ")" + OBJ, "channelReceive", "(" + OBJ + OBJ + ")" + OBJ),
            new Row(Opcodes.INVOKEINTERFACE, SENDERS, "close",
                    "(Ljava/lang/Throwable;)Z", "channelClose", "(" + OBJ + OBJ + ")Z"),
            new Row(Opcodes.INVOKESTATIC, Set.of(SEND_CHANNEL), "close$default",
                    "(L" + SEND_CHANNEL + ";Ljava/lang/Throwable;I" + OBJ + ")Z",
                    "channelCloseDefault", "(" + OBJ + OBJ + "I" + OBJ + ")Z"),
            new Row(Opcodes.INVOKEINTERFACE, CANCELLERS, "cancel",
                    "(Ljava/util/concurrent/CancellationException;)V", "channelCancel", "(" + OBJ + OBJ + ")V"),
            new Row(Opcodes.INVOKESTATIC, Set.of(RECEIVE_CHANNEL), "cancel$default",
                    "(L" + RECEIVE_CHANNEL + ";Ljava/util/concurrent/CancellationException;I" + OBJ + ")V",
                    "channelCancelDefault", "(" + OBJ + OBJ + "I" + OBJ + ")V"));

    private final String hookOwner;

    private KotlinChannelWeaver(String hookOwner) {
        this.hookOwner = hookOwner;
    }

    /**
     * {@return the weaver, calling the hooks on {@code hooks}}
     *
     * @param hooks the class holding the hooks; one without them is a version skew between agent and
     *              library, refused here rather than woven into calls that would fail in user code
     */
    static KotlinChannelWeaver of(Class<?> hooks) {
        for (Row row : ROWS) {
            Type[] arguments = Type.getArgumentTypes(row.hookDescriptor());
            Class<?>[] parameters = new Class<?>[arguments.length];
            for (int i = 0; i < arguments.length; i++) {
                parameters[i] = arguments[i].getSort() == Type.INT ? int.class : Object.class;
            }
            try {
                hooks.getMethod(row.hook(), parameters);
            } catch (NoSuchMethodException e) {
                throw new IllegalStateException("no " + row.hook() + " on " + hooks.getName()
                        + "; agent and library versions disagree", e);
            }
        }
        return new KotlinChannelWeaver(Type.getInternalName(hooks));
    }

    /** {@return the row a call matches, or {@code null} for a call left alone} */
    static @Nullable Row rowFor(int opcode, String owner, String name, String descriptor) {
        for (Row row : ROWS) {
            if (row.opcode() == opcode && row.name().equals(name) && row.descriptor().equals(descriptor)
                    && row.owners().contains(owner)) {
                return row;
            }
        }
        return null;
    }

    @Override
    public int mergeWriter(int flags) {
        return flags | ClassWriter.COMPUTE_MAXS;
    }

    @Override
    public int mergeReader(int flags) {
        return flags;
    }

    @Override
    public ClassVisitor wrap(TypeDescription instrumentedType,
                             ClassVisitor classVisitor,
                             Implementation.Context implementationContext,
                             TypePool typePool,
                             FieldList<FieldDescription.InDefinedShape> fields,
                             MethodList<?> methods,
                             int writerFlags,
                             int readerFlags) {
        if (CoroutineCatchWeaver.kotlinOwn(instrumentedType.getInternalName())) {
            return classVisitor;
        }
        return new ClassVisitor(Opcodes.ASM9, classVisitor) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor,
                                             String signature, String[] exceptions) {
                return new ChannelVisitor(super.visitMethod(access, name, descriptor, signature, exceptions),
                        hookOwner);
            }
        };
    }

    /** Replaces each matched call with its hook. */
    static final class ChannelVisitor extends MethodVisitor {

        private final String hookOwner;

        ChannelVisitor(MethodVisitor delegate, String hookOwner) {
            super(Opcodes.ASM9, delegate);
            this.hookOwner = hookOwner;
        }

        @Override
        public void visitMethodInsn(int opcode, String owner, String name, String descriptor,
                                    boolean isInterface) {
            Row row = rowFor(opcode, owner, name, descriptor);
            if (row == null) {
                super.visitMethodInsn(opcode, owner, name, descriptor, isInterface);
            } else {
                super.visitMethodInsn(Opcodes.INVOKESTATIC, hookOwner, row.hook(), row.hookDescriptor(), false);
            }
        }
    }
}
