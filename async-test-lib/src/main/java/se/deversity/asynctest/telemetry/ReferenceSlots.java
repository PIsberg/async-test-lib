package se.deversity.asynctest.telemetry;

import org.jspecify.annotations.Nullable;

import se.deversity.asynctest.diagnostics.WeakInstances;

import java.lang.constant.ClassDesc;
import java.lang.constant.ConstantDesc;
import java.lang.constant.ConstantDescs;
import java.lang.constant.DirectMethodHandleDesc;
import java.lang.invoke.VarHandle;
import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.ByteBuffer;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReferenceFieldUpdater;

/**
 * Names the reference slots the happens-before model keeps a volatile clock for, other than an
 * {@code AtomicReference}'s own value (#741): the field an {@code AtomicReferenceFieldUpdater} or a
 * {@code VarHandle} reaches, and an array element's index.
 *
 * <p>A field is named {@code declaringClass.field}, the name the weaver gives a direct access to it
 * (#813), so a store through an updater and a read through the field meet on one clock. A slot
 * whose field cannot be told keeps no clock: its accesses stay unordered, which can report an
 * access and never hide one.
 */
final class ReferenceSlots {

    /**
     * The JDK's one {@code AtomicReferenceFieldUpdater} implementation, the only shape read.
     * {@code JdkUpdaterShapeCanaryTest} fails the build on a JDK where it, or the members
     * {@link #describe(AtomicReferenceFieldUpdater)} reads, change shape.
     */
    static final String UPDATER_IMPL =
            "java.util.concurrent.atomic.AtomicReferenceFieldUpdater$AtomicReferenceFieldUpdaterImpl";

    /** Which field each updater or handle reaches; the empty string for one that cannot say. */
    private static final Map<Object, String> FIELDS = new ConcurrentHashMap<>();

    /** What type the field of each updater in {@link #FIELDS} has, where that names one. */
    private static final Map<Object, Class<?>> TYPES = new ConcurrentHashMap<>();

    /** Whether each handle reaches its slot directly ({@link #isDirect}), for as long as the program keeps it. */
    private static final WeakInstances<Boolean> DIRECT = new WeakInstances<>();

    /** Element names handed out without allocating, for the indexes most arrays stay within. */
    private static final String[] ELEMENTS = new String[256];

    static {
        for (int i = 0; i < ELEMENTS.length; i++) {
            ELEMENTS[i] = Integer.toString(i);
        }
    }

    private ReferenceSlots() {
    }

    /** {@return the name an array element's clock is kept under: its index} */
    static String element(int index) {
        return index >= 0 && index < ELEMENTS.length ? ELEMENTS[index] : Integer.toString(index);
    }

    /**
     * How the JDK names the classes of the handles that {@code byteArrayViewVarHandle} and {@code byteBufferViewVarHandle}
     * make, from 21 to 27. One that computes its index from the program's is of another class.
     */
    private static final String VIEW_HANDLES = "java.lang.invoke.VarHandleByteArrayAs";

    /**
     * {@return the name of the number that {@code handle} reaches {@code index} bytes into {@code bytes}, or {@code null} if it
     * is no such view of a {@code byte[]} or a {@code ByteBuffer}} It goes with {@link #memoryOf} (#2296).
     */
    static @Nullable String viewed(VarHandle handle, Object bytes, int index) {
        if (!handle.getClass().getName().startsWith(VIEW_HANDLES)) {
            return null;
        }
        return element(bytes instanceof ByteBuffer buffer && buffer.hasArray() ? buffer.arrayOffset() + index : index);
    }

    /**
     * {@return what an index into {@code holder} counts from} The array behind a buffer that has one, so that two buffers
     * over the same array share their slots. Two over the same memory outside the heap do not: neither says where it is.
     */
    static @Nullable Object memoryOf(@Nullable Object holder) {
        return holder instanceof ByteBuffer buffer && buffer.hasArray() ? buffer.array() : holder;
    }

    /** {@return the field {@code updater} reaches, as {@code declaringClass.field}, or {@code null}} */
    static @Nullable String fieldOf(AtomicReferenceFieldUpdater<?, ?> updater) {
        String field = FIELDS.get(updater);
        if (field == null) {
            field = describe(updater);
            FIELDS.put(updater, field);
        }
        return field.isEmpty() ? null : field;
    }

    /** {@return the type of the field {@code updater} reaches, or {@code null} when {@link #fieldOf} names none} */
    static @Nullable Class<?> typeOf(AtomicReferenceFieldUpdater<?, ?> updater) {
        return fieldOf(updater) == null ? null : TYPES.get(updater);
    }

    /** {@return the instance field {@code handle} reaches, as {@code declaringClass.field}, or {@code null}} */
    static @Nullable String fieldOf(VarHandle handle) {
        String field = FIELDS.get(handle);
        if (field == null) {
            field = describe(handle);
            FIELDS.put(handle, field);
        }
        return field.isEmpty() ? null : field;
    }

    /** Which static field each handle reaches; {@link #NO_STATIC_FIELD} for one that cannot say. */
    private static final WeakInstances<StaticField> STATIC_FIELDS = new WeakInstances<>();

    private static final StaticField NO_STATIC_FIELD = new StaticField(new WeakReference<>(null), "", null);

    /** Stands for the bootstrap loader, which is {@code null}. */
    private static final Object BOOTSTRAP = new Object();

    /**
     * A static field as the weaver names a direct access to it: the class that declares it, and its full name, which is
     * empty for one that is not known.
     *
     * @param notFoundBy the loaders that did not find the class, when another one may
     */
    record StaticField(WeakReference<Class<?>> declaring, String name, @Nullable WeakInstances<Boolean> notFoundBy) {

        /** {@return whether it is worth asking {@code loader}} Each is asked once: it may be the program's. */
        private boolean isUnknownTo(@Nullable ClassLoader loader) {
            return notFoundBy != null && notFoundBy.get(loader == null ? BOOTSTRAP : loader) == null;
        }

        @Nullable Class<?> owner() {
            return declaring.get();
        }
    }

    /**
     * {@return the static field {@code handle} reaches, or {@code null}}
     *
     * @param loader finds the declaring class, of which the handle gives the name alone
     */
    static @Nullable StaticField staticFieldOf(VarHandle handle, @Nullable ClassLoader loader) {
        StaticField field = STATIC_FIELDS.get(handle);
        if (field == null || field.isUnknownTo(loader)) {
            field = describeStatic(handle, loader, field == null ? null : field.notFoundBy());
            STATIC_FIELDS.put(handle, field);
        }
        return field.name().isEmpty() ? null : field;
    }

    private static StaticField describeStatic(VarHandle handle, @Nullable ClassLoader loader, @Nullable WeakInstances<Boolean> before) {
        String name = handle.coordinateTypes().isEmpty() ? nameOf(handle, ConstantDescs.BSM_VARHANDLE_STATIC_FIELD) : "";
        if (name.isEmpty()) {
            return NO_STATIC_FIELD;
        }
        try {
            return new StaticField(new WeakReference<>(Class.forName(name.substring(0, name.lastIndexOf('.')), false, loader)), name, null);
        } catch (Throwable e) { // NOPMD - the loader may be the program's, and throw what it likes: the program did not ask it
            WeakInstances<Boolean> notFoundBy = before == null ? new WeakInstances<>() : before;
            notFoundBy.put(loader == null ? BOOTSTRAP : loader, true);
            return new StaticField(new WeakReference<>(null), "", notFoundBy);
        }
    }

    /**
     * {@return whether {@code handle} reaches a field or an array element directly, so that a read through it returns
     * the very object a swap through it compares}
     *
     * <p>Only such a handle can describe itself. One that converts what it reads, or that has a coordinate bound,
     * says nothing, and neither do some direct ones: what they swap is then ordered as far as the swap itself tells.
     */
    static boolean isDirect(VarHandle handle) {
        Boolean direct = DIRECT.get(handle);
        return direct != null ? direct : DIRECT.computeIfAbsent(handle, () -> describesItself(handle));
    }

    private static boolean describesItself(VarHandle handle) {
        try {
            return handle.describeConstable().isPresent();
        } catch (RuntimeException | InternalError | LinkageError e) { // NOPMD - as in describe(VarHandle)
            return false;
        }
    }

    /**
     * {@return {@code declaringClass.field} for a direct instance-field handle of any type, else ""}
     *
     * <p>Its nominal descriptor names the field and the class it was looked up in. An adapted
     * handle, a static field, an array element or a hidden class describes itself as nothing.
     */
    static String describe(VarHandle handle) {
        return handle.coordinateTypes().size() == 1 ? nameOf(handle, ConstantDescs.BSM_VARHANDLE_FIELD) : "";
    }

    /** {@return {@code declaringClass.field} for a handle its descriptor would make with {@code kind}, else ""} */
    private static String nameOf(VarHandle handle, DirectMethodHandleDesc kind) {
        try {
            Optional<VarHandle.VarHandleDesc> described = handle.describeConstable();
            if (described.isEmpty() || !kind.equals(described.get().bootstrapMethod())) {
                return "";
            }
            VarHandle.VarHandleDesc desc = described.get();
            ConstantDesc declaring = desc.bootstrapArgsList().get(0);
            if (!(declaring instanceof ClassDesc type) || !type.isClassOrInterface()) {
                return "";
            }
            String descriptor = type.descriptorString();
            return descriptor.substring(1, descriptor.length() - 1).replace('/', '.')
                    + '.' + desc.constantName();
        } catch (RuntimeException | InternalError | LinkageError e) { // NOPMD - an undescribable handle is only an unresolved one
            // describeConstable() throws InternalError, an Error, for a handle on an inherited
            // field on JDK 21 and 25 (Disruptor's Sequence); uncaught it killed the woven thread (#1979).
            // It lists the fields of the class to find its own, which is a NoClassDefFoundError when any
            // of them has a type that is not on the class path.
            return "";
        }
    }

    /**
     * {@return {@code targetClass.field} for the field {@code updater} really reaches, else ""}
     *
     * <p>Read from the JDK's implementation, as {@code SpinLocks} reads an int updater (#659): its
     * target class and field offset, matched against an updater made here for each volatile
     * reference field of that class. Needs {@code java.util.concurrent.atomic} open to this module,
     * which the agent arranges with {@code fields=true}; otherwise "" and the slot keeps no clock.
     */
    @SuppressWarnings("ReferenceEquality")
    private static String describe(AtomicReferenceFieldUpdater<?, ?> updater) {
        try {
            Class<?> impl = updater.getClass();
            if (!UPDATER_IMPL.equals(impl.getName()) || impl.getClassLoader() != null) {
                return "";
            }
            Field offsetField = impl.getDeclaredField(SpinLocks.UPDATER_OFFSET);
            Field targetField = impl.getDeclaredField(SpinLocks.UPDATER_TARGET);
            Constructor<?> make = impl.getDeclaredConstructor(Class.class, Class.class, String.class, Class.class);
            if (!offsetField.trySetAccessible() || !targetField.trySetAccessible()
                    || !make.trySetAccessible()) {
                return "";
            }
            long offset = offsetField.getLong(updater);
            Class<?> target = (Class<?>) targetField.get(updater);
            Field found = null;
            for (Field candidate : target.getDeclaredFields()) {
                int modifiers = candidate.getModifiers();
                if (candidate.getType().isPrimitive() || !Modifier.isVolatile(modifiers)
                        || Modifier.isStatic(modifiers)) {
                    continue;
                }
                Object twin = make.newInstance(target, candidate.getType(), candidate.getName(), target);
                if (offsetField.getLong(twin) == offset) {
                    if (found != null) {
                        return "";
                    }
                    found = candidate;
                }
            }
            if (found == null) {
                return "";
            }
            TYPES.put(updater, found.getType());
            return target.getName() + '.' + found.getName();
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) { // NOPMD - unresolved is the safe answer
            return "";
        }
    }
}
