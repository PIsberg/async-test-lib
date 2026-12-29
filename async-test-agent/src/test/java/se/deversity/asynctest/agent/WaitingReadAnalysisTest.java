package se.deversity.asynctest.agent;

import com.example.agentfixture.WaitingShapes;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Which field reads only wait, the ones in a loop that does nothing but look, and which only ask whether a field names the
 * current thread (#2292).
 */
class WaitingReadAnalysisTest {

    private static Map<String, WaitingReadAnalysis.Reads> readsOf(Class<?> type) throws IOException {
        String name = type.getName().substring(type.getName().lastIndexOf('.') + 1);
        try (InputStream in = type.getResourceAsStream(name + ".class")) {
            return WaitingReadAnalysis.readsByMethod(in.readAllBytes());
        }
    }

    @Test
    @DisplayName("exactly the methods of WaitingShapes named waits... and asks... have a read that does")
    void theShapes() throws IOException {
        TreeSet<String> waits = new TreeSet<>();
        TreeSet<String> asks = new TreeSet<>();
        int others = 0;
        for (Method method : WaitingShapes.class.getDeclaredMethods()) {
            if (method.getName().startsWith("waits")) {
                waits.add(method.getName());
            } else if (method.getName().startsWith("asks")) {
                asks.add(method.getName());
            } else if (method.getName().startsWith("not")) {
                others++;
            }
        }
        assertTrue(waits.size() >= 9 && asks.size() >= 6 && others >= 16,
                "the shapes are there: " + waits + ", " + asks + ", " + others);

        TreeSet<String> waiting = new TreeSet<>();
        TreeSet<String> asking = new TreeSet<>();
        readsOf(WaitingShapes.class).forEach((method, reads) -> {
            String name = method.substring(0, method.indexOf('('));
            if (!reads.waiting().isEmpty()) {
                waiting.add(name);
            }
            if (!reads.ofItself().isEmpty()) {
                asking.add(name);
            }
        });
        assertEquals(waits, waiting);
        assertEquals(asks, asking);
    }

    @Test
    @DisplayName("a read is named by its place among the field reads of its method")
    void theOrdinals() throws IOException {
        Map<String, WaitingReadAnalysis.Reads> reads = readsOf(WaitingShapes.class);
        assertEquals("{0}", reads.get("waitsSpinning(I)V").waiting().toString());
        assertEquals("{0}", reads.get("waitsInsideALoopThatActs(I)V").waiting().toString(), "the outer loop stores");
        assertEquals("{1}", readsOf(ReadBefore.class).get("waitsAfterAnotherRead(I)I").waiting().toString(),
                "the read before the loop counts, and only the one in it waits");
        assertEquals("{0, 1}", reads.get("asksWithALocal()I").ofItself().toString());
        assertEquals("{2}", reads.get("asksThroughAnotherObject()Z").ofItself().toString(),
                "the two reads that lead to the object ask nothing");
    }

    @Test
    @DisplayName("a class with no loop over a field has none")
    void noLoops() throws IOException {
        assertEquals(Map.of(), readsOf(WaitingReadAnalysisTest.class));
    }

    /** Two reads of a field, the second in a loop. */
    static class ReadBefore {

        private volatile int turn;

        int waitsAfterAnotherRead(int mine) {
            int first = turn;
            while (turn != mine) {
                Thread.onSpinWait();
            }
            return first;
        }
    }
}
