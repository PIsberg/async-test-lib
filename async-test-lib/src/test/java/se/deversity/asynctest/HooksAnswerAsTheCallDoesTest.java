package se.deversity.asynctest;

import java.lang.reflect.Array;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumMap;
import java.util.Enumeration;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Stack;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.BlockingDeque;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.ConcurrentSkipListSet;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.BaseStream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.jspecify.annotations.Nullable;

import se.deversity.asynctest.diagnostics.HeldLocks;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every hook of {@code AgentCollectionHooks} gives the program what the call it stands in for would have: the same
 * answer or exception, the same arguments to the functions it was given, and the same collection afterwards (#2333).
 *
 * <p>The program gets the hook's answer in place of the call's, so a wrong one changes the code under test, and a test
 * that only asks the detectors does not see it. The hook's name says which call it is, and this makes both on two equal
 * collections: plain, concurrent, empty and full ones, with no run on the thread, and with every detector and a lock.
 */
class HooksAnswerAsTheCallDoesTest {

    private static final Pattern NAME = Pattern.compile("(blockingDeque|concurrentMap|navigableSet|navigable|sortedSet|"
            + "properties|collections|collection|hashtable|iterable|enumMap|bitSet|vector|stack|deque|queue|list|map)"
            + "([A-Z]\\w*?)(At|Unchecked)?");

    /** What the arguments are made of, in the order they are taken: one that is there, one that fits it, and neither. */
    private static final List<List<String>> OBJECTS = List.of(List.of("a", "1", "c"), List.of("b", "a", "b"), List.of("x", "y", "z"));

    @Test
    @DisplayName("every hook answers, throws and leaves the collection as the call it stands in for does")
    void everyHookAnswersAsTheCallDoes() {
        assertEquals(List.of(), different());
    }

    @Test
    @DisplayName("also in a run with every detector, on a thread that holds a lock")
    void alsoInARun() {
        Object lock = new Object();
        AsyncTestContext.install(new AsyncTestContext(AsyncTestConfig.builder().detectAll(true).build()));
        HeldLocks.acquired(lock);
        try {
            assertEquals(List.of(), different());
        } finally {
            HeldLocks.released(lock);
            AsyncTestContext.uninstall();
        }
    }

    private static List<String> different() {
        List<String> different = new ArrayList<>();
        int compared = 0;
        for (Method hook : AgentCollectionHooks.class.getDeclaredMethods()) {
            if (!Modifier.isPublic(hook.getModifiers()) || hook.isSynthetic()) {
                continue;
            }
            Method call = callBehind(hook);
            for (Map.Entry<String, Supplier<Object>> each : RECEIVERS.entrySet()) {
                Supplier<Object> receiver = each.getValue();
                if (!hook.getParameterTypes()[0].isInstance(receiver.get()) || waits(hook, each.getKey())) {
                    continue;
                }
                for (int variant = 0; variant < OBJECTS.size(); variant++) {
                    compared++;
                    String expected = outcome(call, receiver.get(), variant);
                    String answered = outcome(hook, receiver.get(), variant);
                    if (!expected.equals(answered)) {
                        different.add(hook + " on " + each.getKey() + " with " + OBJECTS.get(variant) + " gave " + answered
                                + ", and the call " + expected);
                    }
                }
            }
        }
        assertTrue(compared > 1_500, "only " + compared + " calls were compared; the scan no longer finds the hooks");
        return different;
    }

    /** {@return the method of the JDK that {@code hook} is named after} */
    private static Method callBehind(Method hook) {
        Matcher name = NAME.matcher(hook.getName());
        assertTrue(name.matches(), hook + " is not named after a call: teach this test its name");
        String method = Character.toLowerCase(name.group(2).charAt(0)) + name.group(2).substring(1);
        if ("vectorElementAt".equals(hook.getName())) {
            method = "elementAt"; // the one call that is itself named so
        }
        Class<?>[] types = hook.getParameterTypes();
        boolean isStatic = "collections".equals(name.group(1));
        Class<?> owner = isStatic ? Collections.class : types[0];
        int first = isStatic ? 0 : 1;
        // A hook may take the monitor of the method around the call after the call's own arguments.
        for (int last = types.length; last >= Math.max(first, types.length - 1); last--) {
            try {
                Method call = owner.getMethod(method, Arrays.copyOfRange(types, first, last));
                // Queue.remove() with a monitor is not Queue.remove(Object).
                if (call.getReturnType().isPrimitive() == hook.getReturnType().isPrimitive()) {
                    return call;
                }
            } catch (NoSuchMethodException other) { // NOPMD EmptyCatchBlock - the next one is tried
                // or none is, which fails below
            }
        }
        throw new AssertionError("no " + method + " on " + owner + " takes what " + hook + " does: teach this test its name");
    }

    /** {@return whether the call would wait for another thread} */
    private static boolean waits(Method hook, String receiver) {
        return receiver.startsWith("empty") && hook.getName().contains("Take")
                || receiver.startsWith("full") && hook.getName().contains("DequePut");
    }

    /** {@return the answer or the exception, what the functions heard, and the receiver afterwards} */
    private static String outcome(Method method, Object receiver, int variant) {
        List<Object> heard = new ArrayList<>();
        Object[] arguments = arguments(method, receiver, variant, heard);
        String answer;
        try {
            answer = shown(Modifier.isStatic(method.getModifiers()) ? method.invoke(null, arguments)
                    : method.invoke(receiver, arguments));
        } catch (InvocationTargetException thrown) {
            answer = "a " + thrown.getCause().getClass().getName();
        } catch (IllegalAccessException refused) {
            throw new AssertionError(refused);
        }
        return answer + ", functions heard " + heard + ", then " + shown(receiver);
    }

    private static Object[] arguments(Method method, Object receiver, int variant, List<Object> heard) {
        Class<?>[] types = method.getParameterTypes();
        boolean isStatic = Modifier.isStatic(method.getModifiers());
        Object[] arguments = new Object[types.length];
        int numbers = 0;
        int objects = 0;
        for (int i = 0; i < types.length; i++) {
            Class<?> type = types[i];
            if (isStatic && i == 0) {
                arguments[i] = receiver;
            } else if (type == int.class) {
                arguments[i] = numbers++;
            } else if (type == Object.class || type == String.class) {
                arguments[i] = OBJECTS.get(variant).get(objects++ % 3);
            } else {
                arguments[i] = argument(type, receiver, variant, heard);
            }
        }
        return arguments;
    }

    private static Object argument(Class<?> type, Object receiver, int variant, List<Object> heard) {
        List<String> objects = OBJECTS.get(variant);
        if (type == long.class) {
            // A threshold no map reaches, so that one thread walks it, or a time to wait.
            return receiver instanceof ConcurrentHashMap ? Long.MAX_VALUE : 1L;
        } else if (type == boolean.class) {
            return variant == 1;
        } else if (type == BitSet.class) {
            return bits(variant);
        } else if (type == Object[].class) {
            return new Object[] {"left", "left", "left", "left"};
        } else if (type == IntFunction.class) {
            return (IntFunction<Object[]>) Object[]::new;
        } else if (type == TimeUnit.class) {
            return TimeUnit.NANOSECONDS;
        } else if (type == Enum.class) {
            return TimeUnit.values()[variant];
        } else if (type == Map.class) {
            return new TreeMap<>(Map.of(objects.get(0), objects.get(1)));
        } else if (type == Collection.class) {
            return new ArrayList<>(objects);
        }
        assertTrue(type.isInterface(), "no argument of " + type + " to give: add one");
        return Proxy.newProxyInstance(HooksAnswerAsTheCallDoesTest.class.getClassLoader(), new Class<?>[] {type},
                (proxy, method, given) -> {
                    if (method.isDefault()) {
                        return InvocationHandler.invokeDefault(proxy, method, given);
                    }
                    heard.add(shown(given));
                    Class<?> returns = method.getReturnType();
                    return returns == boolean.class ? (Object) (variant == 1 && "a".equals(given[0]))
                            : returns == int.class ? (Object) String.valueOf(given[1]).compareTo(String.valueOf(given[0]))
                                    : returns == void.class || variant == 2 ? null : given[given.length - 1 - variant % given.length];
                });
    }

    private static final Map<String, Supplier<Object>> RECEIVERS = new LinkedHashMap<>();

    static {
        List<String> two = List.of("a", "b");
        Map<String, String> entries = Map.of("a", "1", "b", "2");
        RECEIVERS.put("an ArrayList", () -> new ArrayList<>(two));
        RECEIVERS.put("an ArrayDeque", () -> new ArrayDeque<>(two));
        RECEIVERS.put("a TreeMap", () -> new TreeMap<>(entries));
        RECEIVERS.put("a TreeSet", () -> new TreeSet<>(two));
        RECEIVERS.put("a BitSet", () -> bits(1));
        RECEIVERS.put("an EnumMap", () -> new EnumMap<>(Map.of(TimeUnit.NANOSECONDS, "1")));
        RECEIVERS.put("a Stack", () -> {
            Stack<Object> stack = new Stack<>();
            stack.addAll(two);
            return stack;
        });
        RECEIVERS.put("a Properties", () -> {
            Properties properties = new Properties();
            properties.putAll(entries);
            return properties;
        });
        RECEIVERS.put("a ConcurrentHashMap", () -> new ConcurrentHashMap<>(entries));
        RECEIVERS.put("a ConcurrentSkipListMap", () -> new ConcurrentSkipListMap<>(entries));
        RECEIVERS.put("a ConcurrentSkipListSet", () -> new ConcurrentSkipListSet<>(two));
        RECEIVERS.put("a LinkedBlockingDeque", () -> new LinkedBlockingDeque<>(two));
        RECEIVERS.put("full LinkedBlockingDeque", () -> {
            BlockingDeque<Object> full = new LinkedBlockingDeque<>(2);
            full.addAll(two);
            return full;
        });
        RECEIVERS.put("empty ArrayList", ArrayList::new);
        RECEIVERS.put("empty ArrayDeque", ArrayDeque::new);
        RECEIVERS.put("empty TreeMap", TreeMap::new);
        RECEIVERS.put("empty TreeSet", TreeSet::new);
        RECEIVERS.put("empty BitSet", BitSet::new);
        RECEIVERS.put("empty Stack", Stack::new);
        RECEIVERS.put("empty ConcurrentHashMap", ConcurrentHashMap::new);
        RECEIVERS.put("empty ConcurrentSkipListMap", ConcurrentSkipListMap::new);
        RECEIVERS.put("empty ConcurrentSkipListSet", ConcurrentSkipListSet::new);
        RECEIVERS.put("empty LinkedBlockingDeque", LinkedBlockingDeque::new);
    }

    private static BitSet bits(int variant) {
        BitSet bits = new BitSet();
        bits.set(variant * 2, variant * 2 + 2);
        return bits;
    }

    /** {@return {@code value} by what is in it: two arrays, walks or views with the same elements are shown the same} */
    private static String shown(@Nullable Object value) {
        List<Object> elements = new ArrayList<>();
        if (value instanceof BaseStream<?, ?> stream) {
            stream.iterator().forEachRemaining(elements::add);
        } else if (value instanceof Iterator<?> iterator) {
            iterator.forEachRemaining(elements::add);
        } else if (value instanceof Enumeration<?> enumeration) {
            enumeration.asIterator().forEachRemaining(elements::add);
        } else if (value != null && value.getClass().isArray()) {
            for (int i = 0; i < Array.getLength(value); i++) {
                elements.add(Array.get(value, i));
            }
        } else {
            return String.valueOf(value);
        }
        return elements.toString();
    }
}
