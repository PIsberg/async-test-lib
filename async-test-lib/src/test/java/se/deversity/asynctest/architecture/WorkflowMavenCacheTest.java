package se.deversity.asynctest.architecture;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A workflow job that restores a Maven cache also reads it, and only main saves one.
 *
 * <p>{@code actions/setup-java} with {@code cache: maven} restored {@code ~/.m2/repository} and
 * saved it at the end of the job; since #2128 the light jobs restore a {@code maven-<os>-shared-}
 * entry with {@code actions/cache/restore} instead. Six jobs also ran every Maven step with
 * {@code -Dmaven.repo.local=.m2/repository}, a directory inside the workspace: the restore
 * succeeded and the build never looked at it, so every run downloaded every dependency from
 * Central. That is what let a change in how Central serves one 60 MB artifact turn E2E Tests red
 * on {@code main} for a week (#884), and what made a {@code 429 Too Many Requests} fail an
 * examples shard on a PR whose change it never reached (#887).
 *
 * <p>The redirect bought nothing back: each of those jobs installs the library from source before
 * anything resolves it, so a restored copy of the same version is overwritten, not used.
 */
class WorkflowMavenCacheTest {

    /** A job key directly under {@code jobs:}. */
    private static final Pattern JOB_KEY = Pattern.compile("^  ([A-Za-z0-9_-]+):\\s*$");

    @Test
    @DisplayName("#887: no job restores the Maven cache and then points Maven at another repository")
    void aJobThatRestoresTheMavenCacheReadsIt() {
        List<String> unread = new ArrayList<>();
        int caching = 0;
        for (Path file : yamlFiles(repoRoot().resolve(".github/workflows"))) {
            String relative = repoRoot().relativize(file).toString().replace('\\', '/');
            for (List<String> job : jobsOf(readLines(file))) {
                String body = String.join("\n", job);
                if (!setupJavaCaches(job) && !body.contains("uses: actions/cache/restore@")) {
                    continue;
                }
                caching++;
                if (body.contains("maven.repo.local")) {
                    unread.add(relative + ": " + job.get(0).strip());
                }
            }
        }
        assertTrue(unread.isEmpty(),
                "These jobs restore ~/.m2/repository and then run "
                        + "Maven against another repository with -Dmaven.repo.local, so the cache is "
                        + "never read and every run downloads every dependency from Central (#887). "
                        + "Drop the redirect:\n  " + String.join("\n  ", unread));
        assertTrue(caching >= 5,
                "Matched " + caching + " jobs restoring a Maven cache; the workflows have more than that. "
                        + "Fewer means the scan stopped matching, which is not a pass.");
    }

    /**
     * The Maven builds whose dependencies no other job resolves: the examples (the Kotlin compiler
     * among them, 60 MB), the corpus (Guava, Jackson, HikariCP and more), the language fixtures
     * (four compilers) and the consumer fixture, which the JUnit compatibility matrix builds
     * against seven Jupiter versions; that job stayed on the shared entry and failed two runs in a
     * row on a 429 from Central (#1405).
     */
    private static final List<String> OWN_DEPENDENCY_SETS = List.of(
            "-f examples/pom.xml", "-f corpus-eval/pom.xml", "-f consumer-fixture-langs/pom.xml",
            "-f consumer-fixture/pom.xml");

    @Test
    @DisplayName("#890: a job with a dependency set of its own caches it under a key of its own")
    void aJobWithItsOwnDependenciesHasItsOwnCache() {
        List<String> shared = new ArrayList<>();
        int matched = 0;
        for (Path file : yamlFiles(repoRoot().resolve(".github/workflows"))) {
            String relative = repoRoot().relativize(file).toString().replace('\\', '/');
            for (List<String> job : jobsOf(readLines(file))) {
                String body = String.join("\n", job);
                if (OWN_DEPENDENCY_SETS.stream().noneMatch(body::contains) || !body.contains("mvn ")) {
                    continue;
                }
                matched++;
                // The shared entry, setup-java's cache: maven before #2128 and maven-<os>-shared-
                // since, is keyed on the pom hashes alone, one key for every light job, and never
                // saved after a hit: whichever job saved first decides what this one gets.
                if (!body.contains("uses: actions/cache") || setupJavaCaches(job)
                        || body.contains("-shared-")) {
                    shared.add(relative + ": " + job.get(0).strip());
                }
            }
        }
        assertTrue(shared.isEmpty(),
                "These jobs resolve dependencies no other job does, but restore the shared "
                        + "maven-<os>-shared- entry (or setup-java's cache:), which another job filled and nothing refreshes, so "
                        + "they download their own set from Central on every run (#890). Cache "
                        + "~/.m2/repository with actions/cache under a key of their own:\n  "
                        + String.join("\n  ", shared));
        assertTrue(matched >= 4,
                "Matched " + matched + " jobs building the examples, the corpus or the language "
                        + "fixtures; there are at least four. Fewer means the scan stopped matching.");
    }

    /**
     * The two full builds of tests.yml, whose plugins only a full lifecycle runs. On the shared
     * setup-java entry, which a light job saved (42 MB on 2026-11-24, against 167 to 699 MB for the
     * full builds keyed on their own), every leg fetched cyclonedx-maven-plugin from Central at once,
     * and Central's 429 failed five legs in two days, through #1558's six retries (#1570).
     */
    @Test
    @DisplayName("#1570: the Test Suite and Build Maven Project jobs restore a Maven cache of their own")
    void theFullBuildsOfTheTestsWorkflowHaveTheirOwnCache() {
        Path workflow = repoRoot().resolve(".github/workflows/tests.yml");
        List<String> missing = new ArrayList<>();
        int found = 0;
        for (List<String> job : jobsOf(readLines(workflow))) {
            String key = job.get(0).strip();
            if (!key.equals("test:") && !key.equals("build:")) {
                continue;
            }
            found++;
            String body = String.join("\n", job);
            if (setupJavaCaches(job) || !body.contains("key: maven-${{ runner.os }}-tests-")) {
                missing.add(key);
            }
        }
        assertTrue(found == 2, "found " + found + " of the test and build jobs in tests.yml; the scan stopped matching");
        assertTrue(missing.isEmpty(),
                "These tests.yml jobs restore a shared Maven entry instead of a "
                        + "maven-<os>-tests- cache of their own, so their plugins come from Central on "
                        + "every leg and a 429 fails the job (#1570): " + missing);
    }

    /**
     * The guard runs on pull requests only, so it saves no cache and reads whatever another job
     * saved. On the shared entry, which a light job without the source plugin had filled, it fetched
     * maven-source-plugin from Central on every run, and a 429 failed it twice in an hour before it
     * had compared a single locked range. The drift job next to it runs on main too and compiles
     * the same modules. The path list is part of an entry's version, so it has to match as well.
     */
    @Test
    @DisplayName("the Locked Files Guard restores the entry the Guardrail Drift job saves, paths included")
    void theLockedFilesGuardReadsTheDriftJobsCache() {
        String drift = null;
        String guard = null;
        for (List<String> job : jobsOf(readLines(repoRoot().resolve(".github/workflows/guardrails.yml")))) {
            String restore = stepsOf(job).stream()
                    .filter(step -> step.contains("uses: actions/cache/restore@"))
                    .map(step -> step.substring(step.indexOf("path:")))
                    .findFirst().orElse(null);
            switch (job.get(0).strip()) {
                case "guardrail-drift:" -> drift = restore;
                case "locked-files:" -> guard = restore;
                default -> { }
            }
        }
        assertTrue(drift != null && drift.contains("key: maven-"),
                "found no cache restore in the guardrail-drift job; the scan stopped matching");
        assertEquals(drift, guard, "the guard compiles what the drift job does and saves nothing itself, "
                + "so any other entry leaves it fetching plugins from Central, which answers 429");
    }

    /**
     * A restored build of the library's own version would satisfy a later step that expects the
     * one built from this commit, if that install were ever skipped or failed part way (#890). The
     * {@code !~/.m2/repository/se/deversity} lines in the cache paths do not prevent it:
     * actions/cache globs with {@code implicitDescendants: false}, so {@code ~/.m2/repository} is
     * one match archived whole and a negation removes only matches the glob itself produced
     * (reproduced with the toolkit's own {@code resolvePaths}, #2151). They stay only because the
     * paths are part of every entry's cache version, and changing them would make every job miss
     * at once and fetch from Central, which answers with 429 (#2124). So the step right after each
     * restore runs a script, in bash on every OS and unconditionally, that deletes every version of
     * the library a build installed rather than downloaded: a release tag's build, and a main from
     * before #2130, built the released number, so a cached copy of a version number is not the release, and
     * japicmp would compare against it once the pom moved on (#2151 review).
     */
    @Test
    @DisplayName("#890, #2151: the step after every cache restore deletes the locally built versions of this library")
    void aRestoredCacheLosesTheLibrary() {
        List<String> carrying = new ArrayList<>();
        int restores = 0;
        for (Path file : yamlFiles(repoRoot().resolve(".github/workflows"))) {
            String relative = repoRoot().relativize(file).toString().replace('\\', '/');
            List<String> lines = readLines(file);
            for (int i = 0; i < lines.size(); i++) {
                if (!lines.get(i).contains("uses: actions/cache/restore@")) {
                    continue;
                }
                restores++;
                if (!nextStepDeletesTheLibrary(lines, i)) {
                    carrying.add(relative + ":" + (i + 1));
                }
            }
        }
        assertTrue(carrying.isEmpty(),
                "These cache restores are not followed by a step that runs '" + DROP_THE_LIBRARY
                        + "', so a cached build of the library could stand in for the one built "
                        + "from this commit (#890, #2151):\n  " + String.join("\n  ", carrying));
        assertTrue(restores >= 20,
                "Matched " + restores + " actions/cache/restore steps; there are at least 20. Fewer "
                        + "means the scan stopped matching.");
    }

    private static final String DROP_THE_LIBRARY = "bash .github/scripts/drop-restored-library.sh";

    /**
     * {@return whether the step after the one holding line {@code at} runs {@link #DROP_THE_LIBRARY}
     * in bash, with no condition that could skip it and no {@code continue-on-error}}
     */
    private static boolean nextStepDeletesTheLibrary(List<String> lines, int at) {
        List<String> next = nextStep(lines, at);
        boolean runs = false;
        boolean bash = false;
        for (String line : next) {
            String stripped = line.strip();
            if (stripped.startsWith("- ")) {
                stripped = stripped.substring(2).strip();
            }
            if (stripped.startsWith("if:") || stripped.startsWith("continue-on-error:")) {
                return false;
            }
            runs |= stripped.equals("run: " + DROP_THE_LIBRARY);
            bash |= stripped.equals("shell: bash");
        }
        return runs && bash;
    }

    /** {@return the lines of the step after the one holding line {@code at}, empty when there is none} */
    private static List<String> nextStep(List<String> lines, int at) {
        int stepIndent = -1;
        for (int i = at; i >= 0; i--) {
            String stripped = lines.get(i).stripLeading();
            if (stripped.startsWith("- ")) {
                stepIndent = lines.get(i).length() - stripped.length();
                break;
            }
        }
        List<String> step = new ArrayList<>();
        for (int i = at + 1; i < lines.size(); i++) {
            String line = lines.get(i);
            String stripped = line.stripLeading();
            int indent = line.length() - stripped.length();
            if (stripped.isEmpty() || stripped.startsWith("#")) {
                continue;
            }
            boolean startsAStep = indent == stepIndent && stripped.startsWith("- ");
            if (indent < stepIndent || (indent == stepIndent && !startsAStep) || (startsAStep && !step.isEmpty())) {
                break;
            }
            if (startsAStep || !step.isEmpty()) {
                step.add(line);
            }
        }
        return step;
    }

    /**
     * The script tells an install from a download by Maven's own record: {@code _remote.repositories}
     * lists {@code <file>><repository id>=} for a download and {@code <file>>=}, an empty id, for a
     * local install. Deleting by version number instead kept a main build of the released number
     * (#2151 review); deleting the whole group would make every leg fetch japicmp's baseline from
     * Central. This runs the script on a repository under a temporary home.
     */
    @Test
    @DisplayName("#2151: the cache script deletes what a build installed and keeps what Maven downloaded")
    void theDropScriptDeletesWhatABuildInstalled(@TempDir Path home) throws IOException, InterruptedException {
        String bash = bash();
        Assumptions.assumeTrue(bash != null, "no bash on this machine to run the script with (Git Bash on Windows)");
        Path group = home.resolve(".m2/repository/se/deversity/async-test-lib");
        java.util.Map<String, String> markers = new java.util.LinkedHashMap<>();
        markers.put("async-test-lib/1.0-installed", "a.jar>=\n");
        markers.put("async-test-lib/1.0-installed-crlf", "a.jar>=\r\n");
        markers.put("async-test-lib/1.0-downloaded", "a.jar>central=\n");
        markers.put("async-test-lib/1.0-downloaded-hashed", "a.jar>central-8fac3ebd=\n");
        markers.put("async-test-agent/1.0-mixed", "a.jar>central=\nb.jar>=\n");
        markers.put("async-test-agent/1.0-unmarked", null);
        for (java.util.Map.Entry<String, String> version : markers.entrySet()) {
            Path dir = Files.createDirectories(group.resolve(version.getKey()));
            Files.writeString(dir.resolve("a.jar"), "jar");
            if (version.getValue() != null) {
                Files.writeString(dir.resolve("_remote.repositories"), "#NOTE: a header\n" + version.getValue());
            }
        }
        Path otherGroup = Files.createDirectories(home.resolve(".m2/repository/se/deversity/vibetags/x/1.0"));
        Files.writeString(otherGroup.resolve("_remote.repositories"), "x.jar>=\n");

        ProcessBuilder run = new ProcessBuilder(bash,
                repoRoot().resolve(".github/scripts/drop-restored-library.sh").toString().replace('\\', '/'))
                .redirectErrorStream(true);
        run.environment().put("HOME", home.toString().replace('\\', '/'));
        String output = runToEnd(run);

        List<String> kept = new ArrayList<>();
        for (String version : markers.keySet()) {
            if (Files.exists(group.resolve(version))) {
                kept.add(version);
            }
        }
        assertEquals(List.of("async-test-lib/1.0-downloaded", "async-test-lib/1.0-downloaded-hashed"), kept,
                "only the versions Maven downloaded stay; installed, mixed and unrecorded ones go: " + output);
        assertTrue(Files.exists(otherGroup), "another group under se/deversity is not touched: " + output);

        Path empty = Files.createDirectories(home.resolve("empty-home"));
        run.environment().put("HOME", empty.toString().replace('\\', '/'));
        runToEnd(run); // a cache miss restores no group, and the step must not fail on it
    }

    /** {@return the script's output} Fails on a non-zero exit, and kills a script that hangs. */
    private static String runToEnd(ProcessBuilder run) throws IOException, InterruptedException {
        Process process = run.redirectOutput(ProcessBuilder.Redirect.PIPE).start();
        java.util.concurrent.CompletableFuture<byte[]> read = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
            try {
                return process.getInputStream().readAllBytes();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
        if (!process.waitFor(60, java.util.concurrent.TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new AssertionError("the cache script did not finish in 60 s");
        }
        String output = new String(read.join(), StandardCharsets.UTF_8);
        assertEquals(0, process.exitValue(), output);
        return output;
    }

    /**
     * Gradle's {@code publishToMavenLocal} writes no {@code _remote.repositories}, so a jar it put
     * over a downloaded one keeps the download's record and the cache script keeps it (#2151 review).
     */
    @Test
    @DisplayName("#2151: no job that restores a Maven cache publishes to it with Gradle")
    void noCachedJobPublishesToMavenLocalWithGradle() {
        List<String> publishing = new ArrayList<>();
        int restoring = 0;
        int publishers = 0;
        for (Path file : yamlFiles(repoRoot().resolve(".github/workflows"))) {
            for (List<String> job : jobsOf(readLines(file))) {
                String body = String.join("\n", job);
                boolean restores = body.contains("uses: actions/cache/restore@");
                // Every task Gradle names for it ends so: publishToMavenLocal, publish<Name>PublicationToMavenLocal.
                boolean publishes = body.contains("ToMavenLocal");
                restoring += restores ? 1 : 0;
                publishers += publishes ? 1 : 0;
                if (restores && publishes) {
                    publishing.add(repoRoot().relativize(file) + ": " + job.get(0).strip());
                }
            }
        }
        assertTrue(publishing.isEmpty(), "These jobs restore a Maven cache and publish to the local repository "
                + "with Gradle, whose jars the cache script cannot tell from downloads: " + publishing);
        assertTrue(restoring >= 20 && publishers >= 1, "matched " + restoring + " jobs restoring a Maven cache and "
                + publishers + " publishing with Gradle; fewer means the scan stopped matching");
    }

    /** {@return a bash to run the cache script with, or null} On Windows, Git Bash: {@code bash} there is WSL's. */
    private static String bash() {
        if (!System.getProperty("os.name", "").startsWith("Windows")) {
            return "bash";
        }
        for (String root : new String[] {System.getenv("ProgramW6432"), System.getenv("ProgramFiles"), "C:\\Program Files"}) {
            if (root != null) {
                Path candidate = Path.of(root, "Git", "bin", "bash.exe");
                if (Files.isExecutable(candidate)) {
                    return candidate.toString();
                }
            }
        }
        return null;
    }

    /**
     * A cache saved by a pull request is visible to that pull request alone, yet it counts against
     * the repository's 10 GB quota, and GitHub evicts the least recently used entries once the quota
     * is full. On 2026-12-12 the quota stood at 10.9 GB: PR #2123 had saved 21 entries (6.5 GB) that
     * nothing else could read, and the per-leg entries of the findings regression matrix held most of
     * the rest. That evicted the entries main had saved, the next pull request restored nothing, and
     * every job fetched its full dependency set from Central at once, which is what Central answers
     * with 429. So {@code actions/cache} (which saves from every branch) is not used; a job restores
     * with {@code actions/cache/restore} and saves with {@code actions/cache/save} on main only,
     * where every branch can restore it.
     */
    @Test
    @DisplayName("only main saves a Maven cache; a pull request restores what main saved")
    void onlyMainSavesACache() {
        List<String> offending = new ArrayList<>();
        int saves = 0;
        for (Path file : yamlFiles(repoRoot().resolve(".github/workflows"))) {
            String relative = repoRoot().relativize(file).toString().replace('\\', '/');
            for (List<String> job : jobsOf(readLines(file))) {
                for (String step : stepsOf(job)) {
                    if (step.contains("uses: actions/cache@")) {
                        offending.add(relative + ": " + job.get(0).strip()
                                + " uses actions/cache, which saves from every branch");
                    }
                    // setup-java saves its cache in a post step on any branch whose pom hash has no
                    // entry yet, so a pom-changing pull request saved one entry per OS (#2128); any
                    // cache: input does, maven, 'maven' or gradle alike.
                    if (step.contains("uses: actions/setup-java@") && SETUP_JAVA_CACHE.matcher(step).find()) {
                        offending.add(relative + ": " + job.get(0).strip()
                                + " uses setup-java's cache: input, which saves from every branch");
                    }
                    if (step.contains("uses: actions/cache/save@")) {
                        saves++;
                        if (!step.contains("github.ref == 'refs/heads/main'")) {
                            offending.add(relative + ": " + job.get(0).strip()
                                    + " saves a cache without the github.ref == 'refs/heads/main' condition");
                        }
                        if (step.contains("matrix.build")) {
                            offending.add(relative + ": " + job.get(0).strip()
                                    + " saves one cache per matrix leg; 50 legs of 200 to 590 MB do not fit the quota");
                        }
                    }
                }
            }
        }
        assertTrue(offending.isEmpty(),
                "A cache saved off main is readable by that branch alone and evicts main's entries "
                        + "from the 10 GB quota, so the next run fetches everything from Central and "
                        + "draws 429s. Restore with actions/cache/restore and save with "
                        + "actions/cache/save under if: github.ref == 'refs/heads/main':\n  "
                        + String.join("\n  ", offending));
        assertTrue(saves >= 8,
                "Matched " + saves + " actions/cache/save steps; the workflows have more than that. "
                        + "Fewer means the scan stopped matching, which is not a pass.");
    }

    @Test
    @DisplayName("a setup-java cache: input is found however it is spelled (#2128 review)")
    void theCacheInputIsFoundHoweverItIsSpelled() {
        for (String input : List.of("          cache: maven\n", "          cache : maven\n", "          'cache': maven\n",
                "          \"cache\": 'gradle'\n", "        with: { java-version: '21', cache: maven }\n",
                "          cache:\n            maven\n", "          Cache: maven\n")) {
            assertTrue(SETUP_JAVA_CACHE.matcher(input).find(), "not found: " + input);
        }
        for (String input : List.of("          cache-dependency-path: '**/pom.xml'\n", "          cache-read-only: true\n",
                "          java-version: '21'\n", "          cache:\n          java-version: '21'\n",
                "      - name: Set up JDK, cache: none\n")) {
            assertFalse(SETUP_JAVA_CACHE.matcher(input).find(), "not a cache: input: " + input);
        }
    }

    /** {@return whether a setup-java step of the job has a cache: input} */
    private static boolean setupJavaCaches(List<String> job) {
        return stepsOf(job).stream()
                .anyMatch(step -> step.contains("uses: actions/setup-java@") && SETUP_JAVA_CACHE.matcher(step).find());
    }

    /** A {@code cache:} input, however its value is spelled (#2128 review). */
    private static final Pattern SETUP_JAVA_CACHE =
            Pattern.compile("(?im)^([ \\t]+)[\"']?cache[\"']?[ \\t]*:(?:[ \\t]*[^\\s#]|[ \\t]*\\r?\\n\\1[ \\t]+\\S)|[{,][ \\t]*[\"']?cache[\"']?[ \\t]*:(?=[^{}\\n]*\\})");

    /** The steps of a job as text, each starting at its {@code - } line. */
    private static List<String> stepsOf(List<String> job) {
        List<String> steps = new ArrayList<>();
        StringBuilder current = null;
        for (String line : job) {
            if (line.startsWith("      - ")) {
                if (current != null) {
                    steps.add(current.toString());
                }
                current = new StringBuilder();
            }
            if (current != null) {
                current.append(line).append('\n');
            }
        }
        if (current != null) {
            steps.add(current.toString());
        }
        return steps;
    }

    /** The lines of each job under {@code jobs:}, its key line first. */
    /** The job id setup-gradle keys a job's Gradle User Home under: the override, else the job key. */
    private static final Pattern CACHE_KEY_JOB = Pattern.compile("GRADLE_BUILD_ACTION_CACHE_KEY_JOB:\\s*(\\S+)");

    /**
     * setup-gradle keys the Gradle User Home by job id, and a PR only reads what main saved
     * (pull-request runs are read-only). A PR-only job whose id no main-run job shares never finds
     * an entry of its own kind: the restore falls through to the newest entry for the OS, whatever
     * job saved it. The PR examples shard restored a 3 MB test-shard home without the Kotlin
     * plugin and fetched it from Central, which answered 429 (#2159). The two jobs share an id
     * through {@code GRADLE_BUILD_ACTION_CACHE_KEY_JOB}.
     */
    @Test
    @DisplayName("#2159: a PR-only Gradle job restores the cache a main-run job saves")
    void aPullRequestOnlyGradleJobSharesItsCacheKeyWithAMainRunJob() {
        List<String> orphaned = new ArrayList<>();
        int prOnly = 0;
        for (Path file : yamlFiles(repoRoot().resolve(".github/workflows"))) {
            String relative = repoRoot().relativize(file).toString().replace('\\', '/');
            List<String> savedOnMain = new ArrayList<>();
            List<List<String>> pullRequestOnly = new ArrayList<>();
            for (List<String> job : jobsOf(readLines(file))) {
                String body = String.join("\n", job);
                if (!body.contains("uses: gradle/actions/setup-gradle@")) {
                    continue;
                }
                String condition = job.stream().filter(l -> l.startsWith("    if:")).findFirst().orElse("");
                if (condition.contains("'pull_request'") && !condition.contains("'push'")) {
                    pullRequestOnly.add(job);
                } else if (condition.isEmpty() || condition.contains("'push'")) {
                    savedOnMain.add(cacheKeyJob(job));
                }
            }
            for (List<String> job : pullRequestOnly) {
                prOnly++;
                if (!savedOnMain.contains(cacheKeyJob(job))) {
                    orphaned.add(relative + ": " + job.get(0).strip() + " keys its cache as '" + cacheKeyJob(job)
                            + "', which no job run on main saves");
                }
            }
        }
        assertTrue(prOnly >= 1, "Matched no PR-only Gradle job; gradle-tests.yml has one, so the scan stopped matching");
        assertEquals(List.of(), orphaned, "Set GRADLE_BUILD_ACTION_CACHE_KEY_JOB to the main-run job's id");
    }

    /** {@return the job id setup-gradle puts in this job's cache key} */
    private static String cacheKeyJob(List<String> job) {
        for (String line : job) {
            java.util.regex.Matcher m = CACHE_KEY_JOB.matcher(line);
            if (m.find()) {
                return m.group(1);
            }
        }
        java.util.regex.Matcher key = JOB_KEY.matcher(job.get(0));
        return key.matches() ? key.group(1) : job.get(0).strip();
    }

    private static List<List<String>> jobsOf(List<String> lines) {
        List<List<String>> jobs = new ArrayList<>();
        boolean inJobs = false;
        List<String> current = null;
        for (String line : lines) {
            if (line.startsWith("jobs:")) {
                inJobs = true;
                continue;
            }
            if (!inJobs) {
                continue;
            }
            if (!line.isBlank() && !line.startsWith(" ") && !line.startsWith("#")) {
                break;
            }
            if (JOB_KEY.matcher(line).matches()) {
                current = new ArrayList<>();
                jobs.add(current);
            }
            // A comment may name what it explains ("cache: maven"); only the YAML itself counts.
            if (current != null && !line.strip().startsWith("#")) {
                current.add(line);
            }
        }
        return jobs;
    }

    private static List<Path> yamlFiles(Path root) {
        if (!Files.isDirectory(root)) {
            return List.of();
        }
        try (Stream<Path> files = Files.list(root)) {
            return files.filter(Files::isRegularFile)
                    .filter(p -> p.toString().endsWith(".yml") || p.toString().endsWith(".yaml"))
                    .sorted()
                    .toList();
        } catch (IOException e) {
            throw new UncheckedIOException("Could not list " + root, e);
        }
    }

    private static List<String> readLines(Path path) {
        try {
            return Files.readAllLines(path, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read " + path, e);
        }
    }

    private static Path repoRoot() {
        Path dir = Path.of("").toAbsolutePath();
        for (int i = 0; i < 6 && dir != null; i++) {
            if (Files.isRegularFile(dir.resolve("pom.xml"))
                    && Files.isDirectory(dir.resolve(".github"))) {
                return dir;
            }
            dir = dir.getParent();
        }
        throw new IllegalStateException(
                "Could not find the reactor root (a directory holding pom.xml and .github/) above "
                        + Path.of("").toAbsolutePath());
    }
}
