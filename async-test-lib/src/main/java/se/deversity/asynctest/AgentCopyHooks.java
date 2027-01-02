package se.deversity.asynctest;

import java.util.Collection;
import java.util.Map;
import java.util.function.Consumer;

import org.apiguardian.api.API;
import org.apiguardian.api.API.Status;
import org.jspecify.annotations.Nullable;

import se.deversity.asynctest.telemetry.ControlledSchedule;

/**
 * What the agent calls around a copy made by a constructor of {@code java.util}, {@code new ArrayList<>(source)}, or by
 * a {@code copyOf} (#2374), or by one of Kotlin's, {@code source.toList()} (#2375). The copy reads every element of its source in code that is not woven, so without this a
 * snapshot of a shared list taken under no lock races with its writer unseen, and an object used out of a snapshot is
 * not ordered after the thread that put it into the source.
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
        if (source instanceof Collection || source instanceof Map) { // Kotlin copies any Iterable
            AgentCollectionHooks.record(source, "copy", false);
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
}
