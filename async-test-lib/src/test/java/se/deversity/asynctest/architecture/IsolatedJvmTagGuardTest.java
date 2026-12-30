package se.deversity.asynctest.architecture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.platform.commons.support.AnnotationSupport;

import se.deversity.asynctest.E2E;
import se.deversity.asynctest.IsolatedJvm;

/**
 * Test classes of async-test-lib share JVMs, and a class tagged {@link IsolatedJvm} gets its own (#2336).
 *
 * <p>Two ways this goes wrong without a red test. A class whose premise is a fresh JVM loses its tag
 * and then skips or passes on what earlier classes left. Or one of the two builds stops reading the
 * tag, and the tagged classes run in no execution at all. So this pins the tag set and both builds' split.
 */
class IsolatedJvmTagGuardTest {

    private static final Path TESTS = Path.of("src/test/java");

    /** What the source of a test shows when it measures allocation or heap; {@link AllocationBudgetUnderMutationTest} requires the first. */
    private static final Pattern MEASURES = Pattern.compile("assumeMeasurable\\(\\)|RecordPathAllocation\\.");

    /** Classes that wedge threads for good, or assert something of a JVM where nobody has. */
    private static final List<String> NEED_A_FRESH_JVM = List.of(
            "se.deversity.asynctest.diagnostics.DeadlockDetectorTest",
            "se.deversity.asynctest.diagnostics.StaticInitDeadlockDetectorTest",
            "se.deversity.asynctest.diagnostics.StaticInitSampleSeesVirtualThreadsTest",
            "se.deversity.asynctest.diagnostics.VirtualThreadLockGraphTest");

    @Test
    @DisplayName("@E2E implies @IsolatedJvm, and the tag id is the one the builds select")
    void e2eImpliesTheTag() {
        assertEquals("isolated-jvm", IsolatedJvm.class.getAnnotation(Tag.class).value());
        assertTrue(AnnotationSupport.isAnnotated(E2E.class, IsolatedJvm.class),
                "an EngineTestKit class drives the whole engine, so @E2E has to imply @IsolatedJvm");
    }

    @Test
    @DisplayName("a class that measures allocation, or needs a JVM without deadlocks, carries @IsolatedJvm")
    void classesThatNeedAFreshJvmAreTagged() {
        TreeSet<String> untagged = new TreeSet<>();
        List<Path> tests = testClasses();
        for (Path file : tests) {
            if (MEASURES.matcher(read(file)).find() && !file.endsWith("AllocationBudgetUnderMutationTest.java")
                    && !file.endsWith("IsolatedJvmTagGuardTest.java") && !isTagged(classNameOf(file))) {
                untagged.add(classNameOf(file));
            }
        }
        for (String name : NEED_A_FRESH_JVM) {
            if (!isTagged(name)) {
                untagged.add(name);
            }
        }
        assertTrue(untagged.isEmpty(), "tag these @IsolatedJvm: sharing a JVM moves an allocation budget and makes a"
                + " healthy-JVM assertion skip itself: " + untagged);
    }

    @Test
    @DisplayName("the pom gives the tagged classes a JVM each, and shares the rest")
    void mavenSplitsOnTheTag() {
        String pom = read(Path.of("pom.xml"));
        assertEquals("isolated-jvm", property(pom, "surefire.notShared"));
        assertEquals("true", property(pom, "surefire.sharedJvms"));
        assertEquals("test", property(pom, "surefire.isolatedPhase"));
        String shared = execution(pom, "default-test");
        assertTrue(shared.contains("<reuseForks>${surefire.sharedJvms}</reuseForks>"), shared);
        assertTrue(shared.contains("<excludedGroups>${surefire.excludedGroups},${surefire.notShared}</excludedGroups>"),
                "default-test has to skip both tiers, or the tagged classes run twice: " + shared);
        String isolated = execution(pom, "isolated-jvm");
        assertTrue(isolated.contains("<groups>isolated-jvm</groups>"), isolated);
        assertTrue(isolated.contains("<phase>${surefire.isolatedPhase}</phase>"), isolated);
        assertFalse(isolated.contains("reuseForks") || isolated.contains("excludedGroups"),
                "isolated-jvm keeps the parent's reuseForks=false and its e2e exclusion: " + isolated);
        assertTrue(read(repoRoot().resolve("pom.xml")).contains("<reuseForks>false</reuseForks>"),
                "the parent's default is what isolated-jvm and async-test-agent rely on");
    }

    @Test
    @DisplayName("-Dtest and -Dgroups give one run with a JVM per class, so either finds a class whatever its tag")
    void aNamedSelectionIsOneRun() {
        String pom = read(Path.of("pom.xml"));
        for (String selector : List.of("test", "groups")) {
            Matcher profile = Pattern.compile("<profile>\\s*<id>named-" + (selector.equals("test") ? "tests" : "groups")
                    + "-run-once</id>(.*?)</profile>", Pattern.DOTALL).matcher(pom);
            assertTrue(profile.find(), "no profile for -D" + selector + "; the run without the named class would fail");
            String body = profile.group(1);
            assertTrue(body.contains("<name>" + selector + "</name>") && !body.contains("<value>"),
                    "it has to activate on any -D" + selector + ": " + body);
            assertEquals("false", property(body, "surefire.sharedJvms"));
            assertEquals("a-tag-no-class-has", property(body, "surefire.notShared"),
                    "not empty: with CI's empty e2e exclusion that leaves \",\", which JUnit refuses");
            assertEquals("none", property(body, "surefire.isolatedPhase"));
        }
    }

    @Test
    @DisplayName("Gradle gives a shared JVM more than its default of 512 MB")
    void gradleRaisesTheHeap() {
        Matcher heap = Pattern.compile("^\\s*maxHeapSize = \"(\\d+)g\"", Pattern.MULTILINE)
                .matcher(read(repoRoot().resolve("build.gradle.kts")));
        assertTrue(heap.find() && Integer.parseInt(heap.group(1)) >= 2,
                "FinishedFuturesTest ran out of 512 MB behind the classes it shares a JVM with");
    }

    @Test
    @DisplayName("the pattern Gradle finds the tagged sources with agrees with the annotations")
    void gradleFindsTheSameClasses() {
        String gradle = read(repoRoot().resolve("build.gradle.kts"));
        Matcher declared = Pattern.compile("val isolatedJvmTag = Regex\\(\"\"\"(.*?)\"\"\"").matcher(gradle);
        assertTrue(declared.find(), "build.gradle.kts no longer declares isolatedJvmTag");
        Pattern tag = Pattern.compile(declared.group(1), Pattern.MULTILINE);
        TreeSet<String> disagree = new TreeSet<>();
        int tagged = 0;
        for (Path file : testClasses()) {
            boolean annotated = isTagged(classNameOf(file));
            tagged += annotated ? 1 : 0;
            if (annotated != tag.matcher(read(file)).find()) {
                disagree.add(classNameOf(file));
            }
        }
        assertTrue(tagged > NEED_A_FRESH_JVM.size(), "found " + tagged + " tagged classes; is it looking in the right place?");
        assertTrue(disagree.isEmpty(), "Gradle picks these by their source text, and the text and the annotation disagree."
                + " Write the annotation alone at the start of a line: " + disagree);
    }

    private static boolean isTagged(String className) {
        try {
            return AnnotationSupport.isAnnotated(
                    Class.forName(className, false, IsolatedJvmTagGuardTest.class.getClassLoader()), IsolatedJvm.class);
        } catch (ClassNotFoundException e) {
            throw new AssertionError(className + " was renamed or moved; update this guard", e);
        }
    }

    private static List<Path> testClasses() {
        try (Stream<Path> files = Files.walk(TESTS)) {
            return files.filter(f -> f.toString().endsWith("Test.java")).toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String classNameOf(Path file) {
        String relative = TESTS.relativize(file).toString().replace('\\', '/');
        return relative.substring(0, relative.length() - ".java".length()).replace('/', '.');
    }

    private static String execution(String pom, String id) {
        Matcher m = Pattern.compile("<execution>\\s*<id>" + id + "</id>(.*?)</execution>", Pattern.DOTALL).matcher(pom);
        assertTrue(m.find(), "no Surefire execution " + id + " in async-test-lib/pom.xml");
        return m.group(1);
    }

    private static String property(String xml, String name) {
        Matcher m = Pattern.compile("<" + Pattern.quote(name) + ">([^<]*)</" + Pattern.quote(name) + ">").matcher(xml);
        assertTrue(m.find(), "no <" + name + "> in the block read");
        return m.group(1).strip();
    }

    private static String read(Path path) {
        try {
            return Files.readString(path, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read " + path, e);
        }
    }

    private static Path repoRoot() {
        Path dir = Path.of("").toAbsolutePath();
        for (int i = 0; i < 6 && dir != null; i++) {
            if (Files.isRegularFile(dir.resolve("settings.gradle.kts")) && Files.isRegularFile(dir.resolve("pom.xml"))) {
                return dir;
            }
            dir = dir.getParent();
        }
        throw new IllegalStateException("Could not find the reactor root above " + Path.of("").toAbsolutePath());
    }
}
