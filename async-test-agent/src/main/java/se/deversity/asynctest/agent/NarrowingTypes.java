package se.deversity.asynctest.agent;

import java.lang.reflect.Method;
import java.nio.MappedByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.PrimitiveIterator;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentNavigableMap;
import java.util.concurrent.DelayQueue;
import java.util.concurrent.ForkJoinPool;

/**
 * JDK types that declare a method of a {@link CollectionAccessWeaver} table with narrower types, as
 * {@code ForkJoinPool.submit} does, which returns a {@code ForkJoinTask}. A call on a variable of such a type has a
 * descriptor of its own, which no row for the supertype matches.
 */
final class NarrowingTypes {

    /** Only types whose hooks return what the call returned: the answer is cast. {@code NarrowedCallsTest} looks for others. */
    private static final List<Class<?>> TYPES = withThoseOfOtherModules(List.of(
            ForkJoinPool.class,
            DelayQueue.class,
            ConcurrentHashMap.class,
            ConcurrentNavigableMap.class,
            MappedByteBuffer.class,
            PrimitiveIterator.OfInt.class,
            PrimitiveIterator.OfLong.class,
            PrimitiveIterator.OfDouble.class));

    private NarrowingTypes() {
    }

    /** {@return {@code types}, and the ones of modules that a runtime image may lack, where they are there} */
    private static List<Class<?>> withThoseOfOtherModules(List<Class<?>> types) {
        List<Class<?>> all = new ArrayList<>(types);
        httpHeaders().ifPresent(all::add);
        return List.copyOf(all);
    }

    /** {@return the headers of the JDK's HTTP server, empty in a runtime image without {@code jdk.httpserver}, where nothing calls them} */
    static Optional<Class<?>> httpHeaders() {
        try {
            return Optional.of(Class.forName("com.sun.net.httpserver.Headers", false, ClassLoader.getPlatformClassLoader()));
        } catch (ClassNotFoundException e) {
            return Optional.empty();
        }
    }

    /**
     * {@return the methods that override {@code method} of {@code declaredBy} with a narrower parameter or return type,
     * at most one for each of the types}
     *
     * @param declaredBy the type a row names
     * @param method     the row's method
     * @param parameters its parameter types
     */
    static List<Method> narrowed(Class<?> declaredBy, String method, Class<?>[] parameters) {
        List<Method> found = new ArrayList<>();
        for (Class<?> type : TYPES) {
            if (type != declaredBy && declaredBy.isAssignableFrom(type)) {
                Method narrower = narrowedBy(type, declaredBy, method, parameters);
                if (narrower != null) {
                    found.add(narrower);
                }
            }
        }
        return found;
    }

    /** With a narrower parameter a method overrides through a bridge that has the row's own. */
    private static @org.jspecify.annotations.Nullable Method narrowedBy(Class<?> type, Class<?> declaredBy, String name,
                                                                         Class<?>[] parameters) {
        boolean bridged = false;
        Method narrower = null;
        for (Method method : type.getDeclaredMethods()) {
            if (!method.getName().equals(name)) {
                continue;
            }
            boolean same = Arrays.equals(method.getParameterTypes(), parameters);
            if (method.isBridge()) {
                bridged |= same;
            } else if (same) {
                return returnsWhatItDoesIn(declaredBy, method) ? null : method;
            } else if (takesNarrower(method.getParameterTypes(), parameters)) {
                narrower = method;
            }
        }
        return bridged ? narrower : null;
    }

    private static boolean returnsWhatItDoesIn(Class<?> declaredBy, Method override) {
        try {
            return declaredBy.getMethod(override.getName(), override.getParameterTypes()).getReturnType() == override.getReturnType();
        } catch (NoSuchMethodException e) {
            return true; // not there on this JDK, which building the table says better
        }
    }

    private static boolean takesNarrower(Class<?>[] narrower, Class<?>[] wider) {
        if (narrower.length != wider.length) {
            return false;
        }
        for (int i = 0; i < wider.length; i++) {
            if (!wider[i].isAssignableFrom(narrower[i])) {
                return false;
            }
        }
        return true;
    }
}
