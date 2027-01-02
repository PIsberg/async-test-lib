package se.deversity.asynctest.telemetry;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Array;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Which element accesses of an array the agent's {@code arrays=true} hooks record, and under what name (#1250). An access the
 * instruction itself refuses is none, and the hook must leave the exception to it.
 */
class RecordedArrayElementsTest {

    private final List<String> recorded = new CopyOnWriteArrayList<>();

    private void record(Runnable accesses) {
        // Before its first start in a JVM the registry keeps what is published, for whoever listens first. That may be
        // what the hook tests before this class published, which is not this test's.
        TelemetryRegistry.start();
        TelemetryRegistry.flush();
        TelemetryRegistry.setCallback((threadId, name, isWrite) -> recorded.add((isWrite ? "write " : "read ") + name));
        accesses.run();
        TelemetryRegistry.flush();
    }

    @AfterEach
    void stopDraining() {
        TelemetryRegistry.stop();
    }

    @Test
    @DisplayName("an element is named for its kind and its index, a boolean one apart from a byte although one instruction loads both")
    void anElementIsNamedForItsKindAndIndex() {
        Object[] arrays = {new int[3], new long[3], new float[3], new double[3], new String[3], new byte[3], new char[3], new short[3]};
        List<String> expected = new ArrayList<>();
        for (String kind : List.of("int", "long", "float", "double", "Object", "byte", "char", "short", "boolean")) {
            expected.add("read " + kind + "[1]");
            expected.add("write " + kind + "[2]");
        }
        record(() -> {
            for (int kind = 0; kind < arrays.length; kind++) {
                TelemetryRegistry.arrayRead(arrays[kind], 1, kind);
                TelemetryRegistry.arrayWrite(arrays[kind], 2, kind);
            }
            TelemetryRegistry.arrayRead(new boolean[3], 1, 5);
            TelemetryRegistry.arrayWrite(new boolean[3], 2, 5);
        });

        assertEquals(expected, recorded);
    }

    @Test
    @DisplayName("an access the instruction refuses, or one past the bound of what is followed, records nothing")
    void anAccessThatIsNoneRecordsNothing() {
        int[] array = new int[TelemetryRegistry.MAX_TRACKED_ARRAY_INDEX + 1];
        record(() -> {
            TelemetryRegistry.arrayRead(null, 0, 0);
            TelemetryRegistry.arrayWrite(array, -1, 0);
            TelemetryRegistry.arrayWrite(array, Array.getLength(array), 0);
            TelemetryRegistry.arrayRead(array, 0, -1);
            TelemetryRegistry.arrayRead(array, 0, 8);
            TelemetryRegistry.arrayWrite(array, TelemetryRegistry.MAX_TRACKED_ARRAY_INDEX, 0);
        });
        assertEquals(List.of(), recorded);

        record(() -> TelemetryRegistry.arrayWrite(array, TelemetryRegistry.MAX_TRACKED_ARRAY_INDEX - 1, 0));
        assertEquals(List.of("write int[" + (TelemetryRegistry.MAX_TRACKED_ARRAY_INDEX - 1) + "]"), recorded, "the last one that is");
    }
}
