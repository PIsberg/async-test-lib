package se.deversity.asynctest.diagnostics;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.Stack;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.Vector;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.ConcurrentSkipListSet;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.function.IntFunction;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.jspecify.annotations.Nullable;

import se.deversity.asynctest.AgentCollectionHooks;
import se.deversity.asynctest.AsyncTestConfig;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.telemetry.Perturbation;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every hook that stands in for a call on a collection tells {@code SharedCollectionDetector} about that call, once, and
 * as the read or the write it is (#2333).
 *
 * <p>A hook that lost its record still delegates, so every test of what it returns passes, and two threads in one
 * {@code TreeMap} through that method are no longer reported. One that records a write as a read hides the same race
 * whenever the other thread only reads. {@code AgentCollectionHooks} is to be split by domain, which moves each of these
 * calls, so this calls every hook there is instead of a chosen few.
 */
class EveryCollectionHookRecordsTest {

    /** The hooks whose call can change the collection. Every other one only reads it. */
    private static final Set<String> WRITES = Set.of(
            "bitSetAnd", "bitSetAndNot", "bitSetClear", "bitSetFlip", "bitSetOr", "bitSetSet", "bitSetXor",
            "collectionAdd", "collectionAddAll", "collectionClear", "collectionRemove", "collectionRemoveIf",
            "collectionsSort", "dequeAddFirst", "dequeAddLast", "dequeOfferFirst", "dequeOfferLast", "dequePollFirst",
            "dequePollLast", "dequePop", "dequePush", "dequeRemoveFirst", "dequeRemoveLast", "enumMapPut", "listAddAt",
            "listRemoveAt", "listReplaceAll", "listSet", "listSort", "mapClear", "mapCompute", "mapComputeIfAbsent",
            "mapComputeIfPresent", "mapMerge", "mapPut", "mapPutAll", "mapPutIfAbsent", "mapRemove", "mapReplace",
            "mapReplaceAll", "navigablePollFirstEntry", "navigablePollLastEntry", "navigableSetPollFirst",
            "navigableSetPollLast", "queueOffer", "queuePoll", "queuePollUnchecked", "queueRemove");

    /**
     * Hooks that leave the shared collection detector out: the ones that hand out a view, which reads nothing until the
     * program walks it, and the checks that name no key, which are judged with the act that follows them (#1249).
     */
    private static final Set<String> NOT_RECORDED = Set.of("mapEntrySet", "mapIsEmpty", "mapKeySet", "mapSize", "mapValues");

    @Test
    @DisplayName("every hook records its call on a plain collection, as the read or the write it is")
    void everyHookRecordsItsCall() throws ReflectiveOperationException {
        List<String> wrong = new ArrayList<>();
        int checked = 0;
        for (Method hook : hooks()) {
            Object receiver = firstOf(hook.getParameterTypes()[0], plain());
            if (receiver == null) {
                continue; // the class that declares the call synchronizes itself
            }
            checked++;
            String expected = NOT_RECORDED.contains(hook.getName()) ? "nothing"
                    : WRITES.contains(hook.getName()) ? "reads: 0 from 0 thread(s), writes: 1 from 1 thread(s)"
                            : "reads: 1 from 1 thread(s), writes: 0 from 0 thread(s)";
            String recorded = recorded(hook, receiver);
            if (!expected.equals(recorded)) {
                wrong.add(named(hook) + " recorded " + recorded + ", not " + expected);
            }
        }
        assertTrue(checked > 120, "only " + checked + " hooks were called; the scan no longer finds them");
        assertTrue(wrong.isEmpty(), String.join("\n", wrong));
    }

    @Test
    @DisplayName("no hook records a call on a collection that synchronizes itself")
    void aCollectionThatSynchronizesItselfIsLeftAlone() throws ReflectiveOperationException {
        List<String> wrong = new ArrayList<>();
        int checked = 0;
        for (Method hook : hooks()) {
            Object receiver = firstOf(hook.getParameterTypes()[0], selfSynchronizing());
            if (receiver == null) {
                continue; // a BitSet or an EnumMap, which never does
            }
            checked++;
            String recorded = recorded(hook, receiver);
            if (!"nothing".equals(recorded)) {
                wrong.add(named(hook) + " recorded " + recorded + " for a " + receiver.getClass().getSimpleName());
            }
        }
        assertTrue(checked > 120, "only " + checked + " hooks were called; the scan no longer finds them");
        assertTrue(wrong.isEmpty(), String.join("\n", wrong));
    }

    @Test
    @DisplayName("every hook that names a map key opens a perturbation window after a read of that key, and only of that key")
    void everyKeyedMapHookIsAWindow() throws ReflectiveOperationException {
        List<String> wrong = new ArrayList<>();
        int checked = 0;
        for (Method hook : hooks()) {
            Class<?>[] types = hook.getParameterTypes();
            if (!hook.getName().matches("(map|properties).*") || types.length < 2
                    || types[1] != Object.class && types[1] != String.class) {
                continue;
            }
            checked++;
            for (String other : List.of("a", "b")) {
                // A write of a key is a window when this thread read that key before it, so the hook is the second call
                // of the pair when it writes and the first when it reads.
                boolean writes = WRITES.contains(hook.getName()) || "propertiesSetProperty".equals(hook.getName());
                Object map = types[0] == Properties.class ? firstOf(types[0], selfSynchronizing()) : firstOf(types[0], plain());
                AtomicIntegerArray windows = Perturbation.newWindows(1);
                Perturbation round = Perturbation.open(1L, windows);
                round.enter(0);
                try {
                    if (writes) {
                        Perturbation.key(map, other, false);
                    }
                    hook.invoke(null, arguments(hook, map));
                    if (!writes) {
                        Perturbation.key(map, other, true);
                    }
                } finally {
                    round.leave();
                    round.close();
                }
                int expected = "a".equals(other) ? 1 : 0;
                if (windows.get(0) != expected) {
                    wrong.add(named(hook) + " on a made " + windows.get(0) + " windows with a call on " + other);
                }
            }
        }
        assertTrue(checked > 14, "only " + checked + " hooks were called; the scan no longer finds them");
        assertTrue(wrong.isEmpty(), String.join("\n", wrong));
    }

    private static List<Method> hooks() {
        List<Method> hooks = new ArrayList<>();
        for (Method method : AgentCollectionHooks.class.getDeclaredMethods()) {
            if (Modifier.isPublic(method.getModifiers()) && Modifier.isStatic(method.getModifiers())
                    && !method.isSynthetic()) {
                hooks.add(method);
            }
        }
        return hooks;
    }

    /** {@return what the shared collection detector of a run of its own heard while {@code hook} ran} */
    private static String recorded(Method hook, Object receiver) throws ReflectiveOperationException {
        AsyncTestContext.install(new AsyncTestContext(AsyncTestConfig.builder().detectSharedCollections(true).build()));
        try {
            hook.invoke(null, arguments(hook, receiver));
            // By class, and the argument of a BitSet operation has one of its own: it is read, whatever the call does.
            return AsyncTestContext.sharedCollectionDetector().analyze().collectionActivity
                    .getOrDefault(receiver.getClass().getName(), "nothing");
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    private static Object[] arguments(Method hook, Object receiver) {
        Class<?>[] types = hook.getParameterTypes();
        Object[] arguments = new Object[types.length];
        int numbers = 0;
        for (int i = 0; i < types.length; i++) {
            // The first number is an index or where a range starts, and the second where it ends.
            arguments[i] = i == 0 ? receiver : types[i] == int.class ? (Object) numbers++ : argument(types[i]);
        }
        return arguments;
    }

    private static List<Object> plain() {
        Map<String, String> entries = Map.of("a", "1", "b", "2");
        BitSet bits = new BitSet();
        bits.set(0, 2);
        EnumMap<TimeUnit, Object> units = new EnumMap<>(TimeUnit.class);
        units.put(TimeUnit.DAYS, "1");
        return List.of(new ArrayList<>(entries.keySet()), new ArrayDeque<>(entries.keySet()), new TreeMap<>(entries),
                new TreeSet<>(entries.keySet()), bits, units);
    }

    private static List<Object> selfSynchronizing() {
        Map<String, String> entries = Map.of("a", "1", "b", "2");
        Stack<Object> stack = new Stack<>();
        stack.addAll(entries.keySet());
        Properties properties = new Properties();
        properties.putAll(entries);
        return List.of(new Vector<>(entries.keySet()), new LinkedBlockingDeque<>(entries.keySet()),
                new ConcurrentHashMap<>(entries), new ConcurrentSkipListMap<>(entries),
                new ConcurrentSkipListSet<>(entries.keySet()), stack, properties);
    }

    private static @Nullable Object firstOf(Class<?> type, List<Object> receivers) {
        for (Object receiver : receivers) {
            if (type.isInstance(receiver)) {
                return receiver;
            }
        }
        return null;
    }

    private static @Nullable Object argument(Class<?> type) {
        if (type == long.class) {
            return 1L;
        } else if (type == boolean.class) {
            return true;
        } else if (type == BitSet.class) {
            return new BitSet() { };
        } else if (type == Object[].class) {
            return new Object[0];
        } else if (type == IntFunction.class) {
            return (IntFunction<Object[]>) Object[]::new;
        } else if (Map.class.isAssignableFrom(type)) {
            return new HashMap<>(Map.of("c", "3"));
        } else if (type.isInstance(List.of()) && type != Object.class) {
            return List.of("c");
        } else if (type == Enum.class || type == TimeUnit.class) {
            return TimeUnit.DAYS;
        } else if (type.isInterface()) {
            return Proxy.newProxyInstance(EveryCollectionHookRecordsTest.class.getClassLoader(), new Class<?>[] {type},
                    (proxy, method, arguments) -> method.getReturnType() == boolean.class ? (Object) false
                            : method.getReturnType() == int.class ? (Object) 0 : arguments[0]);
        }
        return "a"; // an element, a key or a value
    }

    private static String named(Method hook) {
        List<String> types = new ArrayList<>();
        for (Class<?> type : hook.getParameterTypes()) {
            types.add(type.getSimpleName());
        }
        return hook.getName() + types;
    }
}
