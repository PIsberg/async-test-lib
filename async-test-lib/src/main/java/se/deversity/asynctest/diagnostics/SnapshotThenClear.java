package se.deversity.asynctest.diagnostics;

import java.lang.ref.ReferenceQueue;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import org.jspecify.annotations.Nullable;

import se.deversity.asynctest.report.Violation;

/**
 * The entries {@link NonAtomicConcurrentMapUpdateDetector} saw cleared by a thread whose walk of the
 * map may never have reached them (#2013): a thread takes a view of a map ({@code values()},
 * {@code entrySet()}, {@code keySet()}), another thread puts a new entry in, and the first thread
 * clears the map. When the walk was there to close, flush or count each entry, the late one was
 * thrown away without that. Quarkus ArC destroys its shared contexts in this order, and a bean
 * created meanwhile loses its {@code @PreDestroy}.
 *
 * <p>A walk is over once its thread stores, looks up a key that is not there or asks the size of the
 * map: what it clears after that, it cleared for a reason of its own. A removal and a lookup that finds
 * its key are the walk's own work, as in a loop over {@code keySet()} that gets each value, and end
 * nothing. An entry the walking thread looked up was seen, and one another thread takes out again
 * before the clear was not lost.
 *
 * <p>A walk begins when the view is taken, since a copy such as {@code new ArrayList<>(map.values())}
 * reads it out of the hooks' sight, and begins again when woven code iterates the view: a view taken
 * before a lock and walked under it is walked from there. No lock is asked about. The entry went in
 * between the walk and the clear, so no lock both threads take covered the two.
 *
 * <p>A put reads the walks under way before it calls the map, so one that began before the walk
 * never counts, and says so only once it returned, so one the clear may have missed never does. Which
 * entries an iterator handed out is not seen, and that of a concurrent map may reach a late one.
 */
final class SnapshotThenClear {

    /** Maps walked in one round, and places with a finding in a run; past it a new one is not kept. */
    private static final int MAX_MAPS = 4096;
    /** How many late entries one walk keeps; the count in the report stops there. */
    private static final int MAX_LATE = 64;
    /** How many keys of a {@code putAll} are looked up beforehand, so a bulk refresh stays one. */
    private static final int MAX_ASKED = 256;
    /** How many keys, and how many threads on each side, a finding names. */
    private static final int NAMES_SHOWN = 5;

    /** A key as {@link StaleWriteBack#named} gives it, compared without letting its {@code equals} escape. */
    private record Late(Object key) {
        @Override
        public boolean equals(@Nullable Object o) {
            return o instanceof Late other && StaleWriteBack.same(key, other.key);
        }

        @Override
        public int hashCode() {
            return Objects.hashCode(key);
        }
    }

    /** One thread's walk of one map, and the entries that came after it, each with the thread that put it. */
    private static final class Walk {
        final long threadId = Thread.currentThread().threadId();
        final Map<Late, String> late = new ConcurrentHashMap<>();
    }

    /** The walks of one map under way, one per thread; the list is replaced, never changed. */
    private static final class Walks {
        volatile List<Walk> underWay = List.of();

        /** Starts the calling thread's walk, in place of an earlier one. */
        synchronized void begin() {
            Walk mine = new Walk();
            List<Walk> all = without(mine.threadId);
            all.add(mine);
            underWay = all;
        }

        /** {@return the calling thread's walk, which ends here, or {@code null}} */
        @Nullable Walk end() {
            long me = Thread.currentThread().threadId();
            for (Walk walk : underWay) {
                if (walk.threadId == me) {
                    synchronized (this) {
                        underWay = without(me);
                    }
                    return walk;
                }
            }
            return null;
        }

        private List<Walk> without(long threadId) {
            List<Walk> others = new ArrayList<>(underWay.size() + 1);
            for (Walk walk : underWay) {
                if (walk.threadId != threadId) {
                    others.add(walk);
                }
            }
            return others;
        }
    }

    /**
     * The view a thread took last, and the map it shows; both {@code null} before one and after a clear.
     * Held strongly, so each thread keeps at most one map until its next view, its clear or its end.
     */
    private static final class LastView {
        @Nullable Object view;
        @Nullable Map<?, ?> map;
    }

    /** The maps walked in one round. Bodies of different rounds never overlapped. */
    private static final class Round {
        final int number;
        /** By {@link IdentityKey.Weak}, so the maps a body made and dropped are not all kept by having been walked. */
        final Map<Object, Walks> maps = new ConcurrentHashMap<>();

        Round(int number) {
            this.number = number;
        }
    }

    /** One place that cleared maps over late entries; a container may make a new map for each round. */
    private static final class Site {
        final String at;
        final Set<String> maps = ConcurrentHashMap.newKeySet();
        final AtomicInteger count = new AtomicInteger();
        final Set<String> keys = ConcurrentHashMap.newKeySet();
        final Set<String> clearers = ConcurrentHashMap.newKeySet();
        final Set<String> writers = ConcurrentHashMap.newKeySet();

        Site(String at) {
            this.at = at;
        }
    }

    private final UnnamedLabels labels;
    private volatile Round current = new Round(Integer.MIN_VALUE);
    private final ReferenceQueue<Object> collected = new ReferenceQueue<>();
    private final ThreadLocal<LastView> lastView = ThreadLocal.withInitial(LastView::new);
    /** By the place of the clear, or by the map's label where no place is known. */
    private final Map<String, Site> sites = new ConcurrentHashMap<>();

    SnapshotThenClear(UnnamedLabels labels) {
        this.labels = labels;
    }

    /**
     * Notes that the calling thread took {@code view} of {@code map}, or walks the map itself when
     * {@code view} is {@code null}. Not a {@code WeakHashMap}, whose late keys would be kept alive.
     */
    void walked(Map<?, ?> map, @Nullable Object view) {
        if (map instanceof java.util.WeakHashMap) {
            return;
        }
        if (view != null) {
            LastView last = lastView.get();
            last.view = view;
            last.map = map;
        }
        Round round = roundFor(SelfGuard.RoundThreads.roundNow());
        Walks walks = round.maps.get(IdentityKey.lookup(map));
        if (walks == null) {
            for (Object dead = collected.poll(); dead != null; dead = collected.poll()) {
                round.maps.remove(dead);
            }
            if (round.maps.size() >= MAX_MAPS) {
                return;
            }
            walks = round.maps.computeIfAbsent(new IdentityKey.Weak(map, collected), ignored -> new Walks());
        }
        walks.begin();
    }

    /**
     * Notes what the calling thread took {@code view} for, when it is the one it took last: the walk
     * begins here when it iterates the view, and there was none when it asks the view for one element.
     */
    @SuppressWarnings("ReferenceEquality") // the view itself, not an equal collection
    void used(Object view, boolean iterates) {
        LastView last = lastView.get();
        Map<?, ?> map = last.map;
        if (map != null && last.view == view) { // NOPMD CompareObjectsWithEquals - the view itself
            if (iterates) {
                walked(map, null);
            } else {
                leftOff(map);
            }
        }
    }

    /** {@return the walks of {@code map} under way in this round, or {@code null}} */
    private @Nullable Walks of(Map<?, ?> map) {
        Round round = current;
        if (round.maps.isEmpty() || round.number != SelfGuard.RoundThreads.roundNow()) {
            return null;
        }
        return round.maps.get(IdentityKey.lookup(map));
    }

    /**
     * {@return what a store about to call {@code map} hands {@link #late} when it added an entry, or
     * {@code null} when nobody walks the map} The storing thread's own walk is over.
     */
    @Nullable Object storing(Map<?, ?> map) {
        Walks walks = of(map);
        if (walks == null) {
            return null;
        }
        walks.end();
        List<Walk> underWay = walks.underWay;
        return underWay.isEmpty() ? null : underWay;
    }

    /** {@return whether any thread, the calling one too, has a walk of {@code map} under way} */
    boolean isWalked(Map<?, ?> map) {
        Walks walks = of(map);
        return walks != null && !walks.underWay.isEmpty();
    }

    /** Notes that the store that was given {@code underWay} added an entry for {@code key}. */
    void late(Object underWay, Map<?, ?> map, @Nullable Object key) {
        Object named = StaleWriteBack.named(map, key);
        if (named == null) {
            return;
        }
        for (Object each : (List<?>) underWay) {
            if (each instanceof Walk walk && walk.late.size() < MAX_LATE) {
                walk.late.put(new Late(named), Thread.currentThread().getName());
            }
        }
    }

    /** Notes that {@code key} was removed: an entry for it was not lost to the clear. */
    void removed(Map<?, ?> map, @Nullable Object key) {
        Walks walks = of(map);
        if (walks == null) {
            return;
        }
        for (Walk walk : walks.underWay) {
            forget(walk, map, key);
        }
    }

    /** Notes that the calling thread looked {@code key} up and found it: its walk has seen that entry. */
    void found(Map<?, ?> map, @Nullable Object key) {
        Walks walks = of(map);
        if (walks == null) {
            return;
        }
        long me = Thread.currentThread().threadId();
        for (Walk walk : walks.underWay) {
            if (walk.threadId == me) {
                forget(walk, map, key);
            }
        }
    }

    private static void forget(Walk walk, Map<?, ?> map, @Nullable Object key) {
        if (!walk.late.isEmpty()) {
            Object named = StaleWriteBack.named(map, key);
            if (named != null) {
                walk.late.remove(new Late(named));
            }
        }
    }

    /** Notes that the calling thread did something else with {@code map}: its walk is over. */
    void leftOff(Map<?, ?> map) {
        Walks walks = of(map);
        if (walks != null) {
            walks.end();
        }
    }

    /** Judges a {@code clear} the calling thread is about to make against its walk. */
    void clearing(Map<?, ?> map) {
        Walks walks = of(map);
        if (walks == null) {
            return;
        }
        Walk mine = walks.end();
        LastView last = lastView.get();
        last.view = null;
        last.map = null;
        for (Walk other : walks.underWay) {
            other.late.clear(); // this clear takes them, whatever the other thread does next
        }
        if (mine == null || mine.late.isEmpty()) {
            return;
        }
        if (answers(map)) {
            // An iterator's remove or a poll names no key here, so the map is asked whether the entry is
            // still there. A key held by identity could not be found, and is not asked about.
            mine.late.keySet().removeIf(late -> !(late.key() instanceof IdentityKey) && !holds(map, late.key()));
        }
        if (!mine.late.isEmpty()) {
            note(map, mine.late);
        }
    }

    /** {@return whether {@code map} is one of the JDK's, whose {@code containsKey} changes nothing and takes no lock} */
    private static boolean answers(Map<?, ?> map) {
        Class<?> type = map.getClass();
        return type == ConcurrentHashMap.class || type == java.util.HashMap.class
                || type == java.util.LinkedHashMap.class
                || type == java.util.concurrent.ConcurrentSkipListMap.class;
    }

    /** {@return whether {@code map} has {@code key}, {@code false} when asking fails: a clear asks no key anything} */
    private static boolean holds(Map<?, ?> map, Object key) {
        try {
            return map.containsKey(key);
        } catch (RuntimeException | StackOverflowError unanswered) { // NOPMD AvoidCatchingGenericException - a user's equals
            return false;
        }
    }

    /**
     * {@return those of the first {@link #MAX_ASKED} {@code keys} that {@code map} lacks, none when it cannot
     * be asked} A key a sorted map would compare in code of its own is left out, as {@link StaleWriteBack#named}
     * does it; a hashed one is hashed once more than the store does.
     */
    static List<Object> lacks(Map<?, ?> map, List<Object> keys) {
        if (!answers(map)) {
            return List.of();
        }
        List<Object> lacking = new ArrayList<>();
        for (Object key : keys.subList(0, Math.min(keys.size(), MAX_ASKED))) {
            Object named = StaleWriteBack.named(map, key);
            if (named != null && !(named instanceof IdentityKey) && !holds(map, key)) {
                lacking.add(key);
            }
        }
        return lacking;
    }

    private Round roundFor(int number) {
        Round round = current;
        return round.number >= number ? round : newRound(number);
    }

    private synchronized Round newRound(int number) {
        if (current.number < number) {
            current = new Round(number);
        }
        return current;
    }

    private void note(Map<?, ?> map, Map<Late, String> late) {
        String label = labels.ofType(map);
        String at = SiteCapture.capture().map(where -> " (cleared at " + where.render() + ")").orElse("");
        String key = at.isEmpty() ? label : at;
        if (sites.size() >= MAX_MAPS && !sites.containsKey(key)) {
            return;
        }
        Site site = sites.computeIfAbsent(key, k -> new Site(at));
        site.count.incrementAndGet();
        add(site.maps, label);
        add(site.clearers, Thread.currentThread().getName());
        for (Map.Entry<Late, String> entry : late.entrySet()) {
            add(site.writers, entry.getValue());
            Object lost = entry.getKey().key();
            add(site.keys, labels.textOf(lost instanceof IdentityKey identified ? identified.referent() : lost));
        }
    }

    private static void add(Set<String> names, String name) {
        if (names.size() < NAMES_SHOWN) {
            names.add(name);
        }
    }

    /** Adds one finding per place to {@code report}. */
    void addTo(NonAtomicConcurrentMapUpdateDetector.Report report) {
        for (Site site : sites.values()) {
            List<String> keys = site.keys.stream().sorted().map(k -> "'" + k + "'").toList();
            List<String> maps = site.maps.stream().sorted().toList();
            int count = site.count.get();
            String msg = String.format("Cleared after a walk on %s%s: %d time(s) a thread (such as %s) walked the map"
                            + " and then cleared it, and an entry another thread (such as %s) had put in after the walk"
                            + " began, key(s) %s, went with it. If the walk closes, flushes or counts each entry, that"
                            + " one may have been thrown away without it, unless the walk still reached it. Remove each entry as it is handled, with"
                            + " remove(key) or the iterator, and go round until the map is empty, or swap in a new map"
                            + " and walk the old one. If the walk and the clear have nothing to do with each other,"
                            + " nothing was lost.",
                    String.join(", ", maps), site.at, count, String.join(", ", site.clearers),
                    String.join(", ", site.writers), String.join(", ", keys));
            report.violations.add(msg);
            report.structuredViolations.add(new Violation("NonAtomicConcurrentMapUpdate", IssueSeverity.MEDIUM, msg,
                    List.of(), Map.of("map", String.join(", ", maps), "operation", "walk-then-clear", "count", count),
                    Instant.now()));
            // The order was seen; whether the walk was there to handle each entry was not (#2013).
            report.grades.add(new GradedFindings.Grade(IssueSeverity.MEDIUM, TrustTier.PROMPT, msg,
                    DetectorTrust.Evidence.HEURISTIC));
        }
    }
}
