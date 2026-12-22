package se.deversity.asynctest.diagnostics;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.jspecify.annotations.Nullable;

/**
 * The stop flags {@link MissedSignalDetector} follows: a {@code volatile boolean} one thread set and
 * another overwrote before anyone saw it (#2046, #2261). It shares no state with that detector's
 * condition and drain rules, which is why it is a class of its own (#2263).
 */
final class LostStopFlags {

    /** The most objects whose flags a round follows; past it a new object's flags are not followed. */
    static final int MAX_FLAG_OWNERS = 1024;
    /**
     * How often the clearing thread must read the flag back {@code false} before the clear counts as
     * a lost stop: twice is a loop waiting for the flag to change, once is a check such as
     * {@code isRunning()} after a {@code stop()} that cleared a flag before the loop it stops read it.
     */
    private static final int POLLED = 2;

    /** Set once any thread of any run set a followed flag, so a read before that costs one volatile read. */
    private static volatile boolean anyFlagSet;

    /** Whether each {@code declaringClass.field} of a class is a {@code boolean}, read once by reflection. */
    private static final ClassValue<Map<String, Boolean>> BOOLEAN_FIELDS = new ClassValue<>() {
        @Override
        protected Map<String, Boolean> computeValue(Class<?> type) {
            return new ConcurrentHashMap<>();
        }
    };

    /**
     * One followed {@code boolean} field of one object. Changed under its own monitor; the three
     * volatile fields are also read without it, so a read that concerns no outstanding set or
     * candidate clear returns without locking.
     */
    private static final class Flag {
        /** The thread whose set is outstanding (not yet cleared), 0 when none is. */
        volatile long setterId;
        String setterName = "";
        /** The clock of the outstanding set's first store: a clear whose clock knows it is a restart. */
        HappensBefore.@Nullable Stamp setAt;
        /** Whether a thread other than the setter read it {@code true} since the outstanding set began. */
        volatile boolean seen;
        /** The thread whose clear of an unseen set is a candidate lost stop, 0 when none is. */
        volatile long clearerId;
        /** How often that thread read the flag back {@code false} since the clear. */
        int clearerReads;
        String clearerName = "";
        /** That thread, for its stack when the round ends (#2261); dropped with the round's flags. */
        @Nullable Thread clearer;
        /** The method that made that thread's first read back of {@code false}, the frame above the hooks (#2261). */
        SiteCapture.@Nullable Site readAt;
        SiteCapture.@Nullable Site clearedAt;

        /** {@return the finding this flag's candidate clear makes, or {@code null}}; holding its monitor. */
        @Nullable String lostStop(String field) {
            if (clearerId == 0 || clearerReads < POLLED) {
                return null;
            }
            return String.format(Locale.ROOT,
                    "%s set true by thread '%s' was set false by thread '%s' before any other thread read it,"
                            + " with nothing ordering the two, and '%s' then kept reading it false: the stop was lost",
                    shortField(field), setterName, clearerName, clearerName);
        }

        /**
         * {@return the clearing thread when the candidate rests on a single read of a stop-named field,
         * so its stack decides it (#2261), or {@code null}}; holding its monitor
         */
        @Nullable Thread readOnce(String field) {
            return clearerId != 0 && clearerReads < POLLED && readAt != null
                    && namesAStop(field) ? clearer : null;
        }

        /** {@return the finding for a single read whose method is still running}; holding its monitor. */
        String blockedStop(String field, SiteCapture.Site read) {
            return String.format(Locale.ROOT,
                    "%s set true by thread '%s' was set false by thread '%s' before any other thread read it,"
                            + " with nothing ordering the two, and '%s' read it false in %s.%s and was still"
                            + " inside it when its round ended: the stop was lost",
                    shortField(field), setterName, clearerName, clearerName, simpleName(read.className()),
                    read.methodName());
        }
    }

    /** Flags set this round, by owner and then by field. */
    private final Map<IdentityKey, Map<String, Flag>> flags = new ConcurrentHashMap<>();
    /** One finding per field, keyed by {@code declaringClass.name}, in the order found. */
    private final Map<String, String> lostFlags = new ConcurrentHashMap<>();
    /** Where each lost flag was cleared, keyed as {@link #lostFlags}. */
    private final Map<String, SiteCapture.Site> clearedAt = new ConcurrentHashMap<>();

    /** Opens the gate the clear and read hooks check first; static, like {@code MissedSignalDetector.followDrains()}. */
    private static void followFlags() {
        anyFlagSet = true;
    }

    /** {@return whether some thread set a followed flag}; the guard a woven volatile read checks first. */
    static boolean anyFlagSet() {
        return anyFlagSet;
    }

    /**
     * A woven store of {@code 0} or {@code 1} to a volatile field of {@code owner} (#2046).
     *
     * <p>On a {@code boolean} field, a store of {@code true} starts an outstanding set, remembering the
     * setter and its clock; a further set while one is outstanding keeps it, and whether it was seen.
     * A store of {@code false} by another thread, before any thread but the setter read {@code true}
     * and with no happens-before from the set, overwrote a signal nobody received: it becomes a
     * candidate. A candidate whose clearing thread reads the flag back {@code false} at least twice
     * (its run loop testing its stop flag, {@link #loaded}), or, on a field named like a stop
     * ({@link #namesAStop}), once in a method it is still inside when the round ends (a loop blocked
     * in {@code accept}, #2261), and that no later set by any thread and no read of {@code true} by the
     * clearing thread cancels, is reported when the round ends or at analysis. That is the
     * run loop that clears its stop flag as it starts: Thrift's {@code preServe} sets
     * {@code stopped_ = false} and Angus Mail's {@code IdleManager.select} sets {@code die = false}, so
     * a {@code stop()} that ran first is undone and the loop never ends. Not reported: a clear ordered
     * after the set (the clearing thread was started or joined after it, or took the set's value
     * through a latch, a queue or a volatile or atomic read of a later write; a monitor or lock alone
     * is no edge), which is a restart; the setter's own clear; a clear whose thread reads the flag back
     * at most once and has left the method that cleared it by the end of the round, such as a
     * {@code stop()} checking {@code isRunning()} after clearing a flag the loop never read; and a
     * clear in a later round.
     *
     * @param owner the object whose field was written, or the declaring class for a static field
     * @param set   whether the store wrote {@code true}
     * @param field the field, {@code declaringClass.name}
     */
    void stored(@Nullable Object owner, boolean set, String field) {
        if (owner == null || field == null || (!set && (!anyFlagSet || flags.isEmpty()))
                || !isBooleanField(owner, field)) {
            return;
        }
        Flag flag = flag(owner, field, set);
        if (flag == null) {
            return;
        }
        Thread thread = Thread.currentThread();
        boolean candidate;
        synchronized (flag) {
            candidate = set ? setOutstanding(flag, thread) : clearUnlessSeen(flag, thread);
        }
        if (set && !anyFlagSet) {
            followFlags();
        }
        if (candidate) { // where the clear was made, captured outside the monitor
            SiteCapture.Site site = SiteCapture.capture().orElse(null);
            synchronized (flag) {
                if (flag.clearerId == thread.threadId()) {
                    flag.clearedAt = site;
                }
            }
        }
    }

    /** Records a set of {@code flag} by {@code thread}; holding its monitor. {@return false} */
    private static boolean setOutstanding(Flag flag, Thread thread) {
        flag.clearerId = 0; // any candidate clear is cancelled: this stop may yet reach the loop
        if (flag.setterId == 0) { // a fresh signal; a set while one is outstanding keeps it, seen or not
            flag.setterId = thread.threadId();
            flag.setterName = thread.getName();
            flag.setAt = HappensBefore.current();
            flag.seen = false;
        }
        return false;
    }

    /** {@return whether {@code thread}'s clear of {@code flag} is a candidate lost stop}; holding its monitor. */
    private static boolean clearUnlessSeen(Flag flag, Thread thread) {
        long setter = flag.setterId;
        flag.setterId = 0;
        if (setter == 0 || flag.seen
                || HappensBefore.ordered(setter, flag.setAt, thread.threadId(), HappensBefore.current())) {
            return false; // nothing outstanding, seen, the setter's own clear, or a restart that knows of it
        }
        flag.clearerId = thread.threadId();
        flag.clearerReads = 0;
        flag.clearerName = thread.getName();
        flag.clearer = thread;
        flag.readAt = null;
        flag.clearedAt = null;
        return true;
    }

    /**
     * A woven read of a volatile {@code boolean} field (#2046). A thread other than the setter
     * reading {@code true} saw the flag, so a later clear loses nothing. The thread whose clear is a
     * candidate counts its reads of {@code false}; its read of {@code true} cancels the candidate,
     * since a stop reached it after all.
     *
     * @param owner the object whose field was read, or the declaring class for a static field
     * @param set   whether the read returned {@code true}
     * @param field the field, {@code declaringClass.name}
     */
    void loaded(@Nullable Object owner, boolean set, String field) {
        if (!anyFlagSet || owner == null || field == null || flags.isEmpty()) {
            return;
        }
        Map<String, Flag> fields = flags.get(IdentityKey.lookup(owner));
        Flag flag = fields == null ? null : fields.get(field);
        if (flag == null) {
            return;
        }
        long me = Thread.currentThread().threadId();
        // Without the monitor first: most reads concern no outstanding set and no candidate.
        boolean seeing = set && !flag.seen && flag.setterId != 0 && flag.setterId != me;
        if (!seeing && flag.clearerId != me) {
            return;
        }
        boolean firstRead = false;
        synchronized (flag) {
            if (set && flag.setterId != 0 && flag.setterId != me) {
                flag.seen = true;
            }
            if (flag.clearerId == me) {
                if (set) {
                    flag.clearerId = 0;
                } else {
                    flag.clearerReads++;
                    firstRead = flag.clearerReads == 1;
                }
            }
        }
        if (firstRead && namesAStop(field)) { // where the loop tests its flag, for #2261; outside the monitor
            SiteCapture.Site read = hookCaller();
            synchronized (flag) {
                if (flag.clearerId == me && flag.readAt == null) {
                    flag.readAt = read;
                }
            }
        }
    }

    /** Field-name words that say {@code true} means stop, for the single-read path (#2261). */
    private static final String[] STOP_WORDS = {
        "stop", "shutdown", "close", "die", "dead", "cancel", "terminat", "quit", "exit", "abort", "kill", "halt",
    };

    /**
     * {@return whether the simple name of {@code field} says that {@code true} stops something}
     * A single read before blocking is also what a correct wake-up loop does after clearing its
     * {@code wakeup} or {@code dirty} flag and draining the work that set it, so only a field named
     * like a stop is confirmed on one read; two reads confirm any {@code boolean} (#2261).
     */
    static boolean namesAStop(String field) {
        String name = field.substring(field.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
        for (String word : STOP_WORDS) {
            if (name.contains(word)) {
                return true;
            }
        }
        return false;
    }

    /** Walks the calling thread's stack for {@link #hookCaller()}. */
    private static final StackWalker HOOK_WALKER = StackWalker.getInstance();

    /**
     * {@return the frame that made the read, the first one above the library's hooks, or {@code null}}
     * Not {@link SiteCapture#capture()}, which also skips user classes named like a monitor or a
     * validator and would name their caller, whose method may still be running (#2261).
     */
    private static SiteCapture.@Nullable Site hookCaller() {
        return HOOK_WALKER.walk(frames -> frames
                .dropWhile(frame -> isHookFrame(frame.getClassName()))
                .findFirst()
                .map(SiteCapture.Site::of)
                .orElse(null));
    }

    /** {@return whether {@code className} is one of the classes a woven read passes through to get here} */
    private static boolean isHookFrame(String className) {
        return isClassOrNested(className, LostStopFlags.class.getName())
                || isClassOrNested(className, MissedSignalDetector.class.getName())
                || isClassOrNested(className, "se.deversity.asynctest.AgentConcurrencyUtilHooks")
                || isClassOrNested(className, "se.deversity.asynctest.telemetry.TelemetryRegistry");
    }

    /** {@return whether {@code className} is {@code outer} or a class nested in it}; a test named after it is neither */
    private static boolean isClassOrNested(String className, String outer) {
        return className.startsWith(outer)
                && (className.length() == outer.length() || className.charAt(outer.length()) == '$');
    }

    /**
     * Closes the round: its workers have finished, so its candidates are final, and the harness orders
     * rounds, so a later round's clear is a restart (#2046).
     */
    void roundEnded() {
        if (!flags.isEmpty()) {
            settle();
            flags.clear();
        }
    }

    /**
     * Adds the finding of each lost flag to {@code findings}, the open round's included.
     *
     * @param sites receives, for each finding, where its flag was cleared
     */
    void describeInto(List<String> findings, Map<String, SiteCapture.Site> sites) {
        settle();
        for (Map.Entry<String, String> lost : lostFlags.entrySet()) {
            findings.add(lost.getValue());
            SiteCapture.Site site = clearedAt.get(lost.getKey());
            if (site != null) {
                sites.put(lost.getValue(), site);
            }
        }
    }

    /** Moves every confirmed candidate of the round into the findings; on the runner thread or at analysis. */
    private void settle() {
        for (Map<String, Flag> fields : flags.values()) {
            for (Map.Entry<String, Flag> entry : fields.entrySet()) {
                Flag flag = entry.getValue();
                String finding;
                SiteCapture.Site site;
                Thread readOnce;
                SiteCapture.Site read;
                synchronized (flag) {
                    finding = flag.lostStop(entry.getKey());
                    site = flag.clearedAt;
                    readOnce = finding == null ? flag.readOnce(entry.getKey()) : null;
                    read = flag.readAt;
                }
                if (readOnce != null && read != null && stillInside(readOnce, read)) {
                    synchronized (flag) { // a loop that tested its flag once and blocked (#2261)
                        // Only if nothing cancelled it while the stack was read, unlocked.
                        if (flag.readOnce(entry.getKey()) == readOnce && read.equals(flag.readAt)) { // NOPMD CompareObjectsWithEquals - this very thread
                            finding = flag.blockedStop(entry.getKey(), read);
                        }
                    }
                }
                if (finding != null && lostFlags.putIfAbsent(entry.getKey(), finding) == null && site != null) {
                    clearedAt.put(entry.getKey(), site);
                }
            }
        }
    }

    /**
     * {@return whether {@code thread} is alive and runs, somewhere on its stack, the method that made
     * {@code site}} A loop that tested its stop flag once and then blocked (in {@code accept},
     * {@code take}) is still inside the method that made that test when its round ends; a
     * {@code stop()} that checked {@code isRunning()} once has returned from it (#2261). The match is
     * by class and method name, so an overload or another activation of the same method counts too.
     * Read on the runner thread or at analysis.
     */
    private static boolean stillInside(Thread thread, SiteCapture.Site site) {
        if (!thread.isAlive()) {
            return false;
        }
        StackTraceElement[] stack;
        try {
            stack = thread.getStackTrace();
        } catch (RuntimeException e) { // NOPMD - a stack we may not read decides nothing
            return false;
        }
        for (StackTraceElement frame : stack) {
            if (frame.getClassName().equals(site.className()) && frame.getMethodName().equals(site.methodName())) {
                return true;
            }
        }
        return false;
    }

    /** {@return {@code className} without its package} */
    private static String simpleName(String className) {
        return className.substring(className.lastIndexOf('.') + 1);
    }

    /** {@return the state of {@code owner}'s {@code field}, created only for a set, never past the cap} */
    private @Nullable Flag flag(Object owner, String field, boolean set) {
        Map<String, Flag> fields = flags.get(IdentityKey.lookup(owner));
        if (fields == null) {
            if (!set || flags.size() >= MAX_FLAG_OWNERS) {
                return null;
            }
            fields = flags.computeIfAbsent(new IdentityKey(owner), k -> new ConcurrentHashMap<>(2));
        }
        Flag flag = fields.get(field);
        return flag != null || !set ? flag : fields.computeIfAbsent(field, f -> new Flag());
    }

    /** {@return {@code declaringClass.name} with the class's simple name} */
    private static String shortField(String field) {
        int dot = field.lastIndexOf('.');
        int start = field.lastIndexOf('.', dot - 1) + 1;
        String simple = field.substring(start);
        int nested = simple.lastIndexOf('$', simple.indexOf('.'));
        return nested < 0 ? simple : simple.substring(nested + 1);
    }

    /**
     * {@return whether {@code field} of {@code owner}'s class, or of the class itself for a static
     * field, is declared {@code boolean}} The JVM stores a {@code boolean} as an {@code int}, so the
     * woven hook cannot tell; the answer is cached per class and field.
     */
    private static boolean isBooleanField(Object owner, String field) {
        Class<?> type = owner instanceof Class<?> c ? c : owner.getClass();
        Map<String, Boolean> known = BOOLEAN_FIELDS.get(type);
        Boolean answer = known.get(field); // the hit path allocates nothing
        return answer != null ? answer : known.computeIfAbsent(field, name -> declaredBoolean(type, name));
    }

    private static boolean declaredBoolean(Class<?> type, String field) {
        int dot = field.lastIndexOf('.');
        if (dot <= 0) {
            return false;
        }
        String declaring = field.substring(0, dot);
        String name = field.substring(dot + 1);
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            if (c.getName().equals(declaring)) {
                try {
                    return c.getDeclaredField(name).getType() == boolean.class;
                } catch (NoSuchFieldException | RuntimeException | LinkageError e) { // NOPMD - no flag we can name
                    // A field typed with a class missing at run time fails the lookup with a
                    // NoClassDefFoundError; the hook runs inside the user's store and must not throw.
                    return false;
                }
            }
        }
        return false;
    }
}
