package se.deversity.asynctest.diagnostics;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import org.jspecify.annotations.Nullable;

import se.deversity.asynctest.report.Violation;

/**
 * The values {@link NonAtomicConcurrentMapUpdateDetector} saw written back over an invalidation
 * (#1945): a thread finds a key absent, another thread removes that key and finds nothing, or
 * clears the map, and the first thread then puts what it loaded. When the load read the data
 * before the other thread changed it, the cache serves the old value until something invalidates
 * it again. MyBatis, Ebean, Cayenne, OpenJPA and DataNucleus each had this order.
 *
 * <p>Only a removal that found nothing counts. An eviction or an expiry removes an entry there is,
 * and a removal of a key somebody has just missed is an invalidation: its caller knows the key's
 * data changed and could not know whether a load was under way.
 *
 * <p>No lock is asked about. The removal was made between the miss and the put, so no lock both
 * threads take covered the two.
 *
 * <p>Order is taken so that a race in the recording can lose a finding but not invent one: a
 * removal reads its position before it runs and is published after it returned, and a miss reads
 * the position after its {@code get} returned.
 */
final class StaleWriteBack {

    /** How many misses a thread keeps waiting for their put; a load may miss other keys on its way. */
    private static final int REMEMBERED = 4;
    /** Invalidations kept per round, and maps with a finding kept per run; past it a new one is not. */
    private static final int MAX_KEPT = 4096;
    /** How many keys a finding names. */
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

    /** One miss waiting for its put. Touched only by its thread. */
    private static final class Miss {
        @Nullable Object map;
        @Nullable Object key;
        int round;
        long at;
    }

    /** A thread's last {@link #REMEMBERED} misses. */
    private static final class Misses {
        final @Nullable Miss[] slots = new Miss[REMEMBERED];
        int next;

        /** {@return the waiting miss of {@code key} in {@code map}, or {@code null}} */
        @SuppressWarnings("ReferenceEquality") // one map, by identity
        @Nullable Miss of(Map<?, ?> map, @Nullable Object key) {
            for (Miss miss : slots) {
                if (miss != null && miss.map == map && Objects.equals(miss.key, key)) { // NOPMD CompareObjectsWithEquals - one map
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
    private final AtomicReference<Round> current = new AtomicReference<>(new Round(Integer.MIN_VALUE));
    private final ThreadLocal<Misses> misses = ThreadLocal.withInitial(Misses::new);
    private final Map<IdentityKey, Site> sites = new ConcurrentHashMap<>();

    StaleWriteBack(UnnamedLabels labels) {
        this.labels = labels;
    }

    /** Notes that the calling thread's read of {@code key}, which has returned, found it absent. */
    void missed(Map<?, ?> map, @Nullable Object key) {
        Misses mine = misses.get();
        Miss miss = mine.of(map, key);
        if (miss == null) {
            miss = mine.oldest();
        }
        miss.map = map;
        miss.key = key;
        miss.round = SelfGuard.RoundThreads.roundNow();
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
    void invalidated(Map<?, ?> map, @Nullable Object key, boolean clear, long started) {
        Thread me = Thread.currentThread();
        Invalidation made = new Invalidation(started, me.threadId(), me.getName(), clear);
        Round round = roundFor(SelfGuard.RoundThreads.roundNow());
        if (clear) {
            if (round.clears.size() < MAX_KEPT) {
                round.clears.put(new IdentityKey(map), made);
            }
        } else if (round.keys.size() < MAX_KEPT) {
            round.keys.put(new Slot(new IdentityKey(map), key), made);
        }
    }

    private Round roundFor(int number) {
        Round round = current.get();
        while (round.number < number) {
            Round next = new Round(number);
            if (current.compareAndSet(round, next)) {
                return next;
            }
            round = current.get();
        }
        return round;
    }

    /** Judges a put of {@code key} the calling thread is about to make, or has just made, against its miss. */
    void stored(Map<?, ?> map, @Nullable Object key) {
        Miss miss = misses.get().of(map, key);
        if (miss == null) {
            return;
        }
        int number = miss.round;
        long at = miss.at;
        miss.map = null;
        miss.key = null;
        Round round = current.get();
        if (number != SelfGuard.RoundThreads.roundNow() || round.number != number) {
            return;
        }
        IdentityKey identity = new IdentityKey(map);
        Invalidation by = overtook(round.keys.get(new Slot(identity, key)), at);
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
            String label = labels.of(map, map.getClass().getSimpleName());
            String firstAt = SiteCapture.capture().map(where -> " (first put back at " + where.render() + ")").orElse("");
            site = sites.computeIfAbsent(identity, k -> new Site(label, firstAt));
        }
        site.count.incrementAndGet();
        if (site.keys.size() < KEYS_SHOWN) {
            site.keys.add(labels.textOf(key));
        }
        site.writers.add(Thread.currentThread().getName());
        site.invalidators.add(by.threadName());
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
                            + " absent, another thread then %s (%s), and the first put its value (%s). If that value"
                            + " was read before the data behind the key changed, the map now serves the old one and"
                            + " the invalidation is lost. Load inside computeIfAbsent, which a remove of the key"
                            + " waits for, or take a version before the load and drop the value when it moved"
                            + SelfGuard.REPORT_NOTE + ".",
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
