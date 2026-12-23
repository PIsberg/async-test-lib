package se.deversity.asynctest;

import java.lang.invoke.CallSite;
import java.lang.invoke.ConstantCallSite;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import org.apiguardian.api.API;
import org.apiguardian.api.API.Status;
import se.deversity.asynctest.diagnostics.VirtualThreadNativeCarrierHoldDetector;

/**
 * The agent feed of {@code VIRTUAL_THREAD_NATIVE_CARRIER_HOLD} (#2195): every native call a woven
 * class makes, timed on the virtual thread that makes it.
 *
 * <p>Two kinds of call reach here, both as a method handle wrapped by {@link #wrap}:
 * <ul>
 *   <li>an FFM downcall: the agent hands every {@code MethodHandle} a woven
 *       {@code Linker.downcallHandle} returns to {@link #downcall}, and the caller keeps the wrapped
 *       handle, so each call through it is timed wherever it is made;</li>
 *   <li>a JNI call: the agent turns a woven call to a {@code native} method into an
 *       {@code invokedynamic} whose bootstrap, {@link #nativeCall}, links the same method wrapped.</li>
 * </ul>
 * The wrapper enters before the call and exits in a {@code finally}, through
 * {@link MethodHandles#tryFinally}, so a native call that throws still ends its hold. Its type is
 * the target's, so {@code invokeExact} on a wrapped downcall handle still links.
 *
 * <p>On a platform thread, or outside a run, a call costs one {@code isVirtual()} check, and on a
 * virtual thread outside a run one context lookup more.
 *
 * @since 1.16.0
 */
@API(status = Status.INTERNAL, since = "1.16.0")
public final class AgentNativeHooks {

    private static final MethodHandle ENTER;
    private static final MethodHandle EXIT;

    static {
        try {
            MethodHandles.Lookup lookup = MethodHandles.lookup();
            MethodType named = MethodType.methodType(void.class, String.class);
            ENTER = lookup.findStatic(AgentNativeHooks.class, "enter", named);
            EXIT = lookup.findStatic(AgentNativeHooks.class, "exit", named);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private AgentNativeHooks() {
    }

    /**
     * {@return {@code handle}, timed as a native call}: called by the agent right after a woven
     * {@code Linker.downcallHandle} returns.
     *
     * @param handle the downcall handle the linker made
     * @param site   where the woven class made it, class, method and line, for the report
     */
    public static MethodHandle downcall(MethodHandle handle, String site) {
        return wrap(handle, "downcall made at " + site);
    }

    /**
     * Links a woven call to a native method: the bootstrap of the {@code invokedynamic} the agent
     * puts in its place.
     *
     * @param caller the woven class's lookup
     * @param name   the native method's name
     * @param type   the call's type: the method's own, after a receiver for an instance method
     * @param target the native method, resolved with the woven class's access
     * @param call   the method as the report names it
     * @return a call site that makes the call, timed
     */
    public static CallSite nativeCall(MethodHandles.Lookup caller, String name, MethodType type,
                                      MethodHandle target, String call) {
        return new ConstantCallSite(wrap(target.asType(type), call));
    }

    /**
     * Starts a native call's hold, on a virtual thread inside a run.
     *
     * @param call the native call, for the report
     */
    public static void enter(String call) {
        if (!Thread.currentThread().isVirtual()) {
            return;
        }
        VirtualThreadNativeCarrierHoldDetector detector =
                AsyncTestContext.currentVirtualThreadNativeCarrierHoldDetector();
        if (detector != null) {
            detector.recordNativeEnter(call);
        }
    }

    /**
     * Ends a native call's hold, whether the call returned or threw.
     *
     * @param call the native call its enter named
     */
    public static void exit(String call) {
        if (!Thread.currentThread().isVirtual()) {
            return;
        }
        VirtualThreadNativeCarrierHoldDetector detector =
                AsyncTestContext.currentVirtualThreadNativeCarrierHoldDetector();
        if (detector != null) {
            detector.recordNativeExit(call);
        }
    }

    /**
     * {@return {@code target}, with {@link #enter} before it and {@link #exit} after it, also when it
     * throws, and the same type}
     */
    static MethodHandle wrap(MethodHandle target, String call) {
        MethodType type = target.type();
        MethodHandle enter = MethodHandles.insertArguments(ENTER, 0, call);
        MethodHandle exit = MethodHandles.insertArguments(EXIT, 0, call);
        Class<?> returned = type.returnType();
        MethodHandle cleanup = returned == void.class
                ? MethodHandles.empty(type.insertParameterTypes(0, Throwable.class))
                : MethodHandles.dropArguments(
                        MethodHandles.dropArguments(MethodHandles.identity(returned), 0, Throwable.class),
                        2, type.parameterList());
        return MethodHandles.tryFinally(MethodHandles.foldArguments(target, enter),
                MethodHandles.foldArguments(cleanup, exit));
    }
}
