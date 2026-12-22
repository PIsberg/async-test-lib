package se.deversity.asynctest.diagnostics;

import java.time.Instant;
import java.util.Arrays;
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
 * <p>A walk is over once its thread stores, looks a key up or asks the size of the map: what it
 * clears after that, it cleared for a reason of its own. A removal is the walk's own work and ends
 * nothing. An entry another thread takes out again before the clear was not lost.
 *
 * <p>No lock is asked about. The entry went in between the walk and the clear, so no lock both
 * threads take covered the two.
 *
 * <p>A put reads the walks under way before it calls the map, so one that began before the walk
 * never counts, and says so only once it returned, so one the clear may have missed never does.
 */
final class SnapshotThenClear {

    /** Maps walked in one round, and maps with a finding in a run; past it a new one is not kept. */
    private static final int MAX_MAPS = 4096;
    /** How many late entries one walk keeps; the count in the report stops there. */
    private static final int MAX_LATE = 64;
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

    /** The walks of one map under way, one per thread; the array is replaced, never changed. */
    private static final class Walks {
        volatile Walk[] walks = {};

        /** Starts the calling thread's walk, in place of an earlier one. */
        synchronized void begin() {
            Walk mine = new Walk();
            Walk[] others = without(mine.threadId);
            Walk[] all = Arrays.copyOf(others, others.length + 1);
            all[others.length] = mine;
            walks = all;
        }

        /** {@return the calling thread's walk, which ends here, or {@code null}} */
        @Nullable Walk end() {
            long me = Thread.currentThread().threadId();
            for (Walk walk : walks) {
                if (walk.threadId == me) {
                    synchronized (this) {
                        walks = without(me);
                    }
                    return walk;
                }
            }
            return null;
        }

        private Walk[] without(long threadId) {
            return Arrays.stream(walks).filter(walk -> walk.threadId != threadId).toArray(Walk[]::new);
        }
    }

    /** The maps walked in one round. Bodies of different rounds never overlapped. */
    private static final class Round {
        final int number;
        final Map<IdentityKey, Walks> maps = new ConcurrentHashMap<>();

        Round(int number) {
            this.number = number;
        }
    }

    /** One map that was cleared over late entries. */
    private static final class Site {
        final String label;
        final String firstAt;
        final AtomicInteger count = new AtomicInteger();
        final Set<String> keys = ConcurrentHashMap.newKeySet();
        final Set<String> clearers = ConcurrentHashMap.newKeySet();
        final Set<String> writers = ConcurrentHashMap.newKeySet();

        Site(String label, String firstAt) {
            this.label = label;
            this.firstAt = firstAt;
        }
    }

    private final UnnamedLabels labels;
    private volatile Round current = new Round(Integer.MIN_VALUE);
    private final Map<IdentityKey, Site> sites = new ConcurrentHashMap<>();

    SnapshotThenClear(UnnamedLabels labels) {
        this.labels = labels;
    }

    /** Notes that the calling thread is about to take a view of {@code map}. */
    void walked(Map<?, ?> map) {
        Round round = roundFor(SelfGuard.RoundThreads.roundNow());
        Walks walks = round.maps.get(new IdentityKey(map));
        if (walks == null) {
            if (round.maps.size() >= MAX_MAPS) {
                return;
            }
            walks = round.maps.computeIfAbsent(new IdentityKey(map), ignored -> new Walks());
        }
        walks.begin();
    }

    /** {@return the walks of {@code map} under way in this round, or {@code null}} */
    private @Nullable Walks of(Map<?, ?> map) {
        Round round = current;
        if (round.maps.isEmpty() || round.number != SelfGuard.RoundThreads.roundNow()) {
            return null;
        }
        return round.maps.get(new IdentityKey(map));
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
        Walk[] underWay = walks.walks;
        return underWay.length == 0 ? null : underWay;
    }

    /** Notes that the store that was given {@code underWay} added an entry for {@code key}. */
    void late(Object underWay, Map<?, ?> map, @Nullable Object key) {
        Object named = StaleWriteBack.named(map, key);
        if (named == null) {
            return;
        }
        for (Walk walk : (Walk[]) underWay) {
            if (walk.late.size() < MAX_LATE) {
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
        for (Walk walk : walks.walks) {
            if (!walk.late.isEmpty()) {
                Object named = StaleWriteBack.named(map, key);
                if (named != null) {
                    walk.late.remove(new Late(named));
                }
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
        for (Walk other : walks.walks) {
            other.late.clear(); // this clear takes them, whatever the other thread does next
        }
        if (mine == null || mine.late.isEmpty()) {
            return;
        }
        if (map.getClass() == ConcurrentHashMap.class) {
            // An iterator's remove names no key here, so the map is asked whether the entry is still there.
            mine.late.keySet().removeIf(late -> !(late.key() instanceof IdentityKey) && !map.containsKey(late.key()));
        }
        if (!mine.late.isEmpty()) {
            note(map, mine.late);
        }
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
        IdentityKey identity = new IdentityKey(map);
        Site site = sites.get(identity);
        if (site == null) {
            if (sites.size() >= MAX_MAPS) {
                return;
            }
            String label = labels.ofType(map);
            String firstAt = SiteCapture.capture().map(where -> " (first cleared at " + where.render() + ")").orElse("");
            site = sites.computeIfAbsent(identity, k -> new Site(label, firstAt));
        }
        site.count.incrementAndGet();
        add(site.clearers, Thread.currentThread().getName());
        for (Map.Entry<Late, String> entry : late.entrySet()) {
            add(site.writers, entry.getValue());
            Object key = entry.getKey().key();
            add(site.keys, labels.textOf(key instanceof IdentityKey identified ? identified.referent() : key));
        }
    }

    private static void add(Set<String> names, String name) {
        if (names.size() < NAMES_SHOWN) {
            names.add(name);
        }
    }

    /** Adds one finding per map to {@code report}. */
    void addTo(NonAtomicConcurrentMapUpdateDetector.Report report) {
        for (Site site : sites.values()) {
            List<String> keys = site.keys.stream().sorted().map(k -> "'" + k + "'").toList();
            int count = site.count.get();
            String msg = String.format("Cleared after a walk on %s%s: %d time(s) a thread (such as %s) walked the map"
                            + " and then cleared it, and an entry another thread (such as %s) had put in after the walk"
                            + " began, key(s) %s, went with it. If the walk closes, flushes or counts each entry, that"
                            + " one may have been thrown away without it. Remove each entry as it is handled, with"
                            + " remove(key) or the iterator, and go round until the map is empty, or swap in a new map"
                            + " and walk the old one. If the walk and the clear have nothing to do with each other,"
                            + " nothing was lost.",
                    site.label, site.firstAt, count, String.join(", ", site.clearers),
                    String.join(", ", site.writers), String.join(", ", keys));
            report.violations.add(msg);
            report.structuredViolations.add(new Violation("NonAtomicConcurrentMapUpdate", IssueSeverity.MEDIUM, msg,
                    List.of(), Map.of("map", site.label, "operation", "walk-then-clear", "count", count),
                    Instant.now()));
            // The order was seen; whether the walk was there to handle each entry was not (#2013).
            report.grades.add(new GradedFindings.Grade(IssueSeverity.MEDIUM, TrustTier.PROMPT, msg,
                    DetectorTrust.Evidence.HEURISTIC));
        }
    }
}
