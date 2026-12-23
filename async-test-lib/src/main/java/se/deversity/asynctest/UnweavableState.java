package se.deversity.asynctest;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;

/**
 * Whether a receiver's class inherits instance state from a class the weaver cannot see.
 *
 * <p>These hooks exist to stand in for fields inside {@code java.util}, where nothing is
 * woven. A receiver whose state lives entirely in weavable classes is already watched field by
 * field, so recording it here adds nothing when it is correct and invents a corruption risk
 * when it has no state at all: Guava's cache hands a stateless no-op {@code AbstractQueue} to
 * every lock-free read, and the corpus eval reported that as "write operations from 240
 * threads" on a class whose javadoc says it is safe for concurrent use. The walk stops at the
 * first bootstrap-loaded class, since that is where the weaver stops; {@code AbstractQueue},
 * {@code AbstractCollection} and {@code AbstractSet} declare no instance fields, so a subclass
 * of one of those is judged by its own fields, while {@code extends ArrayList} keeps being
 * recorded because the list's array is state the weaver will never see. A class that extends a
 * {@code java.util.concurrent} collection inherits state that collection guards itself, so it
 * is not recorded either: gRPC's {@code ThreadlessExecutor} extends
 * {@code ConcurrentLinkedQueue} and was reported (#1685). The JDK's empty and one-element collections
 * inherit fields and never change, and one instance serves the whole JVM (#2269).
 */
final class UnweavableState {

    private static final ClassValue<Boolean> INHERITS = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            if (type.getName().startsWith("java.util.Collections$Empty")
                    || type.getName().startsWith("java.util.Collections$Singleton")) {
                return Boolean.FALSE;
            }
            for (Class<?> current = type; current != null && current != Object.class;
                    current = current.getSuperclass()) {
                if (current.getClassLoader() != null) {
                    continue;
                }
                if (current.getName().startsWith("java.util.concurrent.")) {
                    return Boolean.FALSE;
                }
                for (Field field : current.getDeclaredFields()) {
                    if (!Modifier.isStatic(field.getModifiers())) {
                        return Boolean.TRUE;
                    }
                }
            }
            return Boolean.FALSE;
        }
    };

    private UnweavableState() { }

    /** {@return whether a collection of class {@code type} has state only the JDK's code touches} */
    static boolean isInheritedBy(Class<?> type) {
        return INHERITS.get(type);
    }
}
