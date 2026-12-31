package se.deversity.asynctest.diagnostics;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import org.jspecify.annotations.Nullable;

import se.deversity.asynctest.diagnostics.NonAtomicConcurrentMapUpdateDetector.Site;
import se.deversity.asynctest.report.Violation;

/**
 * The members {@link NonAtomicConcurrentMapUpdateDetector} saw lost when another thread unlinked the live collection
 * holding them (#1955): the collections read out of a concurrent map, each thread's adds to them and reads of them, and
 * the removals that took one out of the map with a member in it. The rules are on the detector's hooks, one for each
 * method here.
 */
final class LostMembers {

    private final UnnamedLabels unnamedLabels;

    LostMembers(UnnamedLabels unnamedLabels) {
        this.unnamedLabels = unnamedLabels;
    }

    /** How many collections held as concurrent-map values one run follows. */
    static final int MAX_HELD_VALUES = 4096;
    /** How many threads' marks one followed collection keeps. */
    static final int MAX_MARKS = 256;
    /** How many lost members one finding names; the count stays exact. */
    static final int MAX_LOST_SHOWN = 8;

    /**
     * Set once this detector saw a collection as a concurrent map's value, so a woven {@code add}
     * on any other collection costs one volatile read until then.
     */
    private volatile boolean valuesWatched;

    /** One thread's last add to a followed collection and its last read of it out of the map. */
    private static final class Mark {
        final String threadName;
        volatile long addOrder;
        volatile @Nullable Object added;
        volatile long readOrder;
        /**
         * The number this thread's last woven {@code isEmpty} that found the collection empty took
         * before it asked (#2115), or 0 once the thread found it holding something since, through a
         * later {@code isEmpty}, a {@code poll} or {@code peek} that returned an element, or an add of
         * its own.
         */
        volatile long emptyOrder;
        /** The round {@link #emptyOrder} was taken in: a check from an earlier round decides nothing. */
        volatile int emptyRound;
        /** This thread's last add under the key the collection was read under (#2101), once it added. */
        volatile java.util.concurrent.atomic.@Nullable AtomicLong keyAdds;

        Mark(String threadName) {
            this.threadName = threadName;
        }
    }

    /** A collection read out of a concurrent map: where it was mapped, and each thread's marks. */
    private static final class Held {
        final Site site;
        final String mapLabel;
        /** Keyed by the thread itself, not its id, which would box on every call. */
        final Map<Thread, Mark> marks = new IdentityMap<>();
        /** Claimed by the one unlink that judges this collection. */
        final java.util.concurrent.atomic.AtomicBoolean judged = new java.util.concurrent.atomic.AtomicBoolean();
        /**
         * Set once the collection was read under a second map or key: a read-back through the other
         * one confirms nothing about the entry a removal unlinks, so it is never judged.
         */
        volatile boolean aliased;
        /** Every thread's last add under the key this collection was first read under (#2101). */
        final @Nullable KeyAdds adds;

        Held(Site site, String mapLabel, @Nullable KeyAdds adds) {
            this.site = site;
            this.mapLabel = mapLabel;
            this.adds = adds;
        }

        /** {@return the calling thread's mark, or {@code null} once {@link #MAX_MARKS} threads have one} */
        @Nullable Mark markOf(Thread thread) {
            Mark mark = marks.get(thread);
            if (mark != null) return mark;
            if (marks.size() >= MAX_MARKS) return null;
            return marks.computeIfAbsent(thread, t -> new Mark(t.getName()));
        }

        /** {@return whether this collection was first read under {@code map} and {@code key}} */
        @SuppressWarnings("ReferenceEquality") // the map by identity, as Site keys it
        boolean at(Map<?, ?> map, @Nullable Object key) {
            if (site.map().referent() != map) return false; // NOPMD CompareObjectsWithEquals - the map by identity
            return StaleWriteBack.same(site.key(), key);
        }
    }

    /**
     * Each thread's last add to any followed collection read under one key (#2101), numbered with
     * the other adds and the removals. A join that finds its collection gone and retries adds
     * under the key again; a thread that only reads the key, as a leave does, adds nothing.
     */
    private static final class KeyAdds {
        /**
         * One cell per adding thread. A pending member holds its cell itself, so a dead thread's
         * entry can leave the map when it fills without losing an add made before it died.
         */
        final Map<Thread, java.util.concurrent.atomic.AtomicLong> last = new IdentityMap<>();
        /** Set once {@link #MAX_ADDERS} live threads have a cell, so a full key is not rescanned. */
        volatile boolean full;

        /** {@return the calling thread's cell, made on its first add, or {@code null} when full} */
        java.util.concurrent.atomic.@Nullable AtomicLong cellOf(Thread thread) {
            java.util.concurrent.atomic.AtomicLong at = last.get(thread);
            if (at != null || full) return at;
            if (last.size() >= MAX_ADDERS) {
                last.keySet().removeIf(t -> !t.isAlive());
                if (last.size() >= MAX_ADDERS) {
                    full = true;
                    return null;
                }
            }
            return last.computeIfAbsent(thread, t -> new java.util.concurrent.atomic.AtomicLong(-1));
        }
    }

    /** How many live adders one key follows; dead ones leave when it fills. */
    static final int MAX_ADDERS = 4096;

    /**
     * A member left in an unlinked collection by an add its thread had not read back when the
     * collection was judged (#2101). Whether it is lost is decided at analysis: an adder that added
     * under the key again after its add retried, as a join that rechecks does.
     */
    private record Unchecked(Site site, String mapLabel, java.util.concurrent.atomic.AtomicLong adderLastAdd,
                             long addedAt, Object member, String adder, String remover,
                             java.util.@Nullable Collection<?> kept) {
    }

    /**
     * A member a removal decided on an emptiness check left in the queue it unlinked (#2115), with
     * that queue: it is lost only if it is still there at analysis, since a drainer that rechecks
     * the queue it dropped takes it out. Holds the queue until then, up to {@link #MAX_UNCHECKED}.
     */
    private record Deferred(Site site, String mapLabel, java.util.Collection<?> queue, Object member,
                            String adder, String remover) {
    }

    /** How many unchecked members one run keeps for analysis. */
    static final int MAX_UNCHECKED = 4096;

    /**
     * The adds under each key a followed collection was read under (#2101), per map then key, up to
     * {@link #MAX_HELD_VALUES} keys. A null key is not followed; a map that orders
     * its keys with a comparator is left out, since {@code equals} does not say which keys it holds
     * as one.
     */
    private final Map<IdentityKey, Map<Object, KeyAdds>> keyAdds = new ConcurrentHashMap<>();
    private final AtomicInteger keysFollowed = new AtomicInteger();
    private final java.util.Queue<Unchecked> unchecked = new java.util.concurrent.ConcurrentLinkedQueue<>();
    private final AtomicInteger uncheckedCount = new AtomicInteger();
    private final java.util.Queue<Deferred> deferred = new java.util.concurrent.ConcurrentLinkedQueue<>();
    private final AtomicInteger deferredCount = new AtomicInteger();

    /**
     * {@return the adds under {@code key} in {@code map}, made on first use, or {@code null} for a
     * key that cannot be followed} Called once per collection the detector starts following.
     */
    private @Nullable KeyAdds addsOf(Map<?, ?> map, @Nullable Object key) {
        if (key == null || (map instanceof java.util.SortedMap<?, ?> sorted && sorted.comparator() != null)) return null;
        try {
            Map<Object, KeyAdds> byKey = keyAdds.get(IdentityKey.lookup(map));
            if (byKey == null) {
                byKey = keyAdds.computeIfAbsent(new IdentityKey(map), k -> new ConcurrentHashMap<>());
            }
            KeyAdds adds = byKey.get(key);
            if (adds == null) {
                if (keysFollowed.get() >= MAX_HELD_VALUES) return null;
                adds = byKey.computeIfAbsent(key, k -> {
                    keysFollowed.incrementAndGet();
                    return new KeyAdds();
                });
            }
            return adds;
        } catch (RuntimeException | StackOverflowError unhashable) { // a user key whose hashCode or equals throws
            return null;
        }
    }

    /** One map and key that lost members: the exact count and the first few named. */
    private static final class LostSite {
        final String mapLabel;
        final String key;
        final AtomicInteger count = new AtomicInteger();
        final List<String> shown = new java.util.concurrent.CopyOnWriteArrayList<>();
        /** Lost to a removal that compared the collection without the member. */
        boolean compared;
        /** Lost to a removal of the same queue after an emptiness check (#2115). */
        boolean emptied;

        LostSite(String mapLabel, String key) {
            this.mapLabel = mapLabel;
            this.key = key;
        }
    }

    /**
     * The collections followed, keyed weakly: following one never keeps it alive, so a map that
     * holds its values weakly behaves as it would without the agent.
     */
    private final Map<Object, Held> heldValues = new ConcurrentHashMap<>();
    private final java.lang.ref.ReferenceQueue<Object> collectedValues = new java.lang.ref.ReferenceQueue<>();
    /** Collections not followed because {@link #MAX_HELD_VALUES} were. */
    private final AtomicInteger heldDropped = new AtomicInteger();
    /** Orders every thread's adds, reads and removals; a smaller number came first. */
    private final java.util.concurrent.atomic.AtomicLong valueOrder = new java.util.concurrent.atomic.AtomicLong();
    private final Map<Site, LostSite> lostSites = new ConcurrentHashMap<>();

    /** A collection the calling thread read out of a followed map; see {@link NonAtomicConcurrentMapUpdateDetector#agentValueSeen}. */
    void valueSeen(Map<?, ?> map, @Nullable Object key, @Nullable Object value) {
        if (map == null || !(value instanceof java.util.Collection<?>)) return;
        Held held = heldValues.get(IdentityKey.lookup(value));
        if (held == null) {
            purgeCollected();
            if (heldValues.size() >= MAX_HELD_VALUES) {
                heldDropped.incrementAndGet();
                return;
            }
            String label = unnamedLabels.ofType(map);
            Site site = new Site(new IdentityKey(map), key);
            KeyAdds adds = addsOf(map, key);
            held = heldValues.computeIfAbsent(new IdentityKey.Weak(value, collectedValues), k -> new Held(site, label, adds));
            valuesWatched = true;
        } else if (!held.aliased && !held.at(map, key)) {
            held.aliased = true;
        }
        Mark mark = held.markOf(Thread.currentThread());
        if (mark != null) {
            mark.readOrder = valueOrder.incrementAndGet();
        }
    }

    /** Drops the entries of collections the garbage collector took. */
    private void purgeCollected() {
        for (java.lang.ref.Reference<?> gone = collectedValues.poll(); gone != null; gone = collectedValues.poll()) {
            heldValues.remove(gone);
        }
    }

    /** A woven {@code add}, before it stores; see {@link NonAtomicConcurrentMapUpdateDetector#agentElementAdding}. */
    void elementAdding(java.util.Collection<?> collection, @Nullable Object element) {
        if (!valuesWatched || collection == null) return;
        Held held = heldValues.get(IdentityKey.lookup(collection));
        if (held == null) return;
        Mark mark = held.markOf(Thread.currentThread());
        if (mark == null) return;
        java.util.concurrent.atomic.AtomicLong cell = mark.keyAdds;
        if (cell == null && held.adds != null) {
            cell = held.adds.cellOf(Thread.currentThread());
            mark.keyAdds = cell;
        }
        long order = valueOrder.incrementAndGet();
        mark.emptyOrder = 0; // its own add after its emptiness check: the check no longer holds (#2115)
        mark.added = element;
        mark.addOrder = order;
        if (cell != null) cell.set(order); // an add under the key again excuses this thread's earlier unread ones (#2101)
    }

    /** A woven {@code isEmpty} about to ask; see {@link NonAtomicConcurrentMapUpdateDetector#agentEmptinessChecking}. */
    long emptinessChecking(java.util.Collection<?> collection) {
        if (!valuesWatched || collection == null || heldValues.get(IdentityKey.lookup(collection)) == null) {
            return -1;
        }
        return valueOrder.incrementAndGet();
    }

    /** What the calling thread learned about whether a collection is empty; see {@link NonAtomicConcurrentMapUpdateDetector#agentEmptinessSeen}. */
    void emptinessSeen(java.util.Collection<?> collection, boolean empty, long checkedAt) {
        if (!valuesWatched || collection == null || (empty && checkedAt < 0)) return;
        Held held = heldValues.get(IdentityKey.lookup(collection));
        if (held == null) return;
        Thread me = Thread.currentThread();
        if (!empty) {
            Mark mark = held.marks.get(me); // a false answer starts nothing, so it makes no mark
            if (mark != null) mark.emptyOrder = 0;
            return;
        }
        Mark mark = held.markOf(me);
        if (mark != null) {
            mark.emptyRound = SelfGuard.RoundThreads.roundNow();
            mark.emptyOrder = checkedAt;
        }
    }

    /** A woven {@code addAll}, before it stores; see {@link NonAtomicConcurrentMapUpdateDetector#agentElementsAdding}. */
    void elementsAdding(java.util.Collection<?> collection, java.util.@Nullable Collection<?> elements) {
        if (!valuesWatched || collection == null || elements == null
                || heldValues.get(IdentityKey.lookup(collection)) == null) {
            return;
        }
        Object first;
        try {
            java.util.Iterator<?> it = elements.iterator();
            if (!it.hasNext()) {
                return;
            }
            first = it.next();
        } catch (RuntimeException unreadable) { // NOPMD AvoidCatchingGenericException - the caller's addAll reports it
            return;
        }
        elementAdding(collection, first);
    }

    /** A conditional removal about to run; see {@link NonAtomicConcurrentMapUpdateDetector#agentRemovalStarts}. */
    long removalStarts() {
        return valuesWatched ? valueOrder.incrementAndGet() : -1;
    }

    /** A conditional removal that unlinked a collection; see {@link NonAtomicConcurrentMapUpdateDetector#agentValueUnlinked}. */
    @SuppressWarnings("ReferenceEquality") // the live collection itself, by identity
    void valueUnlinked(Map<?, ?> map, @Nullable Object key, @Nullable Object removed,
                            @Nullable Object expected, long startedAt) {
        if (!valuesWatched || startedAt < 0
                || !(removed instanceof java.util.Collection<?> collection)
                || !(expected instanceof java.util.Collection<?> compared)) return;
        // Judged while still followed, and dropped after: an add landing during the judgement must
        // still find its collection to be numbered.
        Held held = heldValues.get(IdentityKey.lookup(removed));
        if (held == null) return;
        long since = startedAt;
        java.util.Collection<?> against = compared;
        if (removed == expected) { // NOPMD CompareObjectsWithEquals - the live collection itself
            // A discard on purpose, unless this thread found it empty after its last read of the
            // entry: then it meant to drop an empty collection, and members added since are lost (#2115).
            Mark mine = held.marks.get(Thread.currentThread());
            if (mine == null) return;
            long empty = mine.emptyOrder;
            if (empty == 0 || empty < mine.readOrder || mine.emptyRound != SelfGuard.RoundThreads.roundNow()) return;
            since = empty;
            against = java.util.Collections.emptySet();
        }
        if (!held.judged.compareAndSet(false, true)) return;
        try {
            if (!held.aliased && held.at(map, key)) {
                judgeUnlinked(held, collection, against, since, against != compared); // NOPMD CompareObjectsWithEquals - which rule chose it
            }
        } finally {
            heldValues.remove(new IdentityKey(removed), held);
        }
    }

    /**
     * Counts each member of an unlinked collection whose adder confirmed it mapped (#1955), then
     * keeps each other member added after the removal began for analysis (#2101). Confirmed marks go
     * first, so an unread add of an equal member never hides a confirmed one. After an emptiness
     * check ({@code emptied}, #2115) the confirmed members are kept for analysis too, with the
     * collection: a drainer that rechecks the queue it dropped takes them out, so only a member still
     * in it once the run is over is lost.
     */
    private void judgeUnlinked(Held held, java.util.Collection<?> collection, java.util.Collection<?> compared,
                               long startedAt, boolean emptied) {
        String remover = Thread.currentThread().getName();
        List<Object> counted = new ArrayList<>(2);
        List<Mark> unread = null;
        for (Mark mark : held.marks.values()) {
            Object member = mark.added;
            // Membership first, the numbers after: an add is numbered before it stores, so once the
            // collection holds the member, the add that put it there is already numbered. Read the
            // other way round, a re-add landing in between passes under an older, confirmed number.
            if (member == null || !holds(collection, member, false) || holds(compared, member, true)) continue;
            long added = mark.addOrder;
            if (added < startedAt) continue;
            if (added > mark.readOrder) {
                if (mark.keyAdds != null) {
                    if (unread == null) unread = new ArrayList<>(2);
                    unread.add(mark);
                }
                continue;
            }
            if (holdsEqual(counted, member)) continue;
            counted.add(member);
            if (emptied) {
                if (deferredCount.getAndIncrement() < MAX_UNCHECKED) {
                    deferred.add(new Deferred(held.site, held.mapLabel, collection, member, mark.threadName, remover));
                }
                continue;
            }
            LostSite site = lostSites.get(held.site);
            if (site == null) {
                site = lostSites.computeIfAbsent(held.site,
                        s -> new LostSite(held.mapLabel, unnamedLabels.textOf(s.key())));
            }
            site.count.incrementAndGet();
            if (site.shown.size() < MAX_LOST_SHOWN) {
                site.shown.add("'" + unnamedLabels.textOf(member) + "' added by thread '" + mark.threadName
                        + "', unlinked by thread '" + remover + "'");
            }
        }
        if (unread == null) return;
        for (Mark mark : unread) {
            // Not read back yet: lost only if its adder never adds under the key again (#2101).
            Object member = mark.added;
            java.util.concurrent.atomic.AtomicLong cell = mark.keyAdds;
            if (member == null || cell == null || holdsEqual(counted, member)) continue;
            counted.add(member);
            if (uncheckedCount.getAndIncrement() < MAX_UNCHECKED) {
                unchecked.add(new Unchecked(held.site, held.mapLabel, cell, mark.addOrder, member,
                        mark.threadName, remover, emptied ? collection : null));
            }
        }
    }

    /**
     * {@return whether {@code collection} holds {@code member}}, or {@code unreadable} when asking
     * throws: an unreadable collection the member was lost from says no, an unreadable compared
     * value says yes, so either way the member is not counted
     */
    private static boolean holds(java.util.Collection<?> collection, Object member, boolean unreadable) {
        try {
            return collection.contains(member);
        } catch (RuntimeException e) {
            return unreadable;
        }
    }

    /** {@return whether {@code members} holds one equal to {@code member}}; an {@code equals} that throws says yes */
    private static boolean holdsEqual(List<Object> members, Object member) {
        for (Object seen : members) {
            try {
                if (seen.equals(member)) return true;
            } catch (RuntimeException unreadable) {
                return true;
            }
        }
        return false;
    }

    /**
     * {@return what removed the members of {@code site}, for its finding: the comparison (#1955),
     * the emptiness check before a removal of the same queue (#2115), or both}
     */
    private static String unlinkedBy(LostSite site) {
        String emptyCheck = "a remove(key, sameQueue) made after the removing thread found the collection empty "
                + "with isEmpty()";
        String comparison = "a conditional remove(key, value) that had compared the collection without it";
        if (site.compared && site.emptied) return comparison + ", or " + emptyCheck + ",";
        return site.emptied ? emptyCheck : comparison;
    }

    /** {@return the line naming one lost member} */
    private String lostLine(Object member, String adder, String remover) {
        return "'" + unnamedLabels.textOf(member) + "' added by thread '" + adder + "', unlinked by thread '"
                + remover + "'";
    }

    /** Counts one lost member at {@code at}, its entry made in {@code sites} on first use. */
    private LostSite countLost(Map<Site, LostSite> sites, Site at, String mapLabel, String line) {
        LostSite site = sites.computeIfAbsent(at, s -> new LostSite(mapLabel, unnamedLabels.textOf(s.key())));
        site.count.incrementAndGet();
        if (site.shown.size() < MAX_LOST_SHOWN) site.shown.add(line);
        return site;
    }

    /**
     * One finding per map and key that lost a member (#1955), the first lost members named. A member
     * a removal decided on an emptiness check left behind (#2115) is counted only while it is still
     * in the queue it was unlinked with: analysis runs after the run, so a drainer that rechecked the
     * queue it dropped has taken it out by then.
     */
    private void addLostMembers(NonAtomicConcurrentMapUpdateDetector.Report r) {
        int dropped = heldDropped.get();
        Map<Site, LostSite> sites = new java.util.LinkedHashMap<>();
        for (Map.Entry<Site, LostSite> e : lostSites.entrySet()) {
            LostSite seen = e.getValue();
            LostSite site = new LostSite(seen.mapLabel, seen.key);
            site.count.set(seen.count.get());
            site.shown.addAll(seen.shown);
            site.compared = true;
            sites.put(e.getKey(), site);
        }
        for (Deferred left : deferred) {
            if (!holds(left.queue(), left.member(), false)) continue; // taken out after the removal: not lost
            countLost(sites, left.site(), left.mapLabel(), lostLine(left.member(), left.adder(), left.remover()))
                    .emptied = true;
        }
        for (LostSite site : sites.values()) {
            int lost = site.count.get();
            String msg = String.format("Collection held by %s under key '%s': %d member(s) lost (%s%s). Each "
                            + "adder read the same collection back from the map after adding to it, so it took "
                            + "the member as mapped, and %s then unlinked it with the member still in it: the map "
                            + "no longer holds it. A check of the collection then a removal of the entry is not "
                            + "atomic; drop the entry inside computeIfPresent, and add inside compute, so both "
                            + "run under the entry's lock%s"
                            + SelfGuard.REPORT_NOTE + ".",
                    site.mapLabel, site.key, lost, String.join(", ", site.shown),
                    lost > site.shown.size() ? " and others" : "", unlinkedBy(site),
                    dropped > 0 ? "; " + dropped + " collection(s) were not followed, past the "
                            + MAX_HELD_VALUES + " one run follows" : "");
            r.violations.add(msg);
            r.structuredViolations.add(new Violation(
                    "NonAtomicConcurrentMapUpdate",
                    IssueSeverity.HIGH,
                    msg,
                    List.of(),
                    Map.of("map", site.mapLabel, "key", site.key, "lostMembers", lost),
                    Instant.now()));
            // Seen, not inferred: the member is in a collection the map no longer holds, after its
            // adder read that collection back. Whether the program checks membership again is not
            // seen, so a prompt.
            r.grades.add(new GradedFindings.Grade(IssueSeverity.HIGH, TrustTier.PROMPT, msg,
                    DetectorTrust.Evidence.OBSERVED));
        }
    }

    /**
     * One finding per map and key that lost a member its adder never read back (#2101): the add
     * landed after the removal compared the collection, or after the removing thread found it empty
     * (#2115, counted only while the member is still in it), the collection left the map with it,
     * and its thread never added under the key again. Without a read-back nothing says the adder
     * took the member as mapped, so it ranks below a confirmed loss.
     */
    private void addUncheckedLostMembers(NonAtomicConcurrentMapUpdateDetector.Report r) {
        Map<Site, LostSite> sites = new java.util.LinkedHashMap<>();
        for (Unchecked u : unchecked) {
            if (u.adderLastAdd().get() > u.addedAt()) continue; // added under the key again: it retried
            java.util.Collection<?> kept = u.kept();
            if (kept != null && !holds(kept, u.member(), false)) continue; // drained after the removal
            LostSite site = countLost(sites, u.site(), u.mapLabel(), lostLine(u.member(), u.adder(), u.remover()));
            if (kept != null) {
                site.emptied = true;
            } else {
                site.compared = true;
            }
        }
        int over = uncheckedCount.get() - MAX_UNCHECKED;
        for (LostSite site : sites.values()) {
            int lost = site.count.get();
            String msg = String.format("Collection held by %s under key '%s': %d member(s) lost unless rechecked "
                            + "(%s%s). Each was added after %s, and the collection then left the map with the "
                            + "member in it. Its adder never added under the key again, as a join that rechecks "
                            + "and retries would, so whether it took the member as mapped is not seen; if it did, "
                            + "the member is lost. A check of the collection then a removal of the "
                            + "entry is not atomic; drop the entry inside computeIfPresent, and add inside compute, "
                            + "so both run under the entry's lock%s" + SelfGuard.REPORT_NOTE + ".",
                    site.mapLabel, site.key, lost, String.join(", ", site.shown),
                    lost > site.shown.size() ? " and others" : "", checkedBy(site),
                    over > 0 ? "; " + over + " more were not kept, past the " + MAX_UNCHECKED + " one run keeps" : "");
            r.violations.add(msg);
            r.structuredViolations.add(new Violation(
                    "NonAtomicConcurrentMapUpdate",
                    IssueSeverity.MEDIUM,
                    msg,
                    List.of(),
                    Map.of("map", site.mapLabel, "key", site.key, "uncheckedLostMembers", lost),
                    Instant.now()));
            // The member is seen left in the unlinked collection, but no read says its adder cared
            // whether the entry stayed mapped: a medium prompt, below the confirmed loss.
            r.grades.add(new GradedFindings.Grade(IssueSeverity.MEDIUM, TrustTier.PROMPT, msg,
                    DetectorTrust.Evidence.HEURISTIC));
        }
    }

    /** {@return the check an unread member was added after, for its finding (#2101, #2115)} */
    private static String checkedBy(LostSite site) {
        String comparison = "a conditional remove(key, value) had compared the collection without it";
        String emptyCheck = "the removing thread found the collection empty with isEmpty(), before a "
                + "remove(key, sameQueue)";
        if (site.compared && site.emptied) return comparison + ", or " + emptyCheck;
        return site.emptied ? emptyCheck : comparison;
    }

    /** Adds one finding per map and key that lost a member: the confirmed losses first, then those not read back. */
    void addTo(NonAtomicConcurrentMapUpdateDetector.Report r) {
        addLostMembers(r);
        addUncheckedLostMembers(r);
    }
}
