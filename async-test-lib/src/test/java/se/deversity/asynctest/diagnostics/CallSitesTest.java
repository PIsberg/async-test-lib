package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The place of a call as the agent weaves it, read back for a report (#1828). */
class CallSitesTest {

    private static final String ORDERS = "com.example.Orders#place(Orders.java:42)";

    @Test
    void readsThePlaceTheAgentWove() {
        assertEquals(new SiteCapture.Site("com.example.Orders", "place", "Orders.java", 42),
                CallSites.parse(ORDERS));
        assertEquals("Orders.<init>(Unknown:-1)",
                CallSites.parse("com.example.Orders#<init>(Unknown:-1)").render(),
                "a class compiled without debug information still names its method");
    }

    @Test
    void anythingElseIsNoPlace() {
        for (String text : List.of("", "Orders", "#place(Orders.java:42)", "com.example.Orders#place",
                "com.example.Orders#place(Orders.java)", "com.example.Orders#place(Orders.java:x)",
                "com.example.Orders#place(Orders.java:42")) {
            assertNull(CallSites.parse(text), text);
        }
        assertTrue(CallSites.of((String) null).isEmpty(), "a method reference has no place");
    }

    @Test
    void namesEachPlaceOnceAndAtMostFour() {
        Set<String> six = new java.util.HashSet<>();
        for (int line = 1; line <= 6; line++) {
            six.add("com.example.Orders#place(Orders.java:" + line + ")");
        }
        assertEquals(List.of(1, 2, 3, 4), CallSites.of(six).stream().map(SiteCapture.Site::lineNumber).toList());
    }

    @Test
    void printsThePlacesUnderTheFinding() {
        StringBuilder sb = new StringBuilder();
        CallSites.print(sb, "  ", "went wrong", "held since", CallSites.of(ORDERS));
        CallSites.print(sb, "  ", "no place", "held since", List.of());
        assertEquals("  - went wrong\n    accessed at: held since Orders.place(Orders.java:42)\n  - no place\n",
                sb.toString());
    }
}
