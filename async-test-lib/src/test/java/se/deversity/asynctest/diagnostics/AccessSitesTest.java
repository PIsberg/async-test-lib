package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Which uses of an object a finding names: two that can race (#1721, #1727). */
class AccessSitesTest {

    @Test
    void oneThreadsSecondUseIsNotTheOtherHalfOfARace() throws InterruptedException {
        AccessSites sites = new AccessSites();
        first(sites, true);
        second(sites, true);
        assertEquals(List.of("first"), methods(sites));

        onAnotherThread(() -> second(sites, true));
        onAnotherThread(() -> first(sites, true));
        assertEquals(List.of("first", "second"), methods(sites), "two are enough, and a third changes nothing");
    }

    @Test
    void twoReadsDoNotRace() throws InterruptedException {
        AccessSites sites = new AccessSites();
        first(sites, false);
        onAnotherThread(() -> second(sites, false));
        assertEquals(List.of("first"), methods(sites));
        onAnotherThread(() -> second(sites, true));
        assertEquals(List.of("first", "second"), methods(sites));
    }

    @Test
    void nothingKeptPrintsNoPlace() {
        StringBuilder sb = new StringBuilder();
        new AccessSites().print(sb, "  ", "finding");
        assertEquals("  - finding\n", sb.toString());
    }

    private static List<String> methods(AccessSites sites) {
        return sites.sites().stream().map(SiteCapture.Site::methodName).toList();
    }

    private static void first(AccessSites sites, boolean write) {
        sites.note(write, "use");
    }

    private static void second(AccessSites sites, boolean write) {
        sites.note(write, "use");
    }

    private static void onAnotherThread(Runnable step) throws InterruptedException {
        Thread thread = new Thread(step);
        thread.start();
        thread.join();
    }
}
