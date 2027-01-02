package se.deversity.asynctest.diagnostics;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import org.jspecify.annotations.Nullable;

/**
 * The stop flags {@link MissedSignalDetector} follows: a {@code volatile boolean} one thread set and
 * another overwrote before anyone saw it (#2046, #2261, #2262). It shares no state with that detector's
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

    /** What a field can be to this rule. */
    private enum Kind {
        /** Not a {@code boolean}, or one no lookup finds. */
        OTHER,
        /** A {@code boolean}. */
        FLAG,
        /** A {@code boolean} whose {@code true} says that a loop is running ({@link #namesARun}). */
        RUNNING
    }

    /** What each {@code declaringClass.field} of a class is, read once by reflection. */
    private static final ClassValue<Map<String, Kind>> KINDS = new ClassValue<>() {
        @Override
        protected Map<String, Kind> computeValue(Class<?> type) {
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
        /** The stops that found no set to clear, the latest of each thread; empty once a set followed (#2262). */
        final List<EarlyStop> earlyStops = new ArrayList<>(1);
        /** The launch of the work that set it last: a stop is meant for a launch's first start (#2262). */
        HappensBefore.@Nullable Stamp startedUnder;
        /** The method that made the candidate's store of {@code true}, which has to be looping; see {@link #storer}. */
        SiteCapture.@Nullable Site startedIn;
        /** Whether {@link #startedIn} only called the setter that made the store (#2264). */
        boolean startedThroughSetter;
        /** The thread whose store over a stop nobody saw is a candidate lost stop, 0 when none is. */
        volatile long loopId;
        /** What that thread stored: {@code false} over a stop flag, {@code true} over a running flag's stop. */
        boolean loopWrote;
        /** How often that thread read back what it stored. */
        int loopReads;
        String loopName = "";
        String stopperName = "";
        /** That thread, for its stack when the round ends (#2261); dropped with the round's flags. */
        @Nullable Thread loop;
        /** The method that made that thread's first read back, the frame above the hooks (#2261). */
        SiteCapture.@Nullable Site readAt;
        /** Where that thread made its store. */
        SiteCapture.@Nullable Site overwrittenAt;

        /** Keeps {@code thread}'s stop in place of its last one; holding its monitor. */
        void stoppedEarly(Thread thread) {
            long id = thread.threadId();
            earlyStops.removeIf(stop -> stop.threadId() == id);
            if (earlyStops.size() == MAX_EARLY_STOPS) {
                earlyStops.remove(0);
            }
            earlyStops.add(new EarlyStop(id, thread.getName(), HappensBefore.current()));
        }

        /** Makes {@code thread}'s store of {@code wrote} the candidate; holding its monitor. */
        @SuppressFBWarnings(value = "AT_STALE_THREAD_WRITE_OF_PRIMITIVE",
                justification = "Every caller holds this flag's monitor, as every reader of these fields does.")
        void overwrote(boolean wrote, String stopper, Thread thread) {
            loopId = thread.threadId();
            loopWrote = wrote;
            loopReads = 0;
            loopName = thread.getName();
            stopperName = stopper;
            loop = thread;
            readAt = null;
            overwrittenAt = null;
            startedIn = null;
        }

        /** {@return what was overwritten by whom, the start of both findings}; holding its monitor. */
        private String overwritten(String field) {
            return String.format(Locale.ROOT, loopWrote
                            ? "%s set false by thread '%s' was set true by thread '%s' as its loop started, the"
                                    + " loop launched before that stop and nothing ordering the two, and "
                            : "%s set true by thread '%s' was set false by thread '%s' before any other thread"
                                    + " read it, with nothing ordering the two, and ",
                    shortField(field), stopperName, loopName);
        }

        /** {@return the finding this flag's candidate makes, or {@code null}}; holding its monitor. */
        @Nullable String lostStop(String field) {
            if (loopId == 0 || loopReads < POLLED) {
                return null;
            }
            return overwritten(field) + String.format(Locale.ROOT,
                    "'%s' then kept reading it %s: the stop was lost", loopName, loopWrote);
        }

        /**
         * {@return the overwriting thread when the candidate rests on a single read of a field named
         * like a stop or a running loop, so its stack decides it (#2261), or {@code null}}; holding its
         * monitor
         */
        @Nullable Thread readOnce(String field) {
            return loopId != 0 && loopReads < POLLED && readAt != null
                    && (loopWrote || namesAStop(field)) ? loop : null;
        }

        /** {@return the finding for a single read whose method is still running}; holding its monitor. */
        String blockedStop(String field, SiteCapture.Site read) {
            return overwritten(field) + String.format(Locale.ROOT,
                    "'%s' read it %s in %s.%s and was still inside it when its round ended: the stop was lost",
                    loopName, loopWrote, simpleName(read.className()), read.methodName());
        }
    }

    /** Flags set this round, and running flags stopped, by owner and then by field. */
    private final Map<IdentityKey, Map<String, Flag>> flags = new ConcurrentHashMap<>();
    /** One finding per field, keyed by {@code declaringClass.name}, in the order found. */
    private final Map<String, String> lostFlags = new ConcurrentHashMap<>();
    /** Where each lost flag was overwritten, keyed as {@link #lostFlags}. */
    private final Map<String, SiteCapture.Site> overwrittenAt = new ConcurrentHashMap<>();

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
     * <p>The opposite polarity (#2262) is a loop that sets {@code running = true} as it starts over a
     * {@code stop()}'s {@code false}. A field's default, a constructor and a restart leave the same
     * {@code false} behind, so this is judged only where the program itself says a stop was meant for
     * that loop: the field is named like a running loop ({@link #namesARun}); the {@code false} was
     * stored while no set was outstanding, by a method named like a stop; the storing thread knew the
     * loop had been launched ({@link HappensBefore#launch}); the {@code true} is the first that launch
     * stores there; and nothing orders the stop before it. The loop's thread confirms it as above, with
     * reads of {@code true}, the first of them made while the method that stored {@code true} still
     * runs, which a {@code start()} that only sets the flag does not; a later store of {@code false}, a
     * read of {@code false} by the loop, or a set by another thread cancels it. A setter
     * counts as the method of its class that called it (#2264), if that method then tests the flag itself
     * or through an accessor. Missed for that: a setter inherited or called from an inner class, and a
     * loop started again under the same launch (a reconnect, a periodic task), since a stop between two
     * starts looks just like one that came too late for the first. A stop under a lock the start also takes, by a thread the launch does not happen-before, is not judged,
     * since a lock is no edge.
     *
     * @param owner the object whose field was written, or the declaring class for a static field
     * @param set   whether the store wrote {@code true}
     * @param field the field, {@code declaringClass.name}
     */
    void stored(@Nullable Object owner, boolean set, String field) {
        if (owner == null || field == null || (!set && !anyFlagSet)) {
            return;
        }
        Kind kind = kindOf(owner, field);
        if (kind == Kind.OTHER || (!set && kind == Kind.FLAG && flags.isEmpty())) {
            return;
        }
        Flag flag = flag(owner, field, set);
        // Before an entry is made for it, so a constructor's false takes none of the round's room.
        boolean early = !set && kind == Kind.RUNNING && (flag == null || flag.setterId == 0) && storedByAStop();
        if (early && flag == null) {
            flag = flag(owner, field, true);
        }
        if (flag == null) {
            return;
        }
        Thread thread = Thread.currentThread();
        boolean candidate;
        synchronized (flag) {
            if (set) {
                candidate = setOutstanding(flag, thread);
            } else {
                early &= flag.setterId == 0; // unless somebody set it meanwhile
                candidate = clearUnlessSeen(flag, thread);
                if (early) {
                    flag.stoppedEarly(thread);
                }
            }
        }
        if (set && !anyFlagSet) {
            followFlags();
        }
        if (candidate) { // where the store was made, captured outside the monitor
            SiteCapture.Site site = SiteCapture.capture().orElse(null);
            SiteCapture.Site startedIn = set ? storer() : null;
            SiteCapture.Site storedIn = set ? hookCaller() : null;
            synchronized (flag) {
                if (flag.loopId == thread.threadId()) {
                    flag.startedIn = startedIn;
                    flag.startedThroughSetter = startedIn != null && storedIn != null
                            && !startedIn.methodName().equals(storedIn.methodName());
                    flag.overwrittenAt = site;
                }
            }
        }
    }

    /**
     * Records a set of {@code flag} by {@code thread}; holding its monitor.
     *
     * @return whether it is a loop's start over a stop meant for it, a candidate lost stop (#2262)
     */
    private static boolean setOutstanding(Flag flag, Thread thread) {
        long me = thread.threadId();
        if (!flag.loopWrote || flag.loopId != me) {
            flag.loopId = 0; // any candidate is cancelled: this stop may yet reach the loop, or it is started anew
        }
        if (flag.setterId != 0) {
            return false; // a set while one is outstanding keeps it, seen or not
        }
        HappensBefore.Stamp now = HappensBefore.current();
        flag.setterId = me;
        flag.setterName = thread.getName();
        flag.setAt = now;
        flag.seen = false;
        HappensBefore.Stamp launch = HappensBefore.launch();
        boolean firstStart = launch != flag.startedUnder; // NOPMD CompareObjectsWithEquals - one launch, one stamp
        flag.startedUnder = launch;
        EarlyStop lost = null;
        if (launch != null && firstStart) {
            for (EarlyStop stop : flag.earlyStops) {
                if (HappensBefore.ordered(stop.threadId(), stop.at(), me, now)) {
                    lost = null; // started knowing of this stop, so over the ones before it as well
                } else if (stop.at().covers(launch)) {
                    lost = stop; // meant for this launch, not for an earlier one
                }
            }
        }
        flag.earlyStops.clear();
        if (lost == null) {
            return false;
        }
        flag.overwrote(true, lost.threadName(), thread);
        return true;
    }

    /** A stop of a running flag that was not set, the thread it came from and that thread's clock then. */
    private record EarlyStop(long threadId, String threadName, HappensBefore.Stamp at) {
    }

    /** How many threads' stops one flag remembers until the loop starts. */
    private static final int MAX_EARLY_STOPS = 4;

    /**
     * {@return the method that decided on the woven store being made} The one that made it, or, when that
     * is a setter, the method of the same class that called it (#2264). A setter called from another
     * class stays the setter: what its caller does says nothing about this object's loop.
     */
    private static SiteCapture.@Nullable Site storer() {
        SiteCapture.Site store = hookCaller();
        if (store == null || !store.methodName().startsWith("set")) {
            return store;
        }
        return HOOK_WALKER.walk(frames -> frames
                .dropWhile(frame -> !isFrame(frame, store))
                .dropWhile(frame -> isFrame(frame, store))
                .findFirst()
                .filter(frame -> frame.getClassName().equals(store.className()))
                .map(SiteCapture.Site::of)
                .orElse(store));
    }

    /**
     * {@return whether the method that stored {@code false} is named like a stop} A constructor's or a
     * finished loop's own store is no request (#2262). Walks the stack, so called without a monitor.
     */
    private static boolean storedByAStop() {
        SiteCapture.Site by = hookCaller();
        if (by != null && !namesAStop(by.methodName())) {
            by = storer(); // stop() { setRunning(false); }
        }
        return by != null && namesAStop(by.methodName());
    }

    /** {@return whether {@code thread}'s clear of {@code flag} is a candidate lost stop}; holding its monitor. */
    private static boolean clearUnlessSeen(Flag flag, Thread thread) {
        long setter = flag.setterId;
        flag.setterId = 0;
        if (flag.loopWrote) {
            flag.loopId = 0; // the running flag's stop came again, or its loop ended
        }
        if (setter == 0 || flag.seen
                || HappensBefore.ordered(setter, flag.setAt, thread.threadId(), HappensBefore.current())) {
            return false; // nothing outstanding, seen, the setter's own clear, or a restart that knows of it
        }
        flag.overwrote(false, flag.setterName, thread);
        return true;
    }

    /**
     * A woven read of a volatile {@code boolean} field (#2046). A thread other than the setter
     * reading {@code true} saw the flag, so a later clear loses nothing. The thread whose store is a
     * candidate counts its reads of what it stored; its read of the other value cancels the
     * candidate, since a stop reached it after all.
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
        if (!seeing && flag.loopId != me) {
            return;
        }
        boolean firstRead = false;
        synchronized (flag) {
            if (set && flag.setterId != 0 && flag.setterId != me) {
                flag.seen = true;
            }
            if (flag.loopId == me) {
                if (set != flag.loopWrote) {
                    flag.loopId = 0;
                } else {
                    flag.loopReads++;
                    firstRead = flag.loopReads == 1 && (set || namesAStop(field));
                }
            }
        }
        if (firstRead) { // where the loop tests its flag, for #2261; outside the monitor
            SiteCapture.Site read = hookCaller();
            boolean looping = !set || (flag.startedThroughSetter ? testing(flag.startedIn) : running(flag.startedIn));
            synchronized (flag) {
                if (flag.loopId == me && !looping) {
                    flag.loopId = 0; // start() { started = true; } has returned: no loop runs under it (#2262)
                } else if (flag.loopId == me && flag.readAt == null) {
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
     * {@return whether the simple name of {@code field}, or a method's name, says that it stops something}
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

    /** The words of a field name that say {@code true} means a loop is running (#2262). */
    private static final Set<String> RUN_WORDS = Set.of(
            "run", "running", "runs", "alive", "active", "listen", "listening", "started", "polling", "looping");

    private static final Set<String> NEGATIONS = Set.of("not");

    /** Where a field name has a word boundary: before a capital, and at an underscore. */
    private static final Pattern WORDS = Pattern.compile("(?<=[a-z0-9])(?=[A-Z])|_");

    /**
     * {@return whether a whole word of {@code field}'s simple name says that {@code true} means a loop
     * is running} {@code keepRunning} does, {@code pruned}, {@code notRunning} and {@code stopRunning}
     * do not.
     */
    static boolean namesARun(String field) {
        if (namesAStop(field)) {
            return false;
        }
        boolean run = false;
        for (String word : WORDS.split(field.substring(field.lastIndexOf('.') + 1), -1)) {
            String lower = word.toLowerCase(Locale.ROOT);
            if (NEGATIONS.contains(lower)) {
                return false;
            }
            run |= RUN_WORDS.contains(lower);
        }
        return run;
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

    /** {@return whether the calling thread is still in the method that made {@code site}, by class and name} */
    private static boolean running(SiteCapture.@Nullable Site site) {
        return site != null && HOOK_WALKER.walk(frames -> frames.anyMatch(frame -> isFrame(frame, site)));
    }

    /**
     * {@return whether the read being made is a test of the flag in {@code site}'s own method, directly or
     * through an accessor} The caller of a setter may be any code of the class, and one that enables
     * another instance and then calls its methods, which check the flag, runs no loop (#2264).
     */
    private static boolean testing(SiteCapture.@Nullable Site site) {
        return site != null && HOOK_WALKER.walk(frames -> {
            List<StackWalker.StackFrame> top = frames.dropWhile(frame -> isHookFrame(frame.getClassName()))
                    .limit(2).toList();
            return !top.isEmpty() && (isFrame(top.get(0), site)
                    || (top.size() == 2 && isAccessor(top.get(0).getMethodName()) && isFrame(top.get(1), site)));
        });
    }

    private static boolean isAccessor(String method) {
        return method.startsWith("is") || method.startsWith("get");
    }

    private static boolean isFrame(StackWalker.StackFrame frame, SiteCapture.Site site) {
        return frame.getClassName().equals(site.className()) && frame.getMethodName().equals(site.methodName());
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
     * @param sites receives, for each finding, where its flag was overwritten
     */
    void describeInto(List<String> findings, Map<String, SiteCapture.Site> sites) {
        settle();
        for (Map.Entry<String, String> lost : lostFlags.entrySet()) {
            findings.add(lost.getValue());
            SiteCapture.Site site = overwrittenAt.get(lost.getKey());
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
                    site = flag.overwrittenAt;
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
                    overwrittenAt.put(entry.getKey(), site);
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
            stack = SiteCapture.stackOf(thread);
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

    /** {@return the state of {@code owner}'s {@code field}, created only when asked, never past the cap} */
    private @Nullable Flag flag(Object owner, String field, boolean create) {
        Map<String, Flag> fields = flags.get(IdentityKey.lookup(owner));
        if (fields == null) {
            if (!create || flags.size() >= MAX_FLAG_OWNERS) {
                return null;
            }
            fields = flags.computeIfAbsent(new IdentityKey(owner), k -> new ConcurrentHashMap<>(2));
        }
        Flag flag = fields.get(field);
        return flag != null || !create ? flag : fields.computeIfAbsent(field, f -> new Flag());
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
     * {@return what {@code field} of {@code owner}'s class, or of the class itself for a static field,
     * is to this rule} The JVM stores a {@code boolean} as an {@code int}, so the woven hook cannot
     * tell; the answer is cached per class and field.
     */
    private static Kind kindOf(Object owner, String field) {
        Class<?> type = owner instanceof Class<?> c ? c : owner.getClass();
        Map<String, Kind> known = KINDS.get(type);
        Kind answer = known.get(field); // the hit path allocates nothing
        return answer != null ? answer : known.computeIfAbsent(field, name -> !declaredBoolean(type, name)
                ? Kind.OTHER : namesARun(name) ? Kind.RUNNING : Kind.FLAG);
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
