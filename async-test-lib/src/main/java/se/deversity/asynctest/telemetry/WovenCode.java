package se.deversity.asynctest.telemetry;

import org.apiguardian.api.API;
import org.apiguardian.api.API.Status;
import org.jspecify.annotations.Nullable;

import java.util.function.ToIntFunction;

/**
 * Whether the agent's code is in the loaded classes, which is one answer for the whole JVM (#2334).
 *
 * <p>The agent hands its switch over when it installs. Only the runner uses it, while no run needs the code.
 *
 * @since 1.18.0
 */
@API(status = Status.INTERNAL)
public final class WovenCode {

    private static volatile @Nullable ToIntFunction<Boolean> agent;

    private WovenCode() {
    }

    /**
     * Takes over the agent's switch.
     *
     * @param by takes the code out for {@code true} and puts it back for {@code false}, and answers how many classes
     *           that changed
     */
    public static void switchedBy(@Nullable ToIntFunction<Boolean> by) {
        agent = by;
    }

    /** {@return whether an agent is attached that can take its code out} */
    public static boolean canBeTakenOut() {
        return agent != null;
    }

    /** {@return how many classes got their own code back, 0 when no agent wove any} */
    public static int takeOut() {
        ToIntFunction<Boolean> by = agent;
        return by == null ? 0 : by.applyAsInt(true);
    }

    /** {@return how many classes are woven again} */
    public static int putBack() {
        ToIntFunction<Boolean> by = agent;
        return by == null ? 0 : by.applyAsInt(false);
    }
}
