package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.Test;
import se.deversity.asynctest.report.Violation;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ReportSectionsTest {

    @Test
    void findingsTextIsCleanWithoutFindings() {
        assertEquals("NIO SELECTOR CONCURRENCY - clean",
                ReportSections.findingsText("NIO SELECTOR CONCURRENCY", List.of(), "wake the loop"));
    }

    @Test
    void findingsTextListsEachFindingThenTheFix() {
        assertEquals("X DETECTED:\n  - first\n  - second\n  Fix: do this\n",
                ReportSections.findingsText("X", List.of("first", "second"), "do this"));
    }

    @Test
    void addFindingAddsTheSameMessageToBothListsAndCopiesTheAttributes() {
        List<String> lines = new ArrayList<>();
        List<Violation> structured = new ArrayList<>();
        Map<String, Object> attributes = new HashMap<>(Map.of("issue", "keySetRace"));

        ReportSections.addFinding(lines, structured, "NioSelectorConcurrency", IssueSeverity.HIGH, "msg", attributes);
        attributes.put("issue", "changed later");

        assertEquals(List.of("msg"), lines);
        Violation v = structured.get(0);
        assertEquals("NioSelectorConcurrency", v.detector());
        assertEquals(IssueSeverity.HIGH, v.severity());
        assertEquals("msg", v.message());
        assertEquals("keySetRace", v.attributes().get("issue"), "the attributes were copied, not shared");
        assertThrows(UnsupportedOperationException.class, () -> v.attributes().put("x", 1));
    }
}
