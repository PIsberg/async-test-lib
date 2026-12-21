package se.deversity.asynctest.agent;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * No call shape is matched by rows of two substitution tables unless that is decided (#2206 review).
 *
 * <p>A call is substituted once, by whichever table's wrapper sees the instruction first, and a row
 * matches by name, exact descriptor and owner assignability. A row that another table also matches
 * is therefore dead, or alive only for some static types, and nothing in a build fails: the hook
 * never runs and its detector is silent. That is how a {@code Scanner.hasNext()} call went to the
 * {@code Iterator.hasNext} row of the shared-instance table and never reached the close-race hook,
 * and the trap #2200 hit before it. Each overlap below says which table takes the call and why
 * that is right.
 */
class CrossTableOverlapTest {

    /** Overlap key (see {@link #overlaps}) to the reason it is right. */
    private static final Map<String, String> DECIDED = new LinkedHashMap<>();

    static {
        DECIDED.put("CONCURRENCY_ENTRIES java.io.PipedInputStream#read() <-> IO_ENTRIES java.io.InputStream#read()",
                "the piped rows come later, so they take a call typed to a piped stream; the "
                        + "InputStream and OutputStream hooks record only a file or socket stream "
                        + "(realIo), so nothing is lost (#994, PipedStreamWeavingTest)");
        DECIDED.put("CONCURRENCY_ENTRIES java.io.PipedInputStream#read([B) <-> IO_ENTRIES java.io.InputStream#read([B)",
                "the piped rows come later, so they take a call typed to a piped stream; the "
                        + "InputStream and OutputStream hooks record only a file or socket stream "
                        + "(realIo), so nothing is lost (#994, PipedStreamWeavingTest)");
        DECIDED.put("CONCURRENCY_ENTRIES java.io.PipedInputStream#read([B, int, int) <-> IO_ENTRIES java.io.InputStream#read([B, int, int)",
                "the piped rows come later, so they take a call typed to a piped stream; the "
                        + "InputStream and OutputStream hooks record only a file or socket stream "
                        + "(realIo), so nothing is lost (#994, PipedStreamWeavingTest)");
        DECIDED.put("CONCURRENCY_ENTRIES java.io.PipedOutputStream#write([B) <-> IO_ENTRIES java.io.OutputStream#write([B)",
                "the piped rows come later, so they take a call typed to a piped stream; the "
                        + "InputStream and OutputStream hooks record only a file or socket stream "
                        + "(realIo), so nothing is lost (#994, PipedStreamWeavingTest)");
        DECIDED.put("CONCURRENCY_ENTRIES java.io.PipedOutputStream#write([B, int, int) <-> IO_ENTRIES java.io.OutputStream#write([B, int, int)",
                "the piped rows come later, so they take a call typed to a piped stream; the "
                        + "InputStream and OutputStream hooks record only a file or socket stream "
                        + "(realIo), so nothing is lost (#994, PipedStreamWeavingTest)");
        DECIDED.put("CONCURRENCY_ENTRIES java.io.PipedOutputStream#write(int) <-> IO_ENTRIES java.io.OutputStream#write(int)",
                "the piped rows come later, so they take a call typed to a piped stream; the "
                        + "InputStream and OutputStream hooks record only a file or socket stream "
                        + "(realIo), so nothing is lost (#994, PipedStreamWeavingTest)");
        DECIDED.put("CONCURRENCY_ENTRIES java.util.concurrent.BlockingQueue#offer(java.lang.Object) <-> ENTRIES java.util.Queue#offer(java.lang.Object)",
                "the BlockingQueue hook is that type's version of Queue.offer: it hands the element "
                        + "over, feeds BLOCKING_QUEUE (#454, #630) and marks the late write and the add the "
                        + "Queue hook marks (#2186, #2102); a blocking queue is thread-safe, so the "
                        + "collection race recording of the Queue hook has nothing to find");
        DECIDED.put("CONCURRENCY_ENTRIES java.util.concurrent.BlockingQueue#poll() <-> ENTRIES java.util.Queue#poll()",
                "as BlockingQueue.offer: the BlockingQueue hook takes the element over, judges an "
                        + "unchecked poll (#1278), and marks the late write and the head it saw, which "
                        + "withdraws a pending isEmpty, as Queue.poll's hook does (#2186, #2115)");
        DECIDED.put("CONCURRENCY_ENTRIES java.util.concurrent.FutureTask#run() <-> IO_ENTRIES java.lang.Runnable#run()",
                "futureTaskRun takes a FutureTask-typed run() and makes it through callbackRun, so "
                        + "a FutureTask subclass is judged as the Runnable row judges it (#1307, #2184)");
        DECIDED.put("ENTRIES java.lang.Iterable#iterator() <-> SHARED_INSTANCE_ENTRIES java.util.ServiceLoader#iterator()",
                "serviceLoaderIterator takes a ServiceLoader-typed call and records the walk, as "
                        + "iterableIterator does for one typed Iterable; a loader is no collection, so "
                        + "nothing else of the Iterable hook applies (#2235)");
    }

    @Test
    @DisplayName("every call two tables both match is a decided overlap")
    void everyOverlapIsDecided() {
        List<String> undecided = new ArrayList<>();
        for (String overlap : overlaps()) {
            if (!DECIDED.containsKey(overlap)) {
                undecided.add(overlap);
            }
        }
        assertTrue(undecided.isEmpty(), "a call two tables both match is substituted by one of them only, "
                + "so the other row is dead for it. Move the behaviour into the hook that takes the "
                + "call, drop the dead row, or add the overlap to DECIDED with the reason: "
                + String.join("\n", undecided));
    }

    @Test
    @DisplayName("every decided overlap still exists")
    void noDecidedOverlapIsStale() {
        Set<String> found = overlaps();
        List<String> stale = DECIDED.keySet().stream().filter(o -> !found.contains(o)).toList();
        assertTrue(stale.isEmpty(), "an excuse for an overlap that no longer exists reads as a "
                + "reviewed decision and is not one. Delete it: " + stale);
    }

    /**
     * {@return every pair of rows in two tables one call can match, as
     * {@code TABLE owner#m(..) <-> TABLE owner#m(..)}, the two sides in sorted order}
     */
    static Set<String> overlaps() {
        Map<String, Set<String>> byTable = CollectionAccessWeaver.wovenCallSitesByTable();
        List<String[]> rows = new ArrayList<>();
        byTable.forEach((table, sites) -> sites.forEach(site -> rows.add(new String[] {table, site})));
        Set<String> found = new TreeSet<>();
        for (int i = 0; i < rows.size(); i++) {
            for (int j = i + 1; j < rows.size(); j++) {
                String[] a = rows.get(i);
                String[] b = rows.get(j);
                if (!a[0].equals(b[0]) && oneCallMatchesBoth(a[1], b[1])) {
                    String left = a[0] + " " + a[1];
                    String right = b[0] + " " + b[1];
                    found.add(left.compareTo(right) < 0 ? left + " <-> " + right : right + " <-> " + left);
                }
            }
        }
        return found;
    }

    /**
     * Whether a call site typed to the narrower of the two owners carries the descriptor both rows
     * match: same name and parameters, owners related by subtyping, and the narrower owner's method
     * returning what the wider one's does (a covariant override has another descriptor).
     */
    private static boolean oneCallMatchesBoth(String a, String b) {
        String nameAndParams = a.substring(a.indexOf('#'));
        if (!nameAndParams.equals(b.substring(b.indexOf('#')))) {
            return false;
        }
        Class<?> ownerA = load(a.substring(0, a.indexOf('#')));
        Class<?> ownerB = load(b.substring(0, b.indexOf('#')));
        Class<?> narrow;
        Class<?> wide;
        if (ownerB.isAssignableFrom(ownerA)) {
            narrow = ownerA;
            wide = ownerB;
        } else if (ownerA.isAssignableFrom(ownerB)) {
            narrow = ownerB;
            wide = ownerA;
        } else {
            return false;
        }
        Method narrowMethod = method(narrow, nameAndParams);
        Method wideMethod = method(wide, nameAndParams);
        return narrowMethod != null && wideMethod != null
                && narrowMethod.getReturnType() == wideMethod.getReturnType();
    }

    private static Method method(Class<?> owner, String nameAndParams) {
        String name = nameAndParams.substring(1, nameAndParams.indexOf('('));
        String params = nameAndParams.substring(nameAndParams.indexOf('(') + 1, nameAndParams.length() - 1);
        List<Class<?>> types = new ArrayList<>();
        if (!params.isEmpty()) {
            for (String param : params.split(", ")) {
                types.add(load(param));
            }
        }
        for (Class<?> c = owner; c != null; c = c.getSuperclass()) {
            try {
                return c.getDeclaredMethod(name, types.toArray(new Class<?>[0]));
            } catch (NoSuchMethodException next) {
                // keep looking up the hierarchy, then through the interfaces
            }
        }
        try {
            return owner.getMethod(name, types.toArray(new Class<?>[0]));
        } catch (NoSuchMethodException none) {
            return null;
        }
    }

    private static Class<?> load(String name) {
        switch (name) {
            case "int": return int.class;
            case "long": return long.class;
            case "boolean": return boolean.class;
            case "byte": return byte.class;
            case "short": return short.class;
            case "char": return char.class;
            case "float": return float.class;
            case "double": return double.class;
            default:
                try {
                    return Class.forName(name, false, CrossTableOverlapTest.class.getClassLoader());
                } catch (ClassNotFoundException e) {
                    throw new IllegalStateException(name, e);
                }
        }
    }
}
