package se.deversity.asynctest.diagnostics;

import org.jspecify.annotations.Nullable;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;

/**
 * Reads a kotlinx {@code Job}'s state without a Kotlin dependency: through the public no-argument
 * {@code boolean isCancelled()} and {@code isActive()} its class has, found once per class.
 */
final class KotlinJobs {

    private static final ClassValue<Optional<Method>> IS_CANCELLED = getter("isCancelled");
    private static final ClassValue<Optional<Method>> IS_ACTIVE = getter("isActive");

    private KotlinJobs() {
    }

    /** {@return whether {@code job} says it is cancelled; {@code false} when it cannot say} */
    static boolean isCancelled(Object job) {
        return Boolean.TRUE.equals(read(IS_CANCELLED, job));
    }

    /** {@return whether {@code job} says it is active, or {@code null} when it cannot say} */
    static @Nullable Boolean isActive(Object job) {
        return read(IS_ACTIVE, job);
    }

    private static @Nullable Boolean read(ClassValue<Optional<Method>> getter, Object job) {
        Optional<Method> m = getter.get(job.getClass());
        if (m.isEmpty()) {
            return null;
        }
        try {
            return (Boolean) m.get().invoke(job);
        } catch (ReflectiveOperationException | IllegalArgumentException | ClassCastException ignored) {
            return null;
        }
    }

    private static ClassValue<Optional<Method>> getter(String name) {
        return new ClassValue<>() {
            @Override
            protected Optional<Method> computeValue(Class<?> type) {
                return Optional.ofNullable(publicBooleanGetter(type, name));
            }
        };
    }

    /**
     * The no-argument {@code boolean name()} that {@code type} has, declared by a public class or
     * interface so it can be called on an instance of a non-public subclass, such as kotlinx's
     * {@code StandaloneCoroutine}.
     */
    static @Nullable Method publicBooleanGetter(Class<?> type, String name) {
        Deque<Class<?>> todo = new ArrayDeque<>();
        Set<Class<?>> seen = new HashSet<>();
        todo.add(type);
        while (!todo.isEmpty()) {
            Class<?> c = todo.poll();
            if (!seen.add(c)) {
                continue;
            }
            if (Modifier.isPublic(c.getModifiers())) {
                try {
                    Method m = c.getMethod(name);
                    if (m.getReturnType() == boolean.class
                            && Modifier.isPublic(m.getDeclaringClass().getModifiers())) {
                        return m;
                    }
                } catch (NoSuchMethodException ignored) {
                    // look further up
                }
            }
            Class<?> sup = c.getSuperclass();
            if (sup != null) {
                todo.add(sup);
            }
            todo.addAll(Arrays.asList(c.getInterfaces()));
        }
        return null;
    }
}
