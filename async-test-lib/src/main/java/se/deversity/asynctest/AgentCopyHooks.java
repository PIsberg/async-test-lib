package se.deversity.asynctest;

import java.lang.invoke.MethodHandle;
import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Hashtable;
import java.util.LinkedList;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.function.Consumer;

import org.apiguardian.api.API;
import org.apiguardian.api.API.Status;
import org.jspecify.annotations.Nullable;

import se.deversity.asynctest.diagnostics.SynchronizedCollectionIterationDetector;
import se.deversity.asynctest.telemetry.ControlledSchedule;

/**
 * What the agent calls around a copy made by a constructor of {@code java.util}, {@code new ArrayList<>(source)}, or by
 * a {@code copyOf} (#2374), or by one of Kotlin's, {@code source.toList()} (#2375). The copy reads every element of its
 * source in code that is not woven, so without this a snapshot of a shared list taken under no lock races with its
 * writer unseen, and an object used out of a snapshot is not ordered after the thread that put it into the source. A
 * copy that walks the iterator of a synchronized wrapper is also an iteration of it (#2378).
 *
 * @since 1.18.0
 */
@API(status = Status.INTERNAL, since = "1.18.0")
public final class AgentCopyHooks {

    private AgentCopyHooks() {
    }

    /**
     * Called right before the copy: a read of the whole source, as {@code toArray} is.
     *
     * @param source the collection or map about to be copied
     * @since 1.18.0
     */
    public static void copying(@Nullable Object source) {
        ControlledSchedule.point();
        reading(source);
    }

    /** A read of the whole source, as {@code toArray} is, and a walk of the map it is or came out of (#2013). */
    private static void reading(@Nullable Object source) {
        if (source instanceof Map<?, ?> map) {
            AgentCollectionHooks.record(map, "copy", false);
            MapWalkHooks.walked(map, null);
        } else if (source instanceof Collection) { // Kotlin copies any Iterable
            AgentCollectionHooks.record(source, "copy", false);
            MapWalkHooks.used(source, true);
        }
    }

    /**
     * Called right after it: each element the copy holds is received from the source, as a {@code get} there would
     * receive it. The copy is read and not the source, which may have changed since.
     *
     * @param source the collection or map that was copied
     * @param copy   the collection or map made of it, which no other thread has yet
     * @since 1.18.0
     */
    public static void copied(@Nullable Object source, @Nullable Object copy) {
        if (copy != null && walksItsSource(copy, true)) {
            walked(source);
        }
        Consumer<Object> receiving = ReceivingIterators.receiving(source);
        if (receiving == null) {
            return;
        }
        if (copy instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                receiving.accept(entry.getKey());
                receiving.accept(entry.getValue());
            }
        } else if (copy instanceof Collection<?> collection) {
            collection.forEach(receiving);
        }
    }

    /**
     * Makes the copy that a reference such as {@code ArrayList::new} names (#2376). The JVM makes that call from a
     * class of its own, which is not woven, so the agent points the reference here.
     *
     * @param original the constructor or method the reference names
     * @param source   the collection or map it is given
     * @return what {@code original} made of the source, which no other thread has yet
     * @throws Throwable what {@code original} throws
     * @since 1.18.0
     */
    public static @Nullable Object copy(MethodHandle original, @Nullable Object source) throws Throwable {
        copying(source);
        Object copy = original.invoke(source);
        copied(source, copy);
        return copy;
    }

    /**
     * An {@code addAll} or a {@code putAll} is a copy into what is there already.
     *
     * @param receiver  what is added to
     * @param source    the collection or map it is given
     * @param byTheJdk  says of a class whether the method that runs is the JDK's, so that it is known how it reads
     *                  the source
     */
    static void addingAll(@Nullable Object receiver, @Nullable Object source, ClassValue<Boolean> byTheJdk) {
        reading(source);
        if (receiver != null && byTheJdk.get(receiver.getClass()) && walksItsSource(receiver, false)) {
            walked(source);
        }
    }

    /**
     * {@return whether the JDK fills a collection of this class by walking its source's iterator} The others ask the
     * source for an array or hand it a function, which a synchronized wrapper does under its lock (#2378).
     * {@code CopiesThatWalkTheirSourceTest} asks the JDK it runs on about every class.
     *
     * @param copy        the collection or map that is filled
     * @param constructed whether the constructor does it, rather than an {@code addAll}
     */
    static boolean walksItsSource(Object copy, boolean constructed) {
        if (copy instanceof Map) {
            return !copy.getClass().getName().startsWith("java.util.ImmutableCollections$"); // Map.copyOf
        }
        if (copy instanceof Set) {
            return !(copy instanceof CopyOnWriteArraySet);
        }
        boolean heap = copy instanceof PriorityQueue || copy instanceof PriorityBlockingQueue;
        return copy instanceof Queue && !(copy instanceof ArrayDeque) && !(copy instanceof LinkedList)
                && !(constructed && heap);
    }

    /** Tells the iteration detector that {@code source} was walked, when it is one that locks its calls and not its walks. */
    private static void walked(@Nullable Object source) {
        SynchronizedCollectionIterationDetector detector =
                AsyncTestContext.currentSynchronizedCollectionIterationDetector();
        if (detector == null || source == null) {
            return;
        }
        boolean wrapper = AgentCollectionHooks.synchronizedWrapper(source);
        // Asked for its entries only when it is known to be the JDK's: another map may do anything.
        if (source instanceof Map<?, ?> map && (wrapper || map.getClass() == Hashtable.class)) {
            Object entries = map.entrySet();
            detector.recordView(entries, map);
            detector.agentIteration(entries, Thread.currentThread());
        } else if (wrapper) {
            detector.agentIteration(source, Thread.currentThread());
        }
    }
}
