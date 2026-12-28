package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Exchanger;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Phaser;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.concurrent.locks.StampedLock;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A detector tells the objects it is given apart by reference, and never calls their {@code hashCode} or {@code equals}: that
 * would run the program's code where the program did not, and make one of two that are equal (#2295).
 *
 * <p>Each {@code register...} and {@code record...} method of each detector is called with objects that keep a note of who
 * asked, and then the detector is asked for its report.
 */
class DetectorsAskNoObjectWhoItIsTest {

    /** What compares the values it is given, not the objects that hold them, and so asks each whether it equals another. */
    private static final Set<String> VALUES = Set.of(
            // Whether the value an atomic holds is the one it held before.
            "ABAProblemDetector.sameValue", "ABAProblemDetector$ValueChange.isSameValue",
            // Whether a supplier that ran twice made the same thing twice.
            "LazyConstantMisuseDetector.noteComputeEnd",
            // How many values the threads of a round saw in one field.
            "VisibilityMonitor.analyzeVisibility",
            // Prints an object with its toString(), which asks for the hash where it is Object's.
            "UnnamedLabels.textOf");

    /** Who asked, by the nearest class and method of the library. */
    private static final Set<String> ASKED = ConcurrentHashMap.newKeySet();

    private static int asked() {
        ASKED.add(StackWalker.getInstance().walk(frames -> frames
                .filter(frame -> frame.getClassName().startsWith("se.deversity.asynctest.")
                        && !frame.getClassName().startsWith(DetectorsAskNoObjectWhoItIsTest.class.getName()))
                .map(frame -> frame.getClassName().replaceAll(".*\\.", "") + "." + frame.getMethodName())
                .findFirst().orElse("nobody of ours")));
        return 1;
    }

    private static final class Latch extends CountDownLatch {
        Latch() {
            super(2);
        }

        @Override
        public int hashCode() {
            return asked();
        }

        @Override
        public boolean equals(Object other) {
            return asked() == 0;
        }
    }

    private static final class Barrier extends CyclicBarrier {
        Barrier() {
            super(2);
        }

        @Override
        public int hashCode() {
            return asked();
        }

        @Override
        public boolean equals(Object other) {
            return asked() == 0;
        }
    }

    private static final class Swap extends Exchanger<Object> {
        @Override
        public int hashCode() {
            return asked();
        }

        @Override
        public boolean equals(Object other) {
            return asked() == 0;
        }
    }

    private static final class Forks extends ForkJoinPool {
        Forks() {
            super(1);
        }

        @Override
        public int hashCode() {
            return asked();
        }

        @Override
        public boolean equals(Object other) {
            return asked() == 0;
        }
    }

    private static final class Meeting extends Phaser {
        Meeting() {
            super(2);
        }

        @Override
        public int hashCode() {
            return asked();
        }

        @Override
        public boolean equals(Object other) {
            return asked() == 0;
        }
    }

    private static final class Lock extends ReentrantLock {
        @Override
        public int hashCode() {
            return asked();
        }

        @Override
        public boolean equals(Object other) {
            return asked() == 0;
        }
    }

    private static final class ReadWrite extends ReentrantReadWriteLock {
        @Override
        public int hashCode() {
            return asked();
        }

        @Override
        public boolean equals(Object other) {
            return asked() == 0;
        }
    }

    private static final class Stamped extends StampedLock {
        @Override
        public int hashCode() {
            return asked();
        }

        @Override
        public boolean equals(Object other) {
            return asked() == 0;
        }
    }

    private static final class Permits extends Semaphore {
        Permits() {
            super(1);
        }

        @Override
        public int hashCode() {
            return asked();
        }

        @Override
        public boolean equals(Object other) {
            return asked() == 0;
        }
    }

    private static final class Pool extends ScheduledThreadPoolExecutor {
        Pool() {
            super(1);
        }

        @Override
        public int hashCode() {
            return asked();
        }

        @Override
        public boolean equals(Object other) {
            return asked() == 0;
        }
    }

    private static final class Factory implements ThreadFactory {
        @Override
        public Thread newThread(Runnable work) {
            return new Thread(work);
        }

        @Override
        public int hashCode() {
            return asked();
        }

        @Override
        public boolean equals(Object other) {
            return asked() == 0;
        }
    }

    private static final class Task extends FutureTask<Object> {
        Task() {
            super(Object::new);
        }

        @Override
        public int hashCode() {
            return asked();
        }

        @Override
        public boolean equals(Object other) {
            return asked() == 0;
        }
    }

    private static final class Worker extends Thread {
        @Override
        public int hashCode() {
            return asked();
        }

        @Override
        public boolean equals(Object other) {
            return asked() == 0;
        }
    }

    private static final class Thing {
        @Override
        public int hashCode() {
            return asked();
        }

        @Override
        public boolean equals(Object other) {
            return asked() == 0;
        }
    }

    @Test
    @DisplayName("no detector asks an object it is given for its hashCode, or whether it equals another")
    void nobodyAsks() throws ReflectiveOperationException {
        ASKED.clear();
        Pool pool = new Pool();
        Forks forks = new Forks();
        List<Object> subjects = List.of(new Latch(), new Barrier(), new Swap(), forks, new Meeting(), new Lock(), new ReadWrite(),
                new Stamped(), new Permits(), pool, new Factory(), new Task(), new Worker(), new Thing());
        ASKED.clear(); // a class may ask itself while it is made
        int called = 0;
        Map<String, Throwable> threw = new LinkedHashMap<>();
        try {
            for (Class<?> type : detectors()) {
                Object detector = made(type);
                if (detector == null) {
                    continue;
                }
                for (Method method : recording(type)) {
                    for (Object subject : subjects) {
                        Object[] arguments = arguments(method, subject);
                        if (arguments == null) {
                            continue;
                        }
                        called++;
                        try {
                            method.invoke(detector, arguments);
                        } catch (InvocationTargetException e) {
                            threw.put(type.getSimpleName() + "." + method.getName(), e.getCause());
                        }
                    }
                }
                report(type, detector);
            }
        } finally {
            pool.shutdownNow();
            forks.shutdownNow();
        }
        assertTrue(called > 1_000, "only " + called + " calls were made; the scan no longer finds the methods");
        assertEquals(new TreeSet<>(VALUES), new TreeSet<>(ASKED),
                "who asked; key by IdentityKey or IdentityMap instead, unless it compares values. Threw: " + threw);
    }

    /** {@return the types of the detectors the registry has} */
    private static List<Class<?>> detectors() throws ClassNotFoundException {
        return Stream.of(Class.forName("se.deversity.asynctest.DetectorRegistry").getDeclaredFields())
                .<Class<?>>map(field -> field.getType())
                .filter(type -> type.getPackage() == DetectorsAskNoObjectWhoItIsTest.class.getPackage())
                .distinct().sorted(Comparator.comparing(Class::getName)).toList();
    }

    private static Object made(Class<?> type) throws ReflectiveOperationException {
        for (Constructor<?> constructor : type.getDeclaredConstructors()) {
            if (constructor.getParameterCount() == 0) {
                constructor.setAccessible(true);
                return constructor.newInstance();
            }
        }
        return null;
    }

    private static List<Method> recording(Class<?> type) {
        return Arrays.stream(type.getMethods())
                .filter(method -> !Modifier.isStatic(method.getModifiers()) && method.getParameterCount() > 0)
                .filter(method -> method.getName().startsWith("register") || method.getName().startsWith("record"))
                .sorted(Comparator.comparing(Method::getName).reversed().thenComparing(Method::toString)) // register first
                .toList();
    }

    /** {@return arguments of which each is {@code subject} where that fits, or null when it fits nowhere} */
    private static Object[] arguments(Method method, Object subject) {
        Class<?>[] types = method.getParameterTypes();
        Object[] arguments = new Object[types.length];
        boolean fits = false;
        for (int i = 0; i < types.length; i++) {
            if (types[i].isInstance(subject) && types[i] != String.class) {
                arguments[i] = subject;
                fits = true;
            } else {
                arguments[i] = plain(types[i]);
            }
        }
        return fits ? arguments : null;
    }

    private static Object plain(Class<?> type) {
        if (type == String.class) {
            return "x";
        } else if (type == boolean.class) {
            return true;
        } else if (type == int.class) {
            return 1;
        } else if (type == long.class) {
            return 1L;
        } else if (type == double.class) {
            return 1.0;
        } else if (type == Thread.class) {
            return Thread.currentThread();
        } else if (type == Throwable.class) {
            return new IllegalStateException("x");
        } else if (type == Object.class) {
            return new Thing();
        } else if (type == Class.class) {
            return Thing.class;
        }
        return null;
    }

    private static void report(Class<?> type, Object detector) throws ReflectiveOperationException {
        for (Method method : type.getMethods()) {
            if (method.getParameterCount() == 0 && method.getName().startsWith("analyze")) {
                try {
                    String.valueOf(method.invoke(detector));
                } catch (InvocationTargetException e) {
                    throw new AssertionError(type.getSimpleName() + "." + method.getName(), e.getCause());
                }
            }
        }
    }
}
