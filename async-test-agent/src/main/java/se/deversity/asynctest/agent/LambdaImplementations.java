package se.deversity.asynctest.agent;

import net.bytebuddy.jar.asm.Handle;
import net.bytebuddy.jar.asm.Type;

/** The two questions a weaver asks about the {@code invokedynamic} of a lambda or a method reference (#550). */
final class LambdaImplementations {

    private LambdaImplementations() {
    }

    /** The bootstrap owner whose implementation handles a method reference can name (#550). */
    private static final String LAMBDA_METAFACTORY = "java/lang/invoke/LambdaMetafactory";

    /** {@code LambdaMetafactory.FLAG_SERIALIZABLE}, which marks a lambda that must be left alone. */
    private static final int FLAG_SERIALIZABLE = 1;

    /**
     * {@return the implementation of a lambda or method reference that a weaver may point at a hook, or {@code null}}
     *
     * <p>Deliberately narrow, because this is the one kind of {@code invokedynamic} the weavers change. Only
     * {@code LambdaMetafactory} bootstraps are read, and only through ASM's {@link Handle}, never a constant parser:
     * parsing every bootstrap's constants is what made every Java record fail to instrument under
     * {@code MemberSubstitution}, and {@code ObjectMethods}, {@code StringConcatFactory} and everything else pass
     * through as the same array. A serializable lambda is left alone too: its generated
     * {@code $deserializeLambda$} compares the implementation method with the one it was compiled against, so a
     * rewritten handle would make it fail to deserialize.
     *
     * @param bootstrap the bootstrap method handle
     * @param arguments the bootstrap arguments as ASM decoded them
     */
    static @org.jspecify.annotations.Nullable Handle replaceableImplementation(Handle bootstrap,
                                                                               Object[] arguments) {
        if (!LAMBDA_METAFACTORY.equals(bootstrap.getOwner())
                || arguments.length < 3
                || !(arguments[1] instanceof Handle implementation)) {
            return null;
        }
        boolean alternate = "altMetafactory".equals(bootstrap.getName());
        if (!alternate && !"metafactory".equals(bootstrap.getName())) {
            return null;
        }
        if (alternate && arguments.length > 3 && arguments[3] instanceof Integer flags
                && (flags & FLAG_SERIALIZABLE) != 0) {
            return null;
        }
        return implementation;
    }

    /**
     * {@return the {@code invokedynamic} descriptor, with a captured receiver typed as the hook takes it}
     *
     * <p>{@code LambdaMetafactory} requires each captured argument's type to equal the implementation's parameter
     * type exactly, not merely be assignable to it. A bound {@code lock::lock} captures a {@code ReentrantLock} and
     * the hook takes a {@code Lock}, so the factory refused the rewritten handle with "Type mismatch in captured
     * lambda parameter 0" until the captured receiver was declared as the hook's type. The value on the stack is
     * unchanged and is a subtype of that type, which the verifier accepts. An unbound reference captures nothing,
     * and the factory adapts a non-captured argument leniently, so its descriptor is returned as it was.
     *
     * @param descriptor the call site's {@code invokedynamic} descriptor
     * @param receiver   the internal name of the type the hook takes the receiver as
     */
    static String capturingReceiverAs(String descriptor, String receiver) {
        Type[] captured = Type.getArgumentTypes(descriptor);
        if (captured.length == 0 || captured[0].getSort() != Type.OBJECT
                || receiver.equals(captured[0].getInternalName())) {
            return descriptor;
        }
        captured[0] = Type.getObjectType(receiver);
        return Type.getMethodDescriptor(Type.getReturnType(descriptor), captured);
    }
}
