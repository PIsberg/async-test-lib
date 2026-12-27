package se.deversity.asynctest;

import com.sun.net.httpserver.Headers;
import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.telemetry.ControlledSchedule;

/**
 * What the agent calls in place of the methods {@code com.sun.net.httpserver.Headers} declares itself (#2309). What it has
 * from {@code Map} goes to {@link AgentCollectionHooks}.
 *
 * <p>A class of its own, since a runtime image may lack the module {@code jdk.httpserver}: the agent has rows for it only
 * where the type is there, so elsewhere nothing links this class.
 *
 * @since 1.17.0
 */
@SuppressWarnings("PMD.LooseCoupling") // a hook takes the class that declares the call
public final class AgentHttpHeadersHooks {

    private AgentHttpHeadersHooks() {
    }

    /**
     * Weaves {@code Headers.add}, which changes the map or the list of values in it.
     *
     * @param receiver the headers
     * @param key      the header's name
     * @param value    the value added to those it has
     */
    public static void headersAdd(Headers receiver, String key, String value) {
        ControlledSchedule.point();
        AgentCollectionHooks.keyedCall(receiver, key, "add", true);
        receiver.add(key, value);
    }

    /**
     * Weaves {@code Headers.set}, a {@code put}.
     *
     * @param receiver the headers
     * @param key      the header's name
     * @param value    the only value it has then
     */
    public static void headersSet(Headers receiver, String key, String value) {
        ControlledSchedule.point();
        AgentCollectionHooks.keyedCall(receiver, key, "set", true);
        receiver.set(key, value);
    }

    /**
     * Weaves {@code Headers.getFirst}, a {@code get}.
     *
     * @param receiver the headers
     * @param key      the header's name
     * @return the first of its values, or {@code null} for none
     */
    public static @Nullable String headersGetFirst(Headers receiver, String key) {
        ControlledSchedule.point();
        AgentCollectionHooks.keyedCall(receiver, key, "getFirst", false);
        return receiver.getFirst(key);
    }
}
