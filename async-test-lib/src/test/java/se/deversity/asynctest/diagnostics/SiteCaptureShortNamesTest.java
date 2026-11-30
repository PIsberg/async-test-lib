package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** The short names {@link SiteCapture.Site#render()} remembers are bounded and never guessed (#1593). */
class SiteCaptureShortNamesTest {

    @AfterEach
    void forget() {
        SiteCapture.forgetShortenedNames();
    }

    @Test
    @DisplayName("past the cap a new short name is not remembered, and a known one still turns ambiguous")
    void theMemoryIsBounded() {
        SiteCapture.forgetShortenedNames();
        new SiteCapture.Site("com.example.known.Kept", "m", "Kept.java", 1).render();
        for (int i = 0; i < 4200; i++) {
            new SiteCapture.Site("com.example.fill.Filler" + i, "m", "Filler" + i + ".java", 1).render();
        }
        new SiteCapture.Site("com.example.late.Late", "m", "Late.java", 1).render();
        assertNull(SiteCapture.qualifiedNameOf("Late", "Late.java"), "a name past the cap is not remembered");
        assertEquals("com.example.known.Kept", SiteCapture.qualifiedNameOf("Kept", "Kept.java"));
        new SiteCapture.Site("com.example.other.Kept", "m", "Kept.java", 2).render();
        assertNull(SiteCapture.qualifiedNameOf("Kept", "Kept.java"),
                "a second package under a known short name makes it ambiguous, cap or not");
    }

    @Test
    @DisplayName("a class with no package is not remembered, and an unknown name resolves to nothing")
    void unqualifiedAndUnknownNames() {
        new SiteCapture.Site("NoPackage", "m", "NoPackage.java", 1).render();
        assertNull(SiteCapture.qualifiedNameOf("NoPackage", "NoPackage.java"));
        assertNull(SiteCapture.qualifiedNameOf("Never", "Never.java"));
    }
}
