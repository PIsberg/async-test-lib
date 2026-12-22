package se.deversity.asynctest.diagnostics;

import java.time.Instant;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.jspecify.annotations.Nullable;

import se.deversity.asynctest.report.Violation;

/**
 * The values {@link NonAtomicConcurrentMapUpdateDetector} saw written back over an invalidation
 * (#1945): a thread finds a key absent, another thread removes that key and finds nothing, or
 * clears the map, and the first thread then puts what it loaded. When the load read the data
 * before the other thread changed it, the cache serves the old value until something invalidates
 * it again. MyBatis's second-level cache has this order (#1888).
 *
 * <p>A removal of a key counts only when it found nothing. An eviction or an expiry removes an
 * entry there is, and a removal of a key somebody has just missed is an invalidation: its caller
 * knows the key's data changed and could not know whether a load was under way. A clear counts
 * unless its thread had just asked the map's size, which is how a cache bounds itself.
 *
 * <p>Keys are compared as {@link #named} says, never by a call the map itself would not make: a
 * key's own {@code equals} or {@code hashCode} may throw, or not end.
 *
 * <p>No lock is asked about. The removal was made between the miss and the put, so no lock both
 * threads take covered the two.
 *
 * <p>Order is taken so that a race in the recording can lose a finding but not invent one: a
 * removal reads its position before it runs and is published after it returned, and a miss reads
 * the position after its {@code get} returned.
 */
final class StaleWriteBack {

    /** How many misses in one map a thread keeps waiting for their put; a load may miss other keys on its way. */
    private static final int REMEMBERED = 4;
    /** How many maps one thread keeps misses of in one round. */
    private static final int MAX_MAPS = 256;
    /** Invalidations kept per round, and maps with a finding kept per run; past it a new one is not. */
    private static final int MAX_KEPT = 4096;
    /** How many keys, and how many threads on each side, a finding names. */
    private static final int KEYS_SHOWN = 5;

    /** One key of one map, by the map's identity. */
    private record Slot(IdentityKey map, @Nullable Object key) { }

    /** A removal that found nothing, or a clear when {@code clear} is set. */
    private record Invalidation(long started, long threadId, String threadName, boolean clear) { }

    /** The invalidations of one round. Bodies of different rounds never overlapped. */
    private static final class Round {
        final int number;
        final Map<Slot, Invalidation> keys = new ConcurrentHashMap<>();
        final Map<IdentityKey, Invalidation> clears = new ConcurrentHashMap<>();

        Round(int number) {
            this.number = number;
        }
    }

    /** One miss waiting for its put, its key as {@link #named} gives it. */
    private static final class Miss {
        boolean waiting;
        @Nullable Object key;
        int hash;
        long at;
    }

    /** One thread's last {@link #REMEMBERED} misses in one map. */
    private static final class MapMisses {
        final @Nullable Miss[] slots = new Miss[REMEMBERED];
        int next;

        /** {@return the waiting miss of the key {@code named}, or {@code null}} */
        @Nullable Miss of(@Nullable Object named) {
            int hash = Objects.hashCode(named);
            for (Miss miss : slots) {
                if (miss != null && miss.waiting && miss.hash == hash && Objects.equals(miss.key, named)) {
                    return miss;
                }
            }
            return null;
        }

        /** {@return the slot a new miss goes in: the oldest one} */
        Miss oldest() {
            Miss miss = slots[next];
            if (miss == null) {
                miss = new Miss();
                slots[next] = miss;
            }
            next = (next + 1) % REMEMBERED;
            return miss;
        }
    }

    /**
     * What one thread looked for in vain this round, per map: a load looks in many maps of its own
     * before it stores, so a few slots for all of them would forget the one that matters. Touched
     * only by its thread, and emptied when the thread's next round begins.
     */
    private static final class Misses {
        /** The map whose size was this thread's last call here, {@code null} when it was another call. */
        @Nullable Object sized;
        private int round = Integer.MIN_VALUE;
        private @Nullable IdentityHashMap<Object, MapMisses> perMap; // NOPMD LooseCoupling - identity is the point

        /** {@return this round's misses in {@code map}, or {@code null} when it has none} */
        @Nullable MapMisses in(Map<?, ?> map) {
            IdentityHashMap<Object, MapMisses> maps = perMap; // NOPMD LooseCoupling
            return maps == null || round != SelfGuard.RoundThreads.roundNow() ? null : maps.get(map);
        }

        /** {@return where a miss in {@code map} goes, or {@code null} when too many maps are kept} */
        @Nullable MapMisses make(Map<?, ?> map) {
            int now = SelfGuard.RoundThreads.roundNow();
            IdentityHashMap<Object, MapMisses> maps = perMap; // NOPMD LooseCoupling
            if (maps == null) {
                maps = new IdentityHashMap<>(8);
                perMap = maps;
            } else if (round != now) {
                maps.clear();
            }
            round = now;
            MapMisses found = maps.get(map);
            if (found == null && maps.size() < MAX_MAPS) {
                found = new MapMisses();
                maps.put(map, found);
            }
            return found;
        }
    }

    /** One map with stale write-backs. */
    private static final class Site {
        final String label;
        final String firstAt;
        final AtomicInteger count = new AtomicInteger();
        final Set<String> keys = ConcurrentHashMap.newKeySet();
        final Set<String> writers = ConcurrentHashMap.newKeySet();
        final Set<String> invalidators = ConcurrentHashMap.newKeySet();
        volatile boolean removed;
        volatile boolean cleared;

        Site(String label, String firstAt) {
            this.label = label;
            this.firstAt = firstAt;
        }
    }

    private final UnnamedLabels labels;
    /** The position the last invalidation took. */
    private final AtomicLong order = new AtomicLong();
    private volatile Round current = new Round(Integer.MIN_VALUE);
    private final ThreadLocal<Misses> misses = ThreadLocal.withInitial(Misses::new);
    private final Map<IdentityKey, Site> sites = new ConcurrentHashMap<>();

    StaleWriteBack(UnnamedLabels labels) {
        this.labels = labels;
    }

    /**
     * {@return what stands for {@code key} here} The key itself for a JDK value type, which any map
     * may be asked about, and for any key of a JDK map that hashes its keys, which has just called
     * the same methods; else its identity, so a sorted map or an {@code IdentityHashMap} never makes
     * the detector call a key's own {@code equals} or {@code hashCode}.
     */
    private static @Nullable Object named(Map<?, ?> map, @Nullable Object key) {
        if (key == null) {
            return null;
        }
        Class<?> hashed = map.getClass();
        Class<?> type = key.getClass();
        boolean comparable = hashed == ConcurrentHashMap.class || hashed == java.util.HashMap.class
                || hashed == java.util.LinkedHashMap.class || hashed == java.util.Hashtable.class
                || (!(map instanceof IdentityHashMap)
                && (type == String.class || type == Long.class || type == Integer.class || type == java.util.UUID.class));
        return comparable ? key : new IdentityKey(key);
    }

    /** Notes that the calling thread's last call was {@code map.size()}: a clear next bounds the map. */
    void sized(Map<?, ?> map) {
        misses.get().sized = map;
    }

    /**
     * Drops the calling thread's miss of {@code key}: the thread has read the key's value since, or
     * let the map compute it, so what it puts next does not come from a load before that.
     */
    void settled(Map<?, ?> map, @Nullable Object key) {
        Misses mine = misses.get();
        mine.sized = null;
        MapMisses inMap = mine.in(map);
        Miss miss = inMap == null ? null : inMap.of(named(map, key));
        if (miss != null) {
            miss.waiting = false;
            miss.key = null;
        }
    }

    /** Notes that the calling thread's read of {@code key}, which has returned, found it absent. */
    void missed(Map<?, ?> map, @Nullable Object key) {
        Misses mine = misses.get();
        mine.sized = null;
        MapMisses inMap = mine.make(map);
        if (inMap == null) {
            return;
        }
        Object named = named(map, key);
        Miss miss = inMap.of(named);
        if (miss == null) {
            miss = inMap.oldest();
        }
        miss.waiting = true;
        miss.key = named;
        miss.hash = Objects.hashCode(named);
        miss.at = order.get();
    }

    /** {@return the position of a removal or clear about to run, for {@link #invalidated}} */
    long invalidationStarts() {
        return order.incrementAndGet();
    }

    /**
     * Notes that a removal of {@code key} returned and had found nothing, or, when {@code clear} is
     * set, that a clear of {@code map} returned.
     */
    @SuppressWarnings("ReferenceEquality") // one map, by identity
    void invalidated(Map<?, ?> map, @Nullable Object key, boolean clear, long started) {
        Misses mine = misses.get();
        boolean bounding = clear && mine.sized == map; // NOPMD CompareObjectsWithEquals - one map
        mine.sized = null;
        if (bounding) {
            return;
        }
        Thread me = Thread.currentThread();
        Invalidation made = new Invalidation(started, me.threadId(), me.getName(), clear);
        Round round = roundFor(SelfGuard.RoundThreads.roundNow());
        if (clear) {
            if (round.clears.size() < MAX_KEPT) {
                round.clears.put(new IdentityKey(map), made);
            }
        } else if (round.keys.size() < MAX_KEPT) {
            round.keys.put(new Slot(new IdentityKey(map), named(map, key)), made);
        }
    }

    private Round roundFor(int number) {
        Round round = current;
        if (round.number >= number) {
            return round;
        }
        return newRound(number);
    }

    private synchronized Round newRound(int number) {
        if (current.number < number) {
            current = new Round(number);
        }
        return current;
    }

    /** Judges a put of {@code key} the calling thread is about to make, or has just made, against its miss. */
    void stored(Map<?, ?> map, @Nullable Object key) {
        Misses mine = misses.get();
        mine.sized = null;
        MapMisses inMap = mine.in(map);
        if (inMap == null) {
            return;
        }
        Object named = named(map, key);
        Miss miss = inMap.of(named);
        if (miss == null) {
            return;
        }
        long at = miss.at;
        miss.waiting = false;
        miss.key = null;
        Round round = current;
        if (round.number != mine.round) {
            return;
        }
        IdentityKey identity = new IdentityKey(map);
        Invalidation by = overtook(round.keys.get(new Slot(identity, named)), at);
        if (by == null) {
            by = overtook(round.clears.get(identity), at);
        }
        if (by != null) {
            note(identity, map, key, by);
        }
    }

    /** {@return {@code made} when another thread started it after position {@code at}, else {@code null}} */
    private static @Nullable Invalidation overtook(@Nullable Invalidation made, long at) {
        return made != null && made.started() > at && made.threadId() != Thread.currentThread().threadId()
                ? made : null;
    }

    private void note(IdentityKey identity, Map<?, ?> map, @Nullable Object key, Invalidation by) {
        Site site = sites.get(identity);
        if (site == null) {
            if (sites.size() >= MAX_KEPT) {
                return;
            }
            Class<?> type = map.getClass();
            // An anonymous subclass, such as an LRU LinkedHashMap, has no name of its own.
            String label = labels.of(map, (type.isAnonymousClass() ? type.getSuperclass() : type).getSimpleName());
            String firstAt = SiteCapture.capture().map(where -> " (first put back at " + where.render() + ")").orElse("");
            site = sites.computeIfAbsent(identity, k -> new Site(label, firstAt));
        }
        site.count.incrementAndGet();
        if (site.keys.size() < KEYS_SHOWN) {
            site.keys.add(labels.textOf(key));
        }
        if (site.writers.size() < KEYS_SHOWN) {
            site.writers.add(Thread.currentThread().getName());
        }
        if (site.invalidators.size() < KEYS_SHOWN) {
            site.invalidators.add(by.threadName());
        }
        if (by.clear()) {
            site.cleared = true;
        } else {
            site.removed = true;
        }
    }

    /** Adds one finding per map to {@code report}. */
    void addTo(NonAtomicConcurrentMapUpdateDetector.Report report) {
        for (Site site : sites.values()) {
            List<String> keys = site.keys.stream().sorted().map(k -> "'" + k + "'").toList();
            int count = site.count.get();
            String how = site.removed && site.cleared ? "removed the key, finding nothing, or cleared the map"
                    : site.cleared ? "cleared the map" : "removed the key, finding nothing";
            String msg = String.format("Stale write-back on %s%s for key(s) %s%s: %d time(s) a thread found the key"
                            + " absent, another thread then %s (such as %s), and the first put its value (such as %s). If that value"
                            + " was read before the data behind the key changed, the map now serves the old one and"
                            + " the invalidation is lost. Load inside computeIfAbsent, which a remove of the key"
                            + " waits for, or take a version before the load and drop the value when it moved. A"
                            + " clear that only frees room invalidates nothing.",
                    site.label, site.firstAt, String.join(", ", keys),
                    count > keys.size() && keys.size() == KEYS_SHOWN ? " and others" : "", count, how,
                    String.join(", ", site.invalidators), String.join(", ", site.writers));
            report.violations.add(msg);
            report.structuredViolations.add(new Violation("NonAtomicConcurrentMapUpdate", IssueSeverity.MEDIUM, msg,
                    List.of(), Map.of("map", site.label, "operation", "stale-write-back", "count", count),
                    Instant.now()));
            // The order was seen; whether the value was read before the change was not (#1945).
            report.grades.add(new GradedFindings.Grade(IssueSeverity.MEDIUM, TrustTier.PROMPT, msg,
                    DetectorTrust.Evidence.HEURISTIC));
        }
    }
}
