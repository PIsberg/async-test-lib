package se.deversity.asynctest.agent;

import com.example.agentfixture.FlagShapes;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.util.BitSet;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Which stores to a boolean field take it: the ones that change what the method found there (#2270). */
class FlagTakeAnalysisTest {

    private static byte[] bytesOf(Class<?> type) throws IOException {
        try (InputStream in = type.getResourceAsStream(type.getSimpleName() + ".class")) {
            return in.readAllBytes();
        }
    }

    @Test
    @DisplayName("exactly the methods of FlagShapes named takes... have a store that takes the flag")
    void theShapes() throws IOException {
        TreeSet<String> expected = new TreeSet<>();
        int others = 0;
        for (Method method : FlagShapes.class.getDeclaredMethods()) {
            if (method.getName().startsWith("takes")) {
                expected.add(method.getName());
            } else if (method.getName().startsWith("not")) {
                others++;
            }
        }
        assertTrue(expected.size() >= 9 && others >= 14, "the shapes are there: " + expected + ", " + others);

        TreeSet<String> found = new TreeSet<>();
        FlagTakeAnalysis.takesByMethod(bytesOf(FlagShapes.class)).forEach((method, takes) -> {
            if (!takes.isEmpty()) {
                found.add(method.substring(0, method.indexOf('(')));
            }
        });
        assertEquals(expected, found);
    }

    @Test
    @DisplayName("a store is named by its place among the boolean stores of its method")
    void theOrdinals() throws IOException {
        Map<String, BitSet> takes = new TreeMap<>(FlagTakeAnalysis.takesByMethod(bytesOf(FlagShapes.class)));
        assertEquals("{0, 1}", takes.get("takesANewOne()Lcom/example/agentfixture/FlagShapes$Item;").toString(),
                "the item found and the item added");
    }

    @Test
    @DisplayName("a class with no boolean store is not analysed")
    void noStores() throws IOException {
        assertEquals(Map.of(), FlagTakeAnalysis.takesByMethod(bytesOf(FlagTakeAnalysisTest.class)));
    }
}
