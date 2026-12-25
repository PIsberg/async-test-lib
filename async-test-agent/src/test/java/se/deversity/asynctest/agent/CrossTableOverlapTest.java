package se.deversity.asynctest.agent;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.URI;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
 *
 * <p>Three more ways a row dies are checked too (#2250): a row of one table that an earlier row of
 * the same table already takes for every call, owners neither of which extends the other but which a
 * public JDK class extends both of (a {@code LinkedList.getFirst()} the {@code Deque} row takes before the
 * {@code List} one), and a {@code close()} row a user subclass can reach, which hides that close from
 * {@code LockOwnerCloseWeaver}. Owners only a user type could join, a {@code Supplier} that is also a
 * {@code Future}, are not listed: some 180 pairs share a method shape that way, almost all of them
 * absurd (a {@code BitSet} that is a {@code Map}), and no JDK class makes any of them real.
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
        DECIDED.put("CONCURRENCY_ENTRIES java.util.concurrent.DelayQueue#offer(java.util.concurrent.Delayed) <-> ENTRIES java.util.concurrent.DelayQueue#offer(java.util.concurrent.Delayed)",
                "as BlockingQueue.offer, for a call typed DelayQueue, which takes a Delayed");
        DECIDED.put("CONCURRENCY_ENTRIES java.util.concurrent.DelayQueue#poll() <-> ENTRIES java.util.concurrent.DelayQueue#poll()",
                "as BlockingQueue.poll, for a call typed DelayQueue, which returns a Delayed");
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
        DECIDED.put("ENTRIES java.util.Deque#getFirst() <-> ENTRIES java.util.List#getFirst()",
                "LinkedList is both, and the Deque row, earlier in the table, takes its call; "
                        + "dequeGetFirst and listGetFirst record the same read and hand back the same "
                        + "element, so nothing is lost (#1294, #2250)");
        DECIDED.put("ENTRIES java.util.Deque#getLast() <-> ENTRIES java.util.List#getLast()",
                "as getFirst: dequeGetLast and listGetLast record the same read (#1294, #2250)");
    }

    /**
     * Owners of a {@code close()} row whose hook hands a user subclass's receiver to
     * {@code AgentLockHooks.userOwnerClosing}, as {@code SubstitutedCloseReleasesOwnedLockTest} checks
     * hook by hook (#2250); the two final owners have no user subclass to hand.
     */
    private static final Set<String> CLOSE_HANDS_THE_OWNER = closeHandsTheOwner();

    /** The {@code Deflater} and {@code Inflater} rows exist only where those types declare {@code close()}. */
    private static Set<String> closeHandsTheOwner() {
        Set<String> owners = new TreeSet<>(Set.of(
                "java.util.concurrent.ExecutorService", "java.util.zip.ZipFile", "java.io.RandomAccessFile"));
        if (AutoCloseable.class.isAssignableFrom(java.util.zip.Deflater.class)) {
            owners.add("java.util.zip.Deflater");
            owners.add("java.util.zip.Inflater");
        }
        return owners;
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

    @Test
    @DisplayName("no row is taken for every call by an earlier row of its own table")
    void noRowIsShadowedWithinItsTable() {
        List<String> dead = new ArrayList<>();
        CollectionAccessWeaver.wovenCallSitesByTable().forEach((table, sites) -> {
            List<String> rows = new ArrayList<>(sites);
            for (int later = 0; later < rows.size(); later++) {
                for (int earlier = 0; earlier < later; earlier++) {
                    if (earlierTakesEveryCall(rows.get(earlier), rows.get(later))) {
                        dead.add(table + " " + rows.get(later) + " is taken by " + rows.get(earlier));
                    }
                }
            }
        });
        CollectionAccessWeaver.rowCountsByTable().forEach((table, rows) -> {
            if (rows != CollectionAccessWeaver.wovenCallSitesByTable().get(table).size()) {
                dead.add(table + " lists a row twice, and the second never runs");
            }
        });
        assertTrue(dead.isEmpty(), "the first row that matches a call substitutes it, so a row after "
                + "one whose owner is its supertype, with the same descriptor, never runs. Move it "
                + "before that row: " + String.join("\n", dead));
    }

    @Test
    @DisplayName("every close() row a user subclass can reach hands the receiver to the lock-owner hook")
    void everyReachableCloseRowHandsTheOwner() {
        Set<String> reachable = new TreeSet<>();
        CollectionAccessWeaver.wovenCallSitesByTable().values().forEach(sites -> sites.stream()
                .filter(site -> site.endsWith("#close()"))
                .map(site -> site.substring(0, site.indexOf('#')))
                .filter(owner -> !Modifier.isFinal(load(owner).getModifiers()))
                .forEach(reachable::add));
        assertEquals(new TreeSet<>(CLOSE_HANDS_THE_OWNER), reachable, "a substituted close() of a user "
                + "subclass is never seen by LockOwnerCloseWeaver, so a lock the subclass releases in "
                + "close() stays held unless the row's hook calls AgentLockHooks.userOwnerClosing first. "
                + "Add that call to a new row's hook, with a case in SubstitutedCloseReleasesOwnedLockTest, "
                + "then list its owner here");
    }

    /** {@return whether every call {@code later} matches is matched by {@code earlier} first} */
    private static boolean earlierTakesEveryCall(String earlier, String later) {
        String nameAndParams = later.substring(later.indexOf('#'));
        if (!nameAndParams.equals(earlier.substring(earlier.indexOf('#')))) {
            return false;
        }
        Class<?> wide = load(earlier.substring(0, earlier.indexOf('#')));
        Class<?> narrow = load(later.substring(0, later.indexOf('#')));
        if (!wide.isAssignableFrom(narrow)) {
            return false;
        }
        Method narrowMethod = method(narrow, nameAndParams);
        Method wideMethod = method(wide, nameAndParams);
        // A static row matches its exact owner only, so it neither takes nor loses a call this way.
        return narrowMethod != null && wideMethod != null
                && !Modifier.isStatic(narrowMethod.getModifiers()) && !Modifier.isStatic(wideMethod.getModifiers())
                && narrowMethod.getReturnType() == wideMethod.getReturnType();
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
                if ((!a[0].equals(b[0]) && oneCallMatchesBoth(a[1], b[1])) || aJdkClassJoins(a[1], b[1])) {
                    String left = a[0] + " " + a[1];
                    String right = b[0] + " " + b[1];
                    found.add(left.compareTo(right) < 0 ? left + " <-> " + right : right + " <-> " + left);
                }
            }
        }
        return found;
    }

    /**
     * Whether owners neither of which extends the other are both supertypes of a public JDK class
     * whose method of that shape returns what both rows' methods return, so a call typed to that
     * class carries the descriptor both rows match and only the first one sees it (#2250).
     */
    private static boolean aJdkClassJoins(String a, String b) {
        String nameAndParams = a.substring(a.indexOf('#'));
        if (!nameAndParams.equals(b.substring(b.indexOf('#')))) {
            return false;
        }
        Class<?> ownerA = load(a.substring(0, a.indexOf('#')));
        Class<?> ownerB = load(b.substring(0, b.indexOf('#')));
        if (ownerA.isAssignableFrom(ownerB) || ownerB.isAssignableFrom(ownerA)) {
            return false;
        }
        Method methodA = method(ownerA, nameAndParams);
        Method methodB = method(ownerB, nameAndParams);
        if (methodA == null || methodB == null || methodA.getReturnType() != methodB.getReturnType()) {
            return false;
        }
        for (Class<?> joined : jdkClasses()) {
            if (ownerA.isAssignableFrom(joined) && ownerB.isAssignableFrom(joined)) {
                Method own = method(joined, nameAndParams);
                if (own != null && own.getReturnType() == methodA.getReturnType()) {
                    return true;
                }
            }
        }
        return false;
    }

    private static List<Class<?>> jdkClasses;

    /**
     * {@return every public class in a package the running JDK's {@code java.*} and {@code jdk.*}
     * modules export to everyone, the classes user code can name, read once}
     */
    private static synchronized List<Class<?>> jdkClasses() {
        if (jdkClasses == null) {
            List<Class<?>> found = new ArrayList<>();
            FileSystem jrt = FileSystems.getFileSystem(URI.create("jrt:/"));
            try (Stream<Path> modules = Files.list(jrt.getPath("/modules"))) {
                for (Path module : modules.filter(m -> m.getFileName().toString().startsWith("java.")
                        || m.getFileName().toString().startsWith("jdk.")).toList()) {
                    Set<String> exported = exportedPackages(module.getFileName().toString());
                    if (exported.isEmpty()) {
                        continue;
                    }
                    try (Stream<Path> files = Files.walk(module)) {
                        files.map(path -> module.relativize(path).toString())
                                .filter(name -> name.endsWith(".class") && !name.endsWith("module-info.class")
                                        && !name.endsWith("package-info.class"))
                                .map(name -> name.substring(0, name.length() - ".class".length()).replace('/', '.'))
                                .filter(name -> name.lastIndexOf('.') > 0
                                        && exported.contains(name.substring(0, name.lastIndexOf('.'))))
                                .forEach(name -> {
                                    try {
                                        Class<?> type = Class.forName(name, false, ClassLoader.getPlatformClassLoader());
                                        if (Modifier.isPublic(type.getModifiers())) {
                                            found.add(type);
                                        }
                                    } catch (ClassNotFoundException | LinkageError notLoadable) {
                                        // an internal or platform-only class no user code can name
                                    }
                                });
                    }
                }
            } catch (java.io.IOException e) {
                throw new IllegalStateException("cannot list the JDK's classes", e);
            }
            jdkClasses = found;
        }
        return jdkClasses;
    }

    /** {@return the packages {@code module} exports to every module, or none for a module not in the boot layer} */
    private static Set<String> exportedPackages(String module) {
        Set<String> exported = new java.util.HashSet<>();
        ModuleLayer.boot().findModule(module).ifPresent(m -> m.getDescriptor().exports().stream()
                .filter(e -> !e.isQualified())
                .forEach(e -> exported.add(e.source())));
        return exported;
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

    @org.jspecify.annotations.Nullable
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
