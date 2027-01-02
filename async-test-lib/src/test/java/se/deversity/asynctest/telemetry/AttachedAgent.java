package se.deversity.asynctest.telemetry;

import java.lang.reflect.Field;

import org.jspecify.annotations.Nullable;

/** Takes back what a test told {@link TelemetryRegistry#agentAttachedWith}, for which an agent has no use. */
public final class AttachedAgent {

    private AttachedAgent() {
    }

    /** Makes {@link TelemetryRegistry#agentArguments} answer {@code arguments}, {@code null} for no agent. */
    public static void sayItWasAttachedWith(@Nullable String arguments) {
        try {
            Field field = AgentAttachment.class.getDeclaredField("agentArguments");
            field.setAccessible(true);
            field.set(null, arguments);
        } catch (ReflectiveOperationException renamed) {
            throw new AssertionError("AgentAttachment keeps the arguments somewhere else now", renamed);
        }
    }
}
