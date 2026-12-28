package se.deversity.asynctest.agent;

import com.example.agentfixture.WaitingShapes;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.util.BitSet;
import java.util.Map;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Which field reads only wait: the ones in a loop that does nothing but look (#2292). */
class WaitingReadAnalysisTest {

    private static Map<String, BitSet> readsOf(Class<?> type) throws IOException {
        String name = type.getName().substring(type.getName().lastIndexOf('.') + 1);
        try (InputStream in = type.getResourceAsStream(name + ".class")) {
            return WaitingReadAnalysis.readsByMethod(in.readAllBytes());
        }
    }

    @Test
    @DisplayName("exactly the methods of WaitingShapes named waits... have a read that only waits")
    void theShapes() throws IOException {
        TreeSet<String> expected = new TreeSet<>();
        int others = 0;
        for (Method method : WaitingShapes.class.getDeclaredMethods()) {
            if (method.getName().startsWith("waits")) {
                expected.add(method.getName());
            } else if (method.getName().startsWith("not")) {
                others++;
            }
        }
        assertTrue(expected.size() >= 9 && others >= 9, "the shapes are there: " + expected + ", " + others);

        TreeSet<String> found = new TreeSet<>();
        for (String method : readsOf(WaitingShapes.class).keySet()) {
            found.add(method.substring(0, method.indexOf('(')));
        }
        assertEquals(expected, found);
    }

    @Test
    @DisplayName("a read is named by its place among the field reads of its method")
    void theOrdinals() throws IOException {
        Map<String, BitSet> reads = readsOf(WaitingShapes.class);
        assertEquals("{0}", reads.get("waitsSpinning(I)V").toString());
        assertEquals("{0}", reads.get("waitsInsideALoopThatActs(I)V").toString(), "the outer loop stores");
        assertEquals("{1}", readsOf(ReadBefore.class).get("waitsAfterAnotherRead(I)I").toString(),
                "the read before the loop counts, and only the one in it waits");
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
