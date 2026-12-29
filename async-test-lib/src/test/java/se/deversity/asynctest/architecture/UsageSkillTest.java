package se.deversity.asynctest.architecture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The skill that tells a coding agent how to use the library is one an agent can load, and is true (#2339).
 *
 * <p>Its predecessor sat at {@code .claude/SKILL.md}, where no agent looks, without the frontmatter one needs, and nothing
 * checked it: it named 115 of 169 detectors and a default that ended with 1.13.0. An agent acts on a skill without
 * checking it, so its examples are compiled here and its links and options looked up. {@code DetectorCatalogCoverageTest}
 * holds its detector count and {@code SatelliteVersionsTest} its version.
 */
class UsageSkillTest {

    private static final String LINK_BASE = "https://github.com/PIsberg/async-test-lib/blob/main/";

    /** The limit the Agent Skills format puts on a description. */
    private static final int MAX_DESCRIPTION = 1024;

    private static final Pattern FRONTMATTER = Pattern.compile("\\A---\\R(.*?)\\R---\\R", Pattern.DOTALL);
    private static final Pattern JAVA = Pattern.compile("^```java\\R(.*?)^```", Pattern.MULTILINE | Pattern.DOTALL);
    private static final Pattern CLASS = Pattern.compile("^class (\\w+)", Pattern.MULTILINE);
    private static final Pattern LINK = Pattern.compile("\\]\\(([^)]+)\\)");
    private static final Pattern OPTION = Pattern.compile("`(\\w+) = ");

    @Test
    @DisplayName("it has the frontmatter an agent finds it by")
    void frontmatter() {
        Matcher block = FRONTMATTER.matcher(skill());
        assertTrue(block.find(), "no frontmatter at the top");
        assertEquals("async-test-lib", field(block.group(1), "name"), "the name has to be the directory's");
        String description = field(block.group(1), "description");
        assertTrue(!description.isEmpty() && description.length() <= MAX_DESCRIPTION, description.length() + " characters");
    }

    @Test
    @DisplayName("its Java examples compile")
    void examplesCompile(@TempDir Path out) {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler, "needs a JDK");
        List<JavaFileObject> sources = new ArrayList<>();
        Matcher example = JAVA.matcher(skill());
        while (example.find()) {
            Matcher name = CLASS.matcher(example.group(1));
            assertTrue(name.find(), "an example without a class cannot be copied as it stands: " + example.group(1));
            sources.add(new Source(name.group(1), example.group(1)));
        }
        assertTrue(sources.size() >= 2, "found " + sources.size() + " examples; is it reading the right file?");
        DiagnosticCollector<JavaFileObject> problems = new DiagnosticCollector<>();
        boolean compiled = compiler.getTask(null, null, problems, List.of("-proc:none", "-d", out.toString(),
                "-classpath", System.getProperty("java.class.path")), null, sources).call();
        assertTrue(compiled, problems.getDiagnostics().toString());
    }

    @Test
    @DisplayName("every document it links to exists, and every option it names is one")
    void linksAndOptions() {
        TreeSet<String> wrong = new TreeSet<>();
        int links = 0;
        Matcher link = LINK.matcher(skill());
        while (link.find()) {
            links++;
            String target = link.group(1);
            // Absolute, because an installed skill is a copy without the repository around it.
            if (!target.startsWith(LINK_BASE)
                    || !Files.isRegularFile(repoRoot().resolve(target.substring(LINK_BASE.length()).replaceAll("#.*", "")))) {
                wrong.add(target);
            }
        }
        assertTrue(links >= 5, "found " + links + " links; is it reading the right file?");
        Matcher option = OPTION.matcher(skill());
        while (option.find()) {
            if (!isOption(option.group(1))) {
                wrong.add(option.group(1));
            }
        }
        assertTrue(wrong.isEmpty(), "in the skill, but not in the repository: " + wrong);
    }

    private static boolean isOption(String name) {
        try {
            Class<?> annotation = Class.forName("se.deversity.asynctest.AsyncTest", false, UsageSkillTest.class.getClassLoader());
            return annotation.getDeclaredMethod(name) != null;
        } catch (NoSuchMethodException e) {
            return false;
        } catch (ClassNotFoundException e) {
            throw new AssertionError(e);
        }
    }

    private static String field(String frontmatter, String name) {
        Matcher line = Pattern.compile("^" + name + ": (.+)$", Pattern.MULTILINE).matcher(frontmatter);
        assertTrue(line.find(), "no " + name);
        return line.group(1).strip();
    }

    private static String skill() {
        try {
            return Files.readString(repoRoot().resolve("skills/async-test-lib/SKILL.md"), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Path repoRoot() {
        for (Path dir = Path.of("").toAbsolutePath(); dir != null; dir = dir.getParent()) {
            if (Files.isRegularFile(dir.resolve("settings.gradle.kts")) && Files.isRegularFile(dir.resolve("pom.xml"))) {
                return dir;
            }
        }
        throw new IllegalStateException("Could not find the reactor root above " + Path.of("").toAbsolutePath());
    }

    private static final class Source extends SimpleJavaFileObject {
        private final String code;

        Source(String className, String code) {
            super(URI.create("string:///" + className + ".java"), Kind.SOURCE);
            this.code = code;
        }

        @Override
        public CharSequence getCharContent(boolean ignoreEncodingErrors) {
            return code;
        }
    }
}
