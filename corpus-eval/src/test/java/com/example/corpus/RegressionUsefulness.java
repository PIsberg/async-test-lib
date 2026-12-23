package com.example.corpus;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The regression builds' part of the usefulness comparison (#2083): renders the rows
 * {@code async-findings/usefulness-regressions.sh} wrote for each build under
 * {@code async-findings/regressions/} into a section of the page. {@link UsefulnessComparison}'s
 * {@code report} calls it when it is given those rows.
 *
 * <p>Four runners, not five: the builds do not carry the agent, so there is no "defaults + agent"
 * column, and "as pinned" is each build's own settings. A build may pin one defect with several
 * methods; a run caught the finding when any of them caught it, and the bodies are the fewest a
 * catching method needed.
 */
final class RegressionUsefulness {

    private RegressionUsefulness() { }

    static final Map<String, String> MODES = new LinkedHashMap<>();

    static {
        MODES.put("single", "1 thread");
        MODES.put("plain", "Plain threads");
        MODES.put("defaults", "@AsyncTest defaults");
        MODES.put("pinned", "As pinned");
    }

    private static final Pattern FILE = Pattern.compile("([a-z]+)-(\\d+)\\.tsv");
    private static final Pattern CAUGHT_BY = Pattern.compile("^// caught-by #(\\d+): ([A-Z]+)");
    private static final Pattern HEADER = Pattern.compile("jdk=(\\S+) cores=(\\d+) os=(.+)$");
    private static final List<String> OUTCOMES = List.of("PASS", "FAIL", "SKIP", "ERROR");
    private static final List<String> NO_RUNNER = List.of("recorded outside a round", "A round may record at most");

    /** One finding or twin, per mode: [caught or passed, runs, refused] and the bodies of each catch. */
    private record Tally(String build, String name, Map<String, int[]> byMode, Map<String, List<Long>> bodies) {
        int[] of(String mode) {
            return byMode.computeIfAbsent(mode, k -> new int[3]);
        }
    }

    /**
     * {@return the page section for the rows under {@code rows} (one directory per build, each holding
     * {@code <mode>-<run>.tsv}), with each finding's kind and build read from {@code regressions}}
     * A directory named {@code <build>@<label>} holds the same build measured on another host, for a
     * test its leg skips there (rdf4j's #1922 runs on Windows only, #2119): its rows count only for a
     * finding or twin the build's own directory skipped or has no row for (not one it ran, or one whose
     * class failed first), the first such directory in name order wins, the section names each one's
     * host, and the rows it did not count are listed.
     */
    static String section(Path rows, Path regressions) throws IOException {
        Map<String, String> kinds = new TreeMap<>();
        Map<String, String> builds = new TreeMap<>();
        caughtBy(regressions, kinds, builds);
        Map<String, Tally> findings = new TreeMap<>();
        Map<String, Tally> twins = new TreeMap<>();
        Map<String, Integer> runs = new TreeMap<>();
        Map<String, String> jdkOf = new TreeMap<>();
        String host = "";
        java.util.Set<String> skipped = new java.util.TreeSet<>();
        java.util.Set<String> errored = new java.util.TreeSet<>();
        int truncated = 0;
        List<Path> buildDirs = buildDirs(rows);
        Map<String, Path> seen = new TreeMap<>();
        java.util.Set<String> ranOnItsLeg = new java.util.HashSet<>();
        java.util.Set<String> erroredOnItsLeg = new java.util.HashSet<>();
        java.util.Set<String> ownDirectories = new java.util.HashSet<>();
        Map<String, String> claimedBy = new java.util.HashMap<>();
        Map<String, java.util.Set<String>> measuredElsewhere = new TreeMap<>();
        java.util.Set<String> notCountedElsewhere = new java.util.TreeSet<>();
        for (Path dir : buildDirs) {
            String dirName = dir.getFileName().toString();
            String build = buildOf(dir);
            boolean elsewhere = !build.equals(dirName); // its own directory's name is a prefix, so it was read first
            if (!elsewhere) {
                ownDirectories.add(build);
            }
            Path twice = seen.put(dirName, dir);
            if (twice != null) {
                // A leg measured again sits beside the lost one; summing both counts the lost runs.
                throw new IllegalArgumentException("two row directories for " + dirName + ": " + twice + " and " + dir
                        + "; delete the one from the run that lost the leg");
            }
            List<Path> files;
            try (Stream<Path> list = Files.list(dir)) {
                files = list.sorted().toList();
            }
            for (Path f : files) {
                Matcher name = FILE.matcher(f.getFileName().toString());
                if (!name.matches() || !MODES.containsKey(name.group(1))) {
                    continue;
                }
                String mode = name.group(1);
                runs.merge(dirName + "/" + mode, 1, Integer::sum);
                String elsewhereHost = "";
                Map<String, List<String[]>> byFinding = new TreeMap<>();
                for (String line : Files.readAllLines(f)) {
                    if (line.startsWith("# ")) {
                        Matcher h = HEADER.matcher(line);
                        if (!h.find()) {
                            continue;
                        }
                        if (elsewhere) {
                            elsewhereHost = h.group(3) + ", " + h.group(2) + " cores, JDK " + h.group(1);
                        } else {
                            jdkOf.put(build, h.group(1));
                            host = h.group(3) + ", " + h.group(2) + " cores";
                        }
                        continue;
                    }
                    String[] cell = line.split("\t", -1);
                    if (cell.length != 7 || !OUTCOMES.contains(cell[3]) || !cell[5].matches("\\d+")) {
                        truncated++; // a row cut short, as by a full disk, or glued to the next one
                        continue;
                    }
                    boolean twin = "twin".equals(cell[2]);
                    String key = twin ? build + "/" + cell[0] + "." + cell[1] : cell[2];
                    if (!elsewhere) {
                        if ("ERROR".equals(cell[3])) {
                            erroredOnItsLeg.add(key);
                        } else if (!"SKIP".equals(cell[3])) {
                            ranOnItsLeg.add(key);
                        }
                    } else if (!ownDirectories.contains(build) || ranOnItsLeg.contains(key) || erroredOnItsLeg.contains(key)
                            || !claimedBy.computeIfAbsent(key, k -> dirName).equals(dirName)) {
                        // Only a test its own leg skipped or wrote no row for (disabled on its OS), measured by
                        // the first host that ran it: another host's runs are never summed with the leg's or with
                        // a third host's, and a test the leg could not start is not taken as skipped.
                        notCountedElsewhere.add(dirName + " " + (twin ? cell[0] + "." + cell[1] : "#" + cell[2]));
                        continue;
                    } else if (!"SKIP".equals(cell[3]) && !"ERROR".equals(cell[3])) {
                        measuredElsewhere.computeIfAbsent(elsewhereHost, k -> new java.util.TreeSet<>())
                                .add(twin ? build + " " + cell[0] + "." + cell[1] : "#" + cell[2] + " (" + build + ")");
                    }
                    if ("ERROR".equals(cell[3])) {
                        errored.add("twin".equals(cell[2]) ? build + " " + cell[0] + "." + cell[1] : "#" + cell[2]);
                        continue; // its class failed before it ran: not a run of it
                    }
                    if ("SKIP".equals(cell[3])) {
                        skipped.add("twin".equals(cell[2]) ? build + " " + cell[0] + "." + cell[1] : "#" + cell[2]);
                        continue; // disabled or aborted where it ran: neither a catch nor a miss
                    }
                    if ("twin".equals(cell[2])) {
                        Tally t = twins.computeIfAbsent(build + "/" + cell[0] + "." + cell[1],
                                k -> new Tally(build, cell[0] + "." + cell[1], new LinkedHashMap<>(), new LinkedHashMap<>()));
                        int[] c = t.of(mode);
                        c[1]++;
                        if ("PASS".equals(cell[3])) {
                            c[0]++;
                        } else if (refused(cell)) {
                            c[2]++;
                        }
                    } else {
                        byFinding.computeIfAbsent(cell[2], k -> new ArrayList<>()).add(cell);
                    }
                }
                for (Map.Entry<String, List<String[]>> e : byFinding.entrySet()) {
                    Tally t = findings.computeIfAbsent(e.getKey(),
                            k -> new Tally(build, e.getValue().get(0)[0], new LinkedHashMap<>(), new LinkedHashMap<>()));
                    int[] c = t.of(mode);
                    c[1]++;
                    long fewest = e.getValue().stream().filter(r -> "PASS".equals(r[3]))
                            .mapToLong(r -> Long.parseLong(r[5])).min().orElse(-1);
                    if (fewest >= 0) {
                        c[0]++;
                        t.bodies().computeIfAbsent(mode, k -> new ArrayList<>()).add(fewest);
                    } else if (e.getValue().stream().allMatch(RegressionUsefulness::refused)) {
                        c[2]++;
                    }
                }
            }
        }
        for (Map.Entry<String, Tally> e : findings.entrySet()) {
            if ("SPEC".equals(kinds.get(e.getKey()))) {
                int[] plain = e.getValue().of("plain");
                plain[2] = plain[1]; // a test written without the library has no ready-made check to fail
            }
        }
        List<String> unmeasured = builds.keySet().stream().filter(f -> !findings.containsKey(f))
                .filter(f -> !skipped.contains("#" + f) && !errored.contains("#" + f)).toList();
        List<String> skippedOnly = builds.keySet().stream().filter(f -> !findings.containsKey(f))
                .filter(f -> skipped.contains("#" + f)).toList();
        int perMode = runs.values().stream().mapToInt(Integer::intValue).max().orElse(0);
        Map<String, List<String>> byJdk = new TreeMap<>();
        jdkOf.forEach((b, jdk) -> byJdk.computeIfAbsent(jdk, k -> new ArrayList<>()).add(b));
        String machine = host + "; " + String.join(", ", byJdk.entrySet().stream()
                .map(e -> "JDK " + e.getKey() + " for " + (e.getValue().size() > 3 ? e.getValue().size() + " builds"
                        : String.join(" and ", e.getValue()))).toList())
                + String.join("", measuredElsewhere.entrySet().stream().map(e -> "; " + String.join(", ", e.getValue())
                        + " on " + e.getKey() + ", by hand with the same script, since its leg's OS skips the test").toList());
        long buildCount = buildDirs.stream().map(RegressionUsefulness::buildOf).distinct().count();

        StringBuilder md = new StringBuilder();
        md.append("## The regression builds\n\nThe tagged tests of the ").append(buildCount)
          .append(" regression builds under `async-findings/regressions/`, up to ").append(perMode)
          .append(" runs per mode (a cell gives its own count), measured on CI (`findings-regressions.yml` dispatched with `usefulness-runs`, which runs")
          .append(" `async-findings/usefulness-regressions.sh` per build) on ").append(machine)
          .append(". The same runners as above but four: the builds do not carry the agent, so there is no defaults-with-agent")
          .append(" run, and as pinned is each build's own settings. lmdbjava attaches the agent itself, in every mode. A build may pin one")
          .append(" defect with several methods; a run caught it when any of them did.\n\n");
        md.append("### Summary of the regression builds\n\n| Mode | Caught in every run | In some runs | Never | Not run | Twin runs that failed |\n|---|---|---|---|---|---|\n");
        for (Map.Entry<String, String> mode : MODES.entrySet()) {
            int every = 0;
            int some = 0;
            int never = 0;
            int notRun = 0;
            for (Tally t : findings.values()) {
                int[] c = t.of(mode.getKey());
                if (c[1] == 0) {
                    notRun++;
                } else if (c[2] > 0 || c[0] == 0) {
                    never++;
                } else if (c[0] == c[1]) {
                    every++;
                } else {
                    some++;
                }
            }
            int twinFails = twins.values().stream().map(t -> t.of(mode.getKey())).mapToInt(c -> c[1] - c[0] - c[2]).sum();
            int twinRuns = twins.values().stream().map(t -> t.of(mode.getKey())).mapToInt(c -> c[1] - c[2]).sum();
            md.append("| ").append(mode.getValue()).append(" | ").append(every).append(" | ").append(some).append(" | ")
              .append(never).append(" | ").append(notRun).append(" | ").append(twinFails).append(" of ").append(twinRuns).append(" |\n");
        }
        md.append("\n### Every regression finding\n\n| Finding | Build | Caught by |");
        MODES.values().forEach(v -> md.append(' ').append(v).append(" |"));
        md.append("\n|---|---|---|");
        MODES.values().forEach(v -> md.append("---|"));
        md.append('\n');
        for (Map.Entry<String, Tally> e : findings.entrySet()) {
            md.append("| #").append(e.getKey()).append(" | ").append(e.getValue().build()).append(" | ")
              .append(kinds.getOrDefault(e.getKey(), "?")).append(" |");
            for (String mode : MODES.keySet()) {
                md.append(' ').append(cell(e.getValue().of(mode))).append(" |");
            }
            md.append('\n');
        }
        md.append("\n### Bodies until the catch in the regression builds\n\nAs above: the median over the runs that caught it,")
          .append(" here the fewest bodies any of the finding's methods needed in a run; a dash where no run caught it.\n\n| Finding |");
        MODES.values().forEach(v -> md.append(' ').append(v).append(" |"));
        md.append("\n|---|");
        MODES.values().forEach(v -> md.append("---|"));
        md.append('\n');
        for (Map.Entry<String, Tally> e : findings.entrySet()) {
            md.append("| #").append(e.getKey()).append(" |");
            for (String mode : MODES.keySet()) {
                List<Long> b = e.getValue().bodies().getOrDefault(mode, List.of());
                md.append(' ').append(e.getValue().of(mode)[2] > 0 || b.isEmpty() ? "-" : Long.toString(median(b))).append(" |");
            }
            md.append('\n');
        }
        md.append("\n### Regression twins that failed\n\nTwins with a failed run in some mode; a cell is how many runs passed.")
          .append(" Every other twin passed every run.\n\n");
        List<Tally> failed = twins.values().stream()
                .filter(t -> MODES.keySet().stream().anyMatch(m -> t.of(m)[0] + t.of(m)[2] < t.of(m)[1])).toList();
        if (failed.isEmpty()) {
            md.append("None.\n");
        } else {
            md.append("| Build | Test |");
            MODES.values().forEach(v -> md.append(' ').append(v).append(" |"));
            md.append("\n|---|---|");
            MODES.values().forEach(v -> md.append("---|"));
            md.append('\n');
            for (Tally t : failed) {
                md.append("| ").append(t.build()).append(" | ").append(t.name()).append(" |");
                for (String mode : MODES.keySet()) {
                    md.append(' ').append(cell(t.of(mode))).append(" |");
                }
                md.append('\n');
            }
        }
        List<String> skippedTwins = skipped.stream().filter(s -> !s.startsWith("#")).toList();
        if (!skippedTwins.isEmpty()) {
            md.append("\nTwins disabled or aborted in some run, so not counted there: ")
              .append(String.join(", ", skippedTwins)).append(".\n");
        }
        if (!errored.isEmpty()) {
            md.append("\nNot run in some run because their class failed first (a `@BeforeAll`), so not counted there: ")
              .append(String.join(", ", errored.stream().map(e -> e.startsWith("#") && builds.containsKey(e.substring(1))
                      ? e + " (" + builds.get(e.substring(1)) + ")" : e).toList())).append(".\n");
        }
        if (truncated > 0) {
            md.append("\n").append(truncated).append(" row").append(truncated == 1 ? " was" : "s were")
              .append(" cut short, as a full disk leaves them, and not counted.\n");
        }
        if (!skippedOnly.isEmpty()) {
            md.append("\nDisabled or aborted where measured, so not counted: ")
              .append(String.join(", ", skippedOnly.stream().map(f -> "#" + f + " (" + builds.get(f) + ")").toList()))
              .append(".\n");
        }
        if (!unmeasured.isEmpty()) {
            md.append("\nNot measured (no rows: the build's leg failed or did not run, or the test is disabled on the CI runner's OS): ")
              .append(String.join(", ", unmeasured.stream().map(f -> "#" + f + " (" + builds.get(f) + ")").toList()))
              .append(".\n");
        }
        if (!notCountedElsewhere.isEmpty()) {
            md.append("\nRows from another host not counted (the build's own leg ran the test or could not start it,")
              .append(" the build has no leg of its own, or an earlier host measured it): ").append(String.join(", ", notCountedElsewhere)).append(".\n");
        }
        return md.toString();
    }

    private static boolean refused(String[] cell) {
        return NO_RUNNER.stream().anyMatch(cell[6]::contains);
    }

    private static String cell(int[] c) {
        return c[1] == 0 ? "not run" : c[2] > 0 ? "no check" : c[0] + "/" + c[1];
    }

    /**
     * {@return every directory under {@code rows} holding rows} The script writes one per build, and a
     * download of the workflow's artifacts nests each in its {@code usefulness-<build>} directory.
     */
    private static List<Path> buildDirs(Path rows) throws IOException {
        try (Stream<Path> walk = Files.walk(rows, 3)) {
            return walk.filter(Files::isDirectory).filter(d -> {
                try (Stream<Path> list = Files.list(d)) {
                    return list.anyMatch(f -> FILE.matcher(f.getFileName().toString()).matches());
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }).sorted(java.util.Comparator.comparing(d -> d.getFileName().toString())).toList();
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
    }

    /** {@return the build a row directory measured: its name, up to an {@code @} that labels another host} */
    private static String buildOf(Path dir) {
        String name = dir.getFileName().toString();
        int at = name.indexOf('@');
        return at < 0 ? name : name.substring(0, at);
    }

    private static long median(List<Long> values) {
        List<Long> sorted = values.stream().sorted().toList();
        return sorted.get((sorted.size() - 1) / 2);
    }

    /** Fills each finding's caught-by kind and the build that pins it, from the builds' test sources. */
    private static void caughtBy(Path regressions, Map<String, String> kinds, Map<String, String> builds) throws IOException {
        try (Stream<Path> walk = Files.walk(regressions)) {
            for (Path f : walk.filter(p -> p.toString().endsWith("Test.java"))
                    .filter(p -> p.toString().replace('\\', '/').contains("/src/test/java/")).toList()) {
                for (String line : Files.readAllLines(f)) {
                    Matcher m = CAUGHT_BY.matcher(line);
                    if (m.find() && !"MISS".equals(m.group(2))) { // a recorded miss has no test that catches it
                        kinds.put(m.group(1), m.group(2));
                        builds.put(m.group(1), regressions.relativize(f).getName(0).toString());
                    }
                }
            }
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
    }
}
