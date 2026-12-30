package se.deversity.asynctest.diagnostics;

import org.jspecify.annotations.Nullable;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Collection;
import java.util.Hashtable;
import java.util.Map;
import java.util.Set;
import java.util.Vector;

/**
 * Finds the collection behind one of the JDK's live views: what {@code Collections.unmodifiableList} wraps,
 * the list a {@code subList} is a part of, the map a {@code keySet} belongs to (#2323).
 *
 * <p>A view keeps it in a private field, which can be read while {@code java.util} is open to this library, as the
 * agent makes it under collection weaving. So a view made before the run, or in code nobody wove, is known as well.
 * Where the field cannot be read a view is its own backing collection, and nothing is said about it.
 */
final class LiveViews {

    /** The fields the views of {@code java.util} keep their collection in. */
    private static final Set<String> FIELDS = Set.of("c", "m", "root", "this$0", "base");

    /** A view of a view of a view; the JDK flattens most of them itself. */
    private static final int MAX_NESTED = 8;

    /** The field of a view class, or a holder of none for any other class. */
    private record Backing(@Nullable Field field) { }

    private static final ClassValue<Backing> BACKING = new ClassValue<>() {
        @Override
        protected Backing computeValue(Class<?> type) {
            for (Class<?> level = type; isView(level.getName()); level = level.getSuperclass()) {
                for (Field field : level.getDeclaredFields()) {
                    if (FIELDS.contains(field.getName()) && !Modifier.isStatic(field.getModifiers())
                            && (Collection.class.isAssignableFrom(field.getType())
                                    || Map.class.isAssignableFrom(field.getType()))) {
                        return new Backing(field);
                    }
                }
            }
            return new Backing(null);
        }
    };

    private LiveViews() { }

    /**
     * Whether a class of this name may be a view: one nested in a class of {@code java.util}, or a reversed one. The
     * wrappers of {@code Collections} that lock, and those that own the map they were given, are none.
     */
    private static boolean isView(String name) {
        if (!name.startsWith("java.util.") || name.indexOf('.', "java.util.".length()) >= 0) {
            return false;
        }
        return name.startsWith("java.util.ReverseOrder")
                || (name.indexOf('$') > 0 && !name.startsWith("java.util.Collections$Synchronized")
                        && !name.endsWith("SetFromMap") && !name.endsWith("AsLIFOQueue"));
    }

    /**
     * {@return the collection whose elements {@code used} shows, {@code used} itself when it is no view or cannot
     * be asked}
     *
     * @param used a collection or map
     */
    static Object backingOf(Object used) {
        Object at = used;
        for (int nested = 0; nested < MAX_NESTED; nested++) {
            Field field = BACKING.get(at.getClass()).field();
            Object behind = field == null ? null : read(field, at);
            if (behind == null) {
                break;
            }
            at = behind;
        }
        return at;
    }

    /** {@return the value of {@code field}, asked for access each time until it is given, since the agent may attach later} */
    private static @Nullable Object read(Field field, Object view) {
        try {
            return field.canAccess(view) || field.trySetAccessible() ? field.get(view) : null;
        } catch (IllegalAccessException | RuntimeException e) { // NOPMD - what cannot be read is no view
            return null;
        }
    }

    /** {@return whether {@code view} throws on every write, so a call that would change it changes nothing} */
    static boolean refusesWrites(Object view) {
        String name = view.getClass().getName();
        return name.startsWith("java.util.Collections$Unmodifiable") || name.startsWith("java.util.ImmutableCollections$");
    }

    /**
     * {@return whether each call on {@code backing} may be safe on its own} The concurrent and the synchronized
     * collections of the JDK lock where nothing is woven, and a class of the program's own may do as it likes.
     */
    static boolean mayGuardItself(Object backing) {
        String name = backing.getClass().getName();
        return backing.getClass().getClassLoader() != null || name.startsWith("java.util.concurrent.")
                || name.startsWith("java.util.Collections$Synchronized")
                || backing instanceof Vector || backing instanceof Hashtable;
    }

    /** {@return how a program gets a view of class {@code type}, such as {@code Collections.unmodifiableList}} */
    static String nameOf(Class<?> type) {
        String name = type.getSimpleName();
        String outer = type.getName().startsWith("java.util.Collections$") ? "Collections." : "";
        if (!outer.isEmpty()) {
            String method = name.replace("RandomAccess", "");
            return outer + Character.toLowerCase(method.charAt(0)) + method.substring(1);
        }
        if (name.endsWith("SubList")) {
            return "List.subList";
        }
        if (name.endsWith("KeySet")) {
            return "Map.keySet";
        }
        if (name.endsWith("Values")) {
            return "Map.values";
        }
        if (name.endsWith("EntrySet")) {
            return "Map.entrySet";
        }
        return name.isEmpty() ? "a view" : name;
    }
}
