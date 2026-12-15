package se.deversity.asynctest;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.concurrent.CancellationException;

/**
 * Calls kotlinx {@code FlowCollector.emit}, {@code SendChannel.send} and {@code close}, and
 * {@code ReceiveChannel.receive} and {@code cancel} for the woven hooks (#2194), without the library
 * depending on Kotlin.
 *
 * <p>As in {@link KotlinMutexes}, every handle is bound through the class loader of the kotlinx
 * interface the receiver implements, found on the receiver's own class, so it is the kotlinx the call
 * site linked against. The weaver substitutes a call only where the call site's descriptor is the one
 * bound here, so the handles always resolve.
 */
final class KotlinChannels {

    static final String FLOW_COLLECTOR = "kotlinx.coroutines.flow.FlowCollector";
    static final String SEND_CHANNEL = "kotlinx.coroutines.channels.SendChannel";
    static final String RECEIVE_CHANNEL = "kotlinx.coroutines.channels.ReceiveChannel";
    private static final String CONTINUATION = "kotlin.coroutines.Continuation";

    private static final ClassValue<MethodHandle> EMITS = new ClassValue<>() {
        @Override
        protected MethodHandle computeValue(Class<?> type) {
            Class<?> collector = implemented(type, FLOW_COLLECTOR);
            try {
                return MethodHandles.publicLookup().findVirtual(collector, "emit",
                                MethodType.methodType(Object.class, Object.class, continuation(collector)))
                        .asType(MethodType.genericMethodType(3));
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("cannot bind " + FLOW_COLLECTOR + " on " + type.getName(), e);
            }
        }
    };

    private static final ClassValue<Sending> SENDS = new ClassValue<>() {
        @Override
        protected Sending computeValue(Class<?> type) {
            Class<?> channel = implemented(type, SEND_CHANNEL);
            try {
                MethodHandles.Lookup lookup = MethodHandles.publicLookup();
                return new Sending(
                        lookup.findVirtual(channel, "send",
                                        MethodType.methodType(Object.class, Object.class, continuation(channel)))
                                .asType(MethodType.genericMethodType(3)),
                        lookup.findVirtual(channel, "close", MethodType.methodType(boolean.class, Throwable.class))
                                .asType(MethodType.methodType(boolean.class, Object.class, Object.class)),
                        lookup.findStatic(channel, "close$default", MethodType.methodType(boolean.class,
                                        channel, Throwable.class, int.class, Object.class))
                                .asType(MethodType.methodType(boolean.class,
                                        Object.class, Object.class, int.class, Object.class)));
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("cannot bind " + SEND_CHANNEL + " on " + type.getName(), e);
            }
        }
    };

    private static final ClassValue<Receiving> RECEIVES = new ClassValue<>() {
        @Override
        protected Receiving computeValue(Class<?> type) {
            Class<?> channel = implemented(type, RECEIVE_CHANNEL);
            try {
                MethodHandles.Lookup lookup = MethodHandles.publicLookup();
                return new Receiving(
                        lookup.findVirtual(channel, "receive",
                                        MethodType.methodType(Object.class, continuation(channel)))
                                .asType(MethodType.genericMethodType(2)),
                        lookup.findVirtual(channel, "cancel",
                                        MethodType.methodType(void.class, CancellationException.class))
                                .asType(MethodType.methodType(void.class, Object.class, Object.class)),
                        lookup.findStatic(channel, "cancel$default", MethodType.methodType(void.class,
                                        channel, CancellationException.class, int.class, Object.class))
                                .asType(MethodType.methodType(void.class,
                                        Object.class, Object.class, int.class, Object.class)));
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("cannot bind " + RECEIVE_CHANNEL + " on " + type.getName(), e);
            }
        }
    };

    private KotlinChannels() {
    }

    /**
     * {@code SendChannel.send} as {@code (Object, Object, Object)Object}, {@code close} as
     * {@code (Object, Object)boolean} and {@code close$default} as {@code (Object, Object, int, Object)boolean}.
     */
    record Sending(MethodHandle send, MethodHandle close, MethodHandle closeDefault) {
    }

    /**
     * {@code ReceiveChannel.receive} as {@code (Object, Object)Object}, {@code cancel} as
     * {@code (Object, Object)void} and {@code cancel$default} as {@code (Object, Object, int, Object)void}.
     */
    record Receiving(MethodHandle receive, MethodHandle cancel, MethodHandle cancelDefault) {
    }

    /** {@return {@code FlowCollector.emit} for the collector's class} */
    static MethodHandle emit(Object collector) {
        return EMITS.get(collector.getClass());
    }

    /** {@return the {@code SendChannel} handles for the channel's class} */
    static Sending sending(Object channel) {
        return SENDS.get(channel.getClass());
    }

    /** {@return the {@code ReceiveChannel} handles for the channel's class} */
    static Receiving receiving(Object channel) {
        return RECEIVES.get(channel.getClass());
    }

    private static Class<?> implemented(Class<?> type, String name) {
        Class<?> found = KotlinMutexes.interfaceNamed(type, name);
        if (found == null) {
            throw new IllegalStateException(type.getName() + " does not implement " + name);
        }
        return found;
    }

    private static Class<?> continuation(Class<?> kotlinx) throws ClassNotFoundException {
        return Class.forName(CONTINUATION, false, kotlinx.getClassLoader());
    }
}
