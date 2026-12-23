package se.deversity.asynctest.diagnostics;

import org.jspecify.annotations.Nullable;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;

/**
 * What {@link ABAProblemDetector} asks about a value that left an atomic and came back: whether it can
 * carry state, which of its fields can have changed meanwhile, and where its links lead.
 */
final class SwappedValues {

    private SwappedValues() {
    }

    /** What a class's instances are, for {@link #canCarryState}. */
    private enum Shape {
        /** A JDK value or an enum constant: an A-B-A of it leaves nothing stale. */
        VALUE,
        /** It has a mutable field of its own, or is an array, or its fields cannot be read. */
        MUTABLE,
        /** Every instance field is final; whether it carries state is a question for its values. */
        FINAL
    }

    /**
     * Each class's {@link Shape} (#817). The JDK's value classes are listed rather than read: a
     * {@code String} or a {@code BigInteger} caches a hash or a magnitude in a non-final field
     * without being any less a value.
     */
    private static final ClassValue<Shape> SHAPE = new ClassValue<>() {
        @Override
        protected Shape computeValue(Class<?> type) {
            if (type.isArray()) {
                return Shape.MUTABLE;
            }
            // An enum constant with a body is an instance of an anonymous subclass, for which
            // isEnum() is false (#1600); it is still one object for the life of its class.
            if (Enum.class.isAssignableFrom(type) || type == String.class || type == Boolean.class || type == Character.class
                    || (Number.class.isAssignableFrom(type) && type.getName().startsWith("java."))) {
                return Shape.VALUE;
            }
            try {
                for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
                    for (Field field : c.getDeclaredFields()) {
                        int modifiers = field.getModifiers();
                        if (!Modifier.isStatic(modifiers) && !Modifier.isFinal(modifiers)) {
                            return Shape.MUTABLE;
                        }
                    }
                }
            } catch (LinkageError | SecurityException unreadable) {
                return Shape.MUTABLE; // its fields cannot be read, so it may have such a field
            }
            return Shape.FINAL;
        }
    };

    /** A class's reference fields opened for reading; {@code readable} is false when one could not be. */
    // A cache value, never compared or hashed.
    @SuppressWarnings("ArrayRecordComponent")
    record References(Field[] fields, boolean readable) {
        static final References UNREADABLE = new References(new Field[0], false);
    }

    /**
     * The reference fields of each class, final or not, opened for reading. A {@link Shape#FINAL}
     * class with one that cannot be opened counts as carrying state.
     */
    static final ClassValue<References> REFERENCE_FIELDS = new ClassValue<>() {
        @Override
        protected References computeValue(Class<?> type) {
            List<Field> references = new ArrayList<>();
            try {
                for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
                    for (Field field : c.getDeclaredFields()) {
                        if (Modifier.isStatic(field.getModifiers()) || field.getType().isPrimitive()) {
                            continue;
                        }
                        if (!field.trySetAccessible()) {
                            return References.UNREADABLE;
                        }
                        references.add(field);
                    }
                }
            } catch (LinkageError | RuntimeException unreadable) {
                return References.UNREADABLE;
            }
            return new References(references.toArray(new Field[0]), true);
        }
    };

    /**
     * The non-final instance fields of each class, opened for reading (#1325): the state of its
     * own an instance can have changed while it was away. Unreadable for an array, whose elements
     * are not fields, and for a class with a field that cannot be opened.
     */
    static final ClassValue<References> MUTABLE_FIELDS = new ClassValue<>() {
        @Override
        protected References computeValue(Class<?> type) {
            if (type.isArray()) {
                return References.UNREADABLE;
            }
            List<Field> mutable = new ArrayList<>();
            try {
                for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
                    for (Field field : c.getDeclaredFields()) {
                        int modifiers = field.getModifiers();
                        if (Modifier.isStatic(modifiers) || Modifier.isFinal(modifiers)) {
                            continue;
                        }
                        if (!field.trySetAccessible()) {
                            return References.UNREADABLE;
                        }
                        mutable.add(field);
                    }
                }
            } catch (LinkageError | RuntimeException unreadable) {
                return References.UNREADABLE;
            }
            return new References(mutable.toArray(new Field[0]), true);
        }
    };

    /** How many final fields deep {@link #canCarryState} follows a value; past it, a value is harmless. */
    private static final int REACH = 3;

    /** {@return whether an A-B-A of {@code value} can leave state behind it stale} */
    static boolean canCarryState(@Nullable Object value) {
        return carriesState(value, 0);
    }

    /** {@return whether {@code field} can link {@code node} to another of its kind, as {@code next} does} */
    static boolean linksKind(Field field, Object node) {
        return field.getType() != Object.class && field.getType().isInstance(node);
    }

    /** How many nodes {@link #leadsTo} follows. */
    private static final int BATCH = 8;

    /**
     * {@return whether following one linking field from {@code update} reaches {@code expected}
     * within {@value #BATCH} nodes} The {@code next} of a pushed node holds the head it was pushed
     * over, and the last of several nodes pushed at once does. Called before a slot's lock is
     * taken, for the reason {@link #canCarryState} is.
     */
    @SuppressWarnings("ReferenceEquality") // a field that names another object names it by identity
    static boolean leadsTo(@Nullable Object update, @Nullable Object expected) {
        if (update == null || expected == null || update == expected) { // NOPMD CompareObjectsWithEquals - identity
            return false;
        }
        try {
            for (Field field : REFERENCE_FIELDS.get(update.getClass()).fields()) {
                if (!linksKind(field, expected)) {
                    continue;
                }
                Object node = update;
                for (int i = 0; i < BATCH && field.getDeclaringClass().isInstance(node); i++) {
                    node = field.get(node);
                    if (node == expected) { // NOPMD CompareObjectsWithEquals - identity
                        return true;
                    }
                }
            }
        } catch (IllegalAccessException | RuntimeException unreadable) {
            return false;
        }
        return false;
    }

    /** {@return whether a field of {@code node} holds {@code target}, which is not {@code null}} */
    @SuppressWarnings("ReferenceEquality") // a field that names another object names it by identity
    static boolean holds(Object node, @Nullable Object target) throws IllegalAccessException {
        if (target == null) {
            return false;
        }
        for (Field field : REFERENCE_FIELDS.get(node.getClass()).fields()) {
            if (field.get(node) == target) { // NOPMD CompareObjectsWithEquals - identity
                return true;
            }
        }
        return false;
    }

    private static boolean carriesState(@Nullable Object value, int depth) {
        if (value == null) {
            return false;
        }
        Shape shape = SHAPE.get(value.getClass());
        if (shape != Shape.FINAL) {
            return shape == Shape.MUTABLE;
        }
        if (depth >= REACH) {
            return false;
        }
        References references = REFERENCE_FIELDS.get(value.getClass());
        if (!references.readable()) {
            return true; // a field that cannot be read may reach anything
        }
        for (Field field : references.fields()) {
            try {
                if (carriesState(field.get(value), depth + 1)) {
                    return true;
                }
            } catch (IllegalAccessException | RuntimeException unreadable) {
                return true;
            }
        }
        return false;
    }
}
