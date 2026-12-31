package se.deversity.asynctest.runner;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The line that names {@code includes=} when the agent wove mostly classes that are not the test's own (#2352). */
class WovenElsewhereTest {

    private static List<String> classes(String packageName, int count) {
        List<String> names = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            names.add(packageName + ".C" + i);
        }
        return names;
    }

    private static List<String> both(List<String> some, List<String> others) {
        List<String> all = new ArrayList<>(some);
        all.addAll(others);
        return all;
    }

    @Test
    @DisplayName("says how many, where most of them are, and what to add")
    void namesTheCountThePackageAndTheArgument() {
        String line = WovenElsewhere.line(
                both(classes("com.acme.shop.cart", 40), both(classes("org.eclipse.rdf4j.sail.memory", 170), classes("org.slf4j", 60))),
                "com.acme.shop.cart");

        assertTrue(line.contains("230 classes outside com.acme.shop, 170 of them in org.eclipse.rdf4j"), line);
        assertTrue(line.contains("includes=com.acme.shop leaves them alone"), line);
        assertTrue(line.contains("no race inside them is reported"), "what narrowing costs: " + line);
    }

    @Test
    @DisplayName("silent when the classes are the test's own, or few")
    void silentWhenThereIsLittleToGain() {
        assertEquals("", WovenElsewhere.line(classes("com.acme.shop.cart", 5_000), "com.acme.shop.cart.checkout"));
        assertEquals("", WovenElsewhere.line(
                both(classes("com.acme.shop", 5_000), classes("org.slf4j", WovenElsewhere.WORTH_SAYING - 1)), "com.acme.shop"));
        assertTrue(!WovenElsewhere.line(classes("org.slf4j", WovenElsewhere.WORTH_SAYING), "com.acme.shop").isEmpty());
    }

    @Test
    @DisplayName("silent where no package of the test's own can be named: the default package, and the library's")
    void silentWithoutAPackageToName() {
        assertEquals("", WovenElsewhere.line(classes("org.slf4j", 500), ""));
        assertEquals("", WovenElsewhere.line(classes("org.slf4j", 500), "se.deversity.asynctest.runner"));
    }

    @Test
    @DisplayName("a package that only begins alike is not the test's own, and a class in no package has a place too")
    void packagesAreComparedWhole() {
        String line = WovenElsewhere.line(both(classes("com.acme.shopping", 300), List.of("Main")), "com.acme.shop");

        assertTrue(line.contains("301 classes outside com.acme.shop, 300 of them in com.acme.shopping"), line);
    }
}
