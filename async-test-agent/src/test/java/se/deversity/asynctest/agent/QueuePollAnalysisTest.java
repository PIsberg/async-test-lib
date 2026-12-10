package se.deversity.asynctest.agent;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * The pre-scan reads a class's own bytes and says, for each {@code poll()} call, whether the call
 * site dereferences the result without testing it (#1278). Every doubt must read as checked, so the
 * documented fix, a poll tested for null, stays silent.
 */
class QueuePollAnalysisTest {

    private static Map<String, List<Boolean>> verdicts() throws IOException {
        try (InputStream in = QueuePollAnalysisTest.class.getClassLoader()
                .getResourceAsStream("com/example/agentfixture/PollShapesBean.class")) {
            assertNotNull(in, "fixture class must be on the test class path");
            return QueuePollAnalysis.uncheckedByMethod(in.readAllBytes());
        }
    }

    private static boolean unchecked(Map<String, List<Boolean>> all, String method) {
        List<List<Boolean>> here = all.entrySet().stream()
                .filter(e -> e.getKey().startsWith(method + "(")).map(Map.Entry::getValue).toList();
        assertEquals(1, here.size(), "one method named " + method + ": " + all);
        assertEquals(1, here.get(0).size(), "one poll in " + method);
        return here.get(0).get(0);
    }

    @Test
    void aPollWhoseResultIsDereferencedUntestedIsUnchecked() throws IOException {
        Map<String, List<Boolean>> all = verdicts();
        for (String method : List.of("uncheckedCall", "uncheckedThroughALocal", "uncheckedField",
                "uncheckedBlocking", "uncheckedClosed")) {
            assertEquals(true, unchecked(all, method), method + " dereferences the poll untested");
        }
    }

    @Test
    void aPollTestedOrHandedOnIsChecked() throws IOException {
        Map<String, List<Boolean>> all = verdicts();
        for (String method : List.of("checkedIfNull", "checkedLoop", "checkedBlocking", "discarded",
                "passedOn", "returned", "requiredNonNull")) {
            assertEquals(false, unchecked(all, method),
                    method + " tests, discards or hands on the result, so the check is not relied on");
        }
    }
}
