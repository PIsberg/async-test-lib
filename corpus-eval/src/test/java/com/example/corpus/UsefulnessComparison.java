package com.example.corpus;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The usefulness comparison (#1936): how often each pinned async-findings defect in this module
 * is caught when the same body runs on one thread, under a threaded test written without the
 * library, under {@code @AsyncTest} defaults with and without the agent, and as the test pins it.
 * {@code async-findings/usefulness-compare.sh} drives it; it is not a test and Surefire never runs it.
 *
 * <ul>
 *   <li>{@code run <out.tsv>}: runs every {@code @Test} method of every {@code *LibraryDefect*Test}
 *       class but the known miss once, in this JVM, under the runner {@code -Dasyncfindings.mode}
 *       names ({@link LibraryDefectRuns#MODE}), and writes one line per method, with the bodies the
 *       method ran until it failed ({@link LibraryDefectRuns#bodiesToFailure}, #2083).</li>
 *   <li>{@code report <dir> <page.md> <source dir>}: reads every {@code <mode>-<run>.tsv} in
 *       {@code dir} and writes the page, with each finding's {@code caught-by} kind read from the
 *       test's source, and the replay section when {@code dir} holds a {@code replay.tsv}.</li>
 *   <li>{@code replay <out.tsv> <times>}: runs every defect method once under a controlled schedule and,
 *       when a round failed and the runner printed its seed, {@code times} more with every round on
 *       that seed, as a user pasting the line would, and {@code times} on other seeds (#1943);
 *       {@link SeedTap} reads the line. {@code async-findings/replay-compare.sh} drives it.</li>
 *   <li>{@code runseed <out.tsv> <times> [<finding>...]}: runs every defect method, or those of the
 *       findings named, once under a controlled schedule and, when it was caught and the runner printed
 *       its run seed, {@code times} more on that run seed and {@code times} on other run seeds (#2216).
 *       {@code RUN_SEED=1 async-findings/replay-compare.sh} drives it.</li>
 * </ul>
 *
 * <p>A defect method carries {@code @Tag("async-finding-N")}; every other method is its twin, the
 * same body made correct, so a twin that fails in a mode is a false alarm of that mode.
 */
public final class UsefulnessComparison {

    /** The modes in the order the page shows them, with their column headings. */
    private static final Map<String, String> MODES = new LinkedHashMap<>();

    static {
        MODES.put("single", "1 thread");
        MODES.put("plain", "Plain threads");
        MODES.put("defaults", "@AsyncTest defaults");
        MODES.put("defaults-agent", "Defaults + agent");
        MODES.put("pinned", "As pinned");
    }

    private static final String KNOWN_MISS = "LibraryDefectKnownMissTest";
    private static final String TAG = "async-finding-";
    /** What {@code OperationHistory} says when it is checked outside a library round. */
    private static final List<String> NO_RUNNER = List.of("recorded outside a round", "A round may record at most");
    private static final Pattern CAUGHT_BY = Pattern.compile("^// caught-by #(\\d+): ([A-Z]+)");
    private static final Pattern FILE = Pattern.compile("([a-z-]+)-(\\d+)\\.tsv");

    private UsefulnessComparison() { }

    public static void main(String[] args) throws Exception {
        if (args.length == 2 && "run".equals(args[0])) {
            run(Path.of(args[1]));
        } else if (args.length == 3 && "replay".equals(args[0])) {
            try {
                replay(Path.of(args[1]), Integer.parseInt(args[2]));
            } catch (Throwable t) {
                t.printStackTrace();
                System.exit(1); // a library thread left running must not hold the JVM open
            }
            System.exit(0);
        } else if (args.length >= 3 && "runseed".equals(args[0])) {
            try {
                runSeeds(Path.of(args[1]), Integer.parseInt(args[2]), List.of(args).subList(3, args.length));
            } catch (Throwable t) {
                t.printStackTrace();
                System.exit(1); // a library thread left running must not hold the JVM open
            }
            System.exit(0);
        } else if (args.length == 4 && "report".equals(args[0])) {
            report(Path.of(args[1]), Path.of(args[2]), Path.of(args[3]), null, null);
        } else if (args.length == 6 && "report".equals(args[0])) {
            report(Path.of(args[1]), Path.of(args[2]), Path.of(args[3]), Path.of(args[4]), Path.of(args[5]));
        } else {
            throw new IllegalArgumentException("usage: run <out.tsv> | replay <out.tsv> <times> | runseed <out.tsv> <times> [<finding>...] | report <dir> <page.md> <source dir>"
                    + " [<regression rows dir> <async-findings/regressions>]");
        }
    }

    private static List<Class<?>> defectClasses() throws Exception {
        Path classes = Path.of(UsefulnessComparison.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        Path pkg = classes.resolve("com/example/corpus");
        List<Class<?>> found = new ArrayList<>();
        try (Stream<Path> files = Files.list(pkg)) {
            for (Path f : files.sorted().toList()) {
                String name = f.getFileName().toString();
                if (name.endsWith("Test.class") && name.contains("LibraryDefect") && !name.contains("$")
                        && !name.startsWith(KNOWN_MISS)) {
                    found.add(Class.forName("com.example.corpus." + name.substring(0, name.length() - 6)));
                }
            }
        }
        return found;
    }

    private static void run(Path out) throws Exception {
        List<String> lines = new ArrayList<>();
        lines.add("# mode=" + LibraryDefectRuns.mode + " jdk=" + System.getProperty("java.version")
                + " cores=" + Runtime.getRuntime().availableProcessors() + " os=" + System.getProperty("os.name"));
        LibraryDefectRuns.counting = true;
        for (Class<?> c : defectClasses()) {
            Constructor<?> ctor = c.getDeclaredConstructor();
            ctor.setAccessible(true);
            Method[] methods = c.getDeclaredMethods();
            Arrays.sort(methods, Comparator.comparing(Method::getName));
            for (Method m : methods) {
                if (!m.isAnnotationPresent(Test.class)) {
                    continue;
                }
                Tag tag = m.getAnnotation(Tag.class);
                String finding = tag != null && tag.value().startsWith(TAG) ? tag.value().substring(TAG.length()) : "twin";
                m.setAccessible(true);
                LibraryDefectRuns.resetCount();
                long start = System.nanoTime();
                String outcome = "PASS";
                String why = "";
                try {
                    m.invoke(ctor.newInstance());
                } catch (InvocationTargetException e) {
                    outcome = "FAIL";
                    why = String.valueOf(e.getCause()).lines().findFirst().orElse("").replace('\t', ' ');
                }
                long ms = (System.nanoTime() - start) / 1_000_000;
                if ("PASS".equals(outcome)) {
                    why = LibraryDefectRuns.firstThrow(); // what a defect's test caught, when a body threw it
                }
                lines.add(String.join("\t", c.getSimpleName(), m.getName(), finding, outcome, Long.toString(ms),
                        Long.toString(LibraryDefectRuns.bodiesToFailure()), why.length() > 200 ? why.substring(0, 200) : why));
                System.out.println(lines.get(lines.size() - 1));
            }
        }
        Files.write(out, lines);
        System.exit(0); // a library thread left running must not hold the JVM open
    }

    /**
     * The seed line a failing controlled run prints ({@code RunReporter.replayHint}): the failing
     * round's seed, and how many times a worker escaped the schedule in it or work started beside it.
     */
    record SeedLine(long seed, int escapes) {
        private static final Pattern LINE = Pattern.compile("\\[AsyncTest] Failure with replaySeed=(-?\\d+)L \\S+ (.*)");
        private static final Pattern ESCAPED = Pattern.compile("under (?:scheduleDepth = \\d+, )?controlledSchedule = true, but (.*)");
        private static final String EXACT = "controlledSchedule = true) to replay this interleaving";

        /**
         * {@return the line's seed and escapes, or {@code null} for any other line, including the seed
         * line of a run without a controlled schedule, which has no interleaving to replay}
         */
        static SeedLine parse(String line) {
            Matcher m = LINE.matcher(line.strip());
            if (!m.matches()) {
                return null;
            }
            if (m.group(2).contains(EXACT)) {
                return new SeedLine(Long.parseLong(m.group(1)), 0);
            }
            Matcher escaped = ESCAPED.matcher(m.group(2));
            return escaped.find() ? new SeedLine(Long.parseLong(m.group(1)), (int) times(escaped.group(1))) : null;
        }
    }

    private static final Pattern TIMES = Pattern.compile("(\\d+) time\\(s\\) (?:a worker|work) ");

    /** {@return how often a seed line says the schedule did not decide what ran: a worker's escape, or work beside it} */
    private static long times(String said) {
        return TIMES.matcher(said).results().mapToLong(r -> Long.parseLong(r.group(1))).sum();
    }

    /**
     * The run seed a controlled run prints ({@code RunReporter.failedRunSeedHint} and its siblings): the
     * seed its rounds' seeds were drawn from, and how many times a worker escaped the schedule in it or
     * work started beside it.
     */
    record RunSeedLine(long seed, long escapes) {
        private static final Pattern LINE = Pattern.compile("\\[AsyncTest] .* drawn from runSeed=(-?\\d+)L\\. (.*)");
        private static final Pattern CONTROLLED = Pattern.compile(
                "paste into @AsyncTest\\(runSeed=\\.\\.\\., (?:scheduleDepth = \\d+, )?controlledSchedule = true\\)");
        private static final Pattern ESCAPED = Pattern.compile("Over the run, (.*)");

        /** {@return the line's run seed and escapes, or {@code null} for any other line and for a run without a controlled schedule} */
        static RunSeedLine parse(String line) {
            Matcher m = LINE.matcher(line.strip());
            if (!m.matches() || !CONTROLLED.matcher(m.group(2)).find()) {
                return null;
            }
            Matcher escaped = ESCAPED.matcher(m.group(2));
            return new RunSeedLine(Long.parseLong(m.group(1)), escaped.find() ? times(escaped.group(1)) : 0);
        }
    }

    /**
     * Copies everything written to {@code System.err} while installed, and still passes it on, so
     * the replay measurement reads the seed line the runner prints for its user.
     */
    static final class SeedTap {
        private final PrintStream original;
        private final ByteArrayOutputStream captured = new ByteArrayOutputStream();

        private SeedTap(PrintStream original) {
            this.original = original;
        }

        static SeedTap install() {
            PrintStream original = System.err;
            SeedTap tap = new SeedTap(original);
            OutputStream tee = new OutputStream() {
                @Override
                public void write(int b) {
                    synchronized (tap.captured) {
                        tap.captured.write(b);
                    }
                    original.write(b);
                }

                @Override
                public void write(byte[] b, int off, int len) {
                    synchronized (tap.captured) {
                        tap.captured.write(b, off, len);
                    }
                    original.write(b, off, len);
                }

                @Override
                public void flush() {
                    original.flush();
                }
            };
            System.setErr(new PrintStream(tee, true, original.charset()));
            return tap;
        }

        /** {@return the first seed line written since {@link #install}, or {@code null} when none was} */
        SeedLine first() {
            return text().lines().map(SeedLine::parse).filter(java.util.Objects::nonNull).findFirst().orElse(null);
        }

        /** {@return the last run seed line, a method's failing run being its last, or {@code null} when none was written} */
        RunSeedLine runSeed() {
            return text().lines().map(RunSeedLine::parse).filter(java.util.Objects::nonNull)
                    .reduce((earlier, later) -> later).orElse(null);
        }

        private String text() {
            System.err.flush();
            synchronized (captured) {
                return captured.toString(charset());
            }
        }

        private Charset charset() {
            return original.charset();
        }

        void uninstall() {
            System.err.flush();
            System.setErr(original);
        }
    }

    /**
     * One run of a defect method: whether its test caught the defect, the seed line it printed, why
     * it failed when it missed, and the first body failure with the run and round it came from.
     */
    private record Attempt(boolean caught, SeedLine line, RunSeedLine runLine, String why, String thrown, int run,
                           long round) {

        /**
         * Whether the test caught the defect and a body failed in the first round of the first run:
         * every round of a replay runs the printed seed, so a seed that replays fails at once. The
         * test's own verdict decides what counts as the defect, as it does for every other mode.
         */
        boolean caughtFirst() {
            return caught && run == 0 && round == 0;
        }
    }

    private static Attempt attempt(Constructor<?> ctor, Method m, String mode, long seed)
            throws ReflectiveOperationException {
        LibraryDefectRuns.mode = mode;
        LibraryDefectRuns.replaySeed = seed;
        LibraryDefectRuns.runSeed = seed;
        LibraryDefectRuns.resetCount();
        SeedTap tap = SeedTap.install();
        boolean caught = true;
        String why = "";
        try {
            m.invoke(ctor.newInstance());
        } catch (InvocationTargetException e) {
            caught = false;
            why = String.valueOf(e.getCause()).lines().findFirst().orElse("").replace('\t', ' ');
        } finally {
            tap.uninstall();
            LibraryDefectRuns.mode = "library";
        }
        return new Attempt(caught, tap.first(), tap.runSeed(), why.length() > 200 ? why.substring(0, 200) : why,
                LibraryDefectRuns.firstThrow().replace('\t', ' '), LibraryDefectRuns.failingRun(),
                LibraryDefectRuns.failingRound());
    }

    /** Spreads the control seeds away from the printed one (the golden-ratio step OperationHistory uses). */
    private static final long CONTROL_STEP = 0x9E3779B97F4A7C15L;

    /**
     * Runs every defect once under a controlled schedule and, when it printed a seed, {@code times}
     * more with every round on that seed and {@code times} on other seeds, counting for each how
     * many caught the defect in their first round and how many in any; the other seeds say how
     * often either happens anyway. Rows are written as they come, so a failure part way keeps the
     * rows before it.
     */
    private static void replay(Path out, int times) throws Exception {
        Files.writeString(out, "# replay date=" + java.time.LocalDate.now() + " jdk=" + System.getProperty("java.version")
                + " cores=" + Runtime.getRuntime().availableProcessors() + " os=" + System.getProperty("os.name") + "\n");
        LibraryDefectRuns.counting = true;
        for (Class<?> c : defectClasses()) {
            Constructor<?> ctor = c.getDeclaredConstructor();
            ctor.setAccessible(true);
            Method[] methods = c.getDeclaredMethods();
            Arrays.sort(methods, Comparator.comparing(Method::getName));
            for (Method m : methods) {
                Tag tag = m.getAnnotation(Tag.class);
                if (!m.isAnnotationPresent(Test.class) || tag == null || !tag.value().startsWith(TAG)) {
                    continue; // a twin has no failing round to replay
                }
                m.setAccessible(true);
                Attempt first = attempt(ctor, m, "controlled", 0);
                int replayedFirst = 0;
                int controlFirst = 0;
                int replayedAny = 0;
                int controlAny = 0;
                int replays = 0;
                if (first.line() != null) {
                    long seed = first.line().seed();
                    for (; replays < times; replays++) {
                        Attempt again = attempt(ctor, m, "replay", seed);
                        if (again.line() != null && again.line().seed() != seed) {
                            throw new IllegalStateException(m.getName() + ": a replay on " + seed
                                    + " printed seed " + again.line().seed() + "; the seed did not reach the run");
                        }
                        replayedFirst += again.caughtFirst() ? 1 : 0;
                        replayedAny += again.caught() ? 1 : 0;
                        Attempt other = attempt(ctor, m, "replay", seed + (replays + 1) * CONTROL_STEP);
                        controlFirst += other.caughtFirst() ? 1 : 0;
                        controlAny += other.caught() ? 1 : 0;
                    }
                }
                String outcome = first.caught() ? "CAUGHT"
                        : first.why().contains("timed out") ? "TIMEOUT" : "MISSED";
                String row = String.join("\t", c.getSimpleName(), m.getName(), tag.value().substring(TAG.length()),
                        outcome,
                        first.line() == null ? "" : Long.toString(first.line().seed()),
                        first.line() == null ? "" : Integer.toString(first.line().escapes()),
                        first.round() < 0 ? "" : first.run() + ":" + first.round(),
                        Integer.toString(replays), Integer.toString(replayedFirst), Integer.toString(controlFirst),
                        Integer.toString(replayedAny), Integer.toString(controlAny),
                        first.caught() ? first.thrown() : first.why());
                Files.writeString(out, row + "\n", StandardOpenOption.APPEND);
                System.out.println(row);
            }
        }
    }

    /**
     * Runs the defects of {@code findings}, or all of them, once under a controlled schedule and, when the
     * defect was caught and a run seed printed, {@code times} more on that run seed and {@code times} on
     * other run seeds. Counts how many caught the defect, and how many had a body fail in the same round of
     * the same run as the first: a failure that needs earlier rounds comes back only there (#2216).
     */
    private static void runSeeds(Path out, int times, List<String> findings) throws Exception {
        Files.writeString(out, "# runseed date=" + java.time.LocalDate.now() + " jdk=" + System.getProperty("java.version")
                + " cores=" + Runtime.getRuntime().availableProcessors() + " os=" + System.getProperty("os.name") + "\n"
                + "# class\tmethod\tfinding\tcaught\trunSeed\tescapes\trun:round\treplays\tsameRound\tcaught"
                + "\totherSameRound\totherCaught\twhat\n");
        LibraryDefectRuns.counting = true;
        for (Class<?> c : defectClasses()) {
            Constructor<?> ctor = c.getDeclaredConstructor();
            ctor.setAccessible(true);
            Method[] methods = c.getDeclaredMethods();
            Arrays.sort(methods, Comparator.comparing(Method::getName));
            for (Method m : methods) {
                Tag tag = m.getAnnotation(Tag.class);
                String finding = tag == null ? "" : tag.value().replace(TAG, "");
                if (!m.isAnnotationPresent(Test.class) || tag == null || !tag.value().startsWith(TAG)
                        || !findings.isEmpty() && !findings.contains(finding)) {
                    continue;
                }
                m.setAccessible(true);
                Attempt first = attempt(ctor, m, "controlled", 0);
                int[] same = new int[2];
                int[] caught = new int[2];
                int replays = first.caught() && first.runLine() != null ? times : 0;
                for (int i = 0; i < replays; i++) {
                    for (int other = 0; other < 2; other++) {
                        Attempt again = attempt(ctor, m, "runseed",
                                first.runLine().seed() + (long) other * (i + 1) * CONTROL_STEP);
                        caught[other] += again.caught() ? 1 : 0;
                        same[other] += again.caught() && again.run() == first.run() && again.round() == first.round() ? 1 : 0;
                    }
                }
                String row = String.join("\t", c.getSimpleName(), m.getName(), finding, Boolean.toString(first.caught()),
                        first.runLine() == null ? "" : Long.toString(first.runLine().seed()),
                        first.runLine() == null ? "" : Long.toString(first.runLine().escapes()),
                        first.round() < 0 ? "" : first.run() + ":" + first.round(), Integer.toString(replays),
                        Integer.toString(same[0]), Integer.toString(caught[0]), Integer.toString(same[1]),
                        Integer.toString(caught[1]), first.caught() ? first.thrown() : first.why());
                Files.writeString(out, row + "\n", StandardOpenOption.APPEND);
                System.out.println(row);
            }
        }
    }

    /** Passes per test method and mode, and the bodies each passing run needed. */
    private record Row(String cls, String method, String finding, Map<String, int[]> byMode,
                       Map<String, List<Long>> bodiesWhenCaught) { }

    private static void report(Path dir, Path page, Path sources, Path regressionRows, Path regressions)
            throws IOException {
        Map<String, Row> rows = new TreeMap<>();
        Map<String, Integer> runs = new LinkedHashMap<>();
        String machine = "";
        try (Stream<Path> files = Files.list(dir)) {
            for (Path f : files.sorted().toList()) {
                Matcher name = FILE.matcher(f.getFileName().toString());
                if (!name.matches() || !MODES.containsKey(name.group(1))) {
                    continue;
                }
                String mode = name.group(1);
                runs.merge(mode, 1, Integer::sum);
                for (String line : Files.readAllLines(f)) {
                    if (line.startsWith("# ")) {
                        machine = line.substring(line.indexOf(" jdk=") + 1);
                        continue;
                    }
                    String[] cell = line.split("\t", -1);
                    Row row = rows.computeIfAbsent(cell[0] + "#" + cell[1],
                            k -> new Row(cell[0], cell[1], cell[2], new LinkedHashMap<>(), new LinkedHashMap<>()));
                    int[] count = row.byMode().computeIfAbsent(mode, k -> new int[3]);
                    count[1]++;
                    if ("PASS".equals(cell[3])) {
                        count[0]++; // a defect's test asserts the defect, so it passes when it caught it
                        row.bodiesWhenCaught().computeIfAbsent(mode, k -> new ArrayList<>()).add(Long.parseLong(cell[5]));
                    } else if (NO_RUNNER.stream().anyMatch(cell[6]::contains)) {
                        count[2]++; // the library's history check refused to run without its runner
                    }
                }
            }
        }
        if (!runs.keySet().containsAll(MODES.keySet())) {
            throw new IllegalStateException("missing modes: have " + runs.keySet() + ", need " + MODES.keySet());
        }
        Map<String, String> kinds = new TreeMap<>();
        try (Stream<Path> files = Files.list(sources)) {
            for (Path f : files.filter(p -> p.getFileName().toString().contains("LibraryDefect")).toList()) {
                for (String line : Files.readAllLines(f)) {
                    Matcher m = CAUGHT_BY.matcher(line);
                    if (m.find()) {
                        kinds.put(m.group(1), m.group(2));
                    }
                }
            }
        }
        List<Row> defects = rows.values().stream().filter(r -> !"twin".equals(r.finding()))
                .sorted(Comparator.comparing(Row::finding)).toList();
        for (Row r : defects) {
            if ("SPEC".equals(kinds.get(r.finding()))) {
                int[] plain = r.byMode().get("plain");
                plain[2] = plain[1]; // a test written without the library has no ready-made check to fail
            }
        }
        List<Row> twins = rows.values().stream().filter(r -> "twin".equals(r.finding())).toList();

        StringBuilder md = new StringBuilder();
        md.append("# What @AsyncTest adds over a plain threaded test\n\n")
          .append("<!-- Generated by async-findings/usefulness-compare.sh (UsefulnessComparison in corpus-eval); do not edit by hand. -->\n\n")
          .append("Each corpus-eval test that pins an async-findings defect (#1936) runs its same body, with the same")
          .append(" thread and round counts and the same check, under five runners. A cell is how many runs of the")
          .append(" defect's test caught it; a run is one fresh JVM. Measured on ").append(machine).append(", ")
          .append(runs.get("pinned")).append(" runs per mode.\n\n")
          .append("| Mode | What runs the body |\n|---|---|\n")
          .append("| 1 thread | `@AsyncTest` with `threads = 1`, agent off: does the defect need concurrency at all |\n")
          .append("| Plain threads | a fixed pool, a start latch and a `CyclicBarrier` where the test meets its peers, written without the library (`LibraryDefectRuns.plain`, ")
          .append(plainLines(sources)).append(" lines); it reports no findings |\n")
          .append("| @AsyncTest defaults | what a new `@AsyncTest` gets (its default preset and virtual threads), agent off |\n")
          .append("| Defaults + agent | the same, with the agent at its default options |\n")
          .append("| As pinned | the test's own settings, agent with `fields=true,collections=true`, as corpus-eval runs it |\n\n")
          .append("No mode fails a run on a finding (`failOn = NONE`), so each test's own assertion decides: a body failure")
          .append(" or invariant it checks, a ready-made check's verdict, or a detector's finding it reads. Plain threads report no"
          + " findings, so a detector's row reads 0, and a test written without the library has no ready-made check, so a"
          + " " + "`SPEC`" + " row reads " + "`no check`" + " (" + "`OperationHistory`" + " refuses a history recorded outside a library round,"
          + " which is also why some twins read it). With one thread, a twin can"
          + " fail only because its body needs its peers (a count of every worker's work, or two roles that meet), not"
          + " as a false alarm.\n\n");

        md.append("## Summary\n\n| Mode | Caught in every run | In some runs | Never | Twin runs that failed |\n|---|---|---|---|---|\n");
        for (Map.Entry<String, String> mode : MODES.entrySet()) {
            int every = 0;
            int some = 0;
            int never = 0;
            for (Row r : defects) {
                int[] c = r.byMode().get(mode.getKey());
                if (c[2] > 0) {
                    never++;
                } else if (c[0] == c[1]) {
                    every++;
                } else if (c[0] > 0) {
                    some++;
                } else {
                    never++;
                }
            }
            int twinFails = twins.stream().map(r -> r.byMode().get(mode.getKey())).mapToInt(c -> c[1] - c[0] - c[2]).sum();
            int twinRuns = twins.stream().map(r -> r.byMode().get(mode.getKey())).mapToInt(c -> c[1] - c[2]).sum();
            md.append("| ").append(mode.getValue()).append(" | ").append(every).append(" | ").append(some)
              .append(" | ").append(never).append(" | ").append(twinFails).append(" of ").append(twinRuns).append(" |\n");
        }

        md.append("\n## Every finding\n\n| Finding | Test | Caught by |");
        MODES.values().forEach(v -> md.append(' ').append(v).append(" |"));
        md.append("\n|---|---|---|");
        MODES.values().forEach(v -> md.append("---|"));
        md.append('\n');
        for (Row r : defects) {
            md.append("| #").append(r.finding()).append(" | ").append(r.cls()).append('.').append(r.method())
              .append(" | ").append(kinds.getOrDefault(r.finding(), "?")).append(" |");
            for (String mode : MODES.keySet()) {
                md.append(' ').append(cell(r.byMode().get(mode))).append(" |");
            }
            md.append('\n');
        }

        md.append("\n## Where the library adds nothing\n\nFindings that plain threads caught in at least as many runs as the pinned test."
                + " The bodies each needed to catch it say whether the library still caught it sooner:\n\n");
        List<Row> nothing = defects.stream()
                .filter(r -> r.byMode().get("plain")[0] >= r.byMode().get("pinned")[0]).toList();
        if (nothing.isEmpty()) {
            md.append("None.\n");
        }
        for (Row r : nothing) {
            md.append("- #").append(r.finding()).append(" (").append(r.cls()).append('.').append(r.method()).append("): plain ")
              .append(r.byMode().get("plain")[0]).append(", pinned ").append(r.byMode().get("pinned")[0])
              .append("; bodies to the catch, median: plain ").append(medianOrDash(r, "plain"))
              .append(", pinned ").append(medianOrDash(r, "pinned")).append('\n');
        }

        md.append("\n## Bodies until the catch\n\nHow many bodies had started when the defect's test caught it: those")
          .append(" started by the time the first one threw, or every body of the run when the test's check came after")
          .append(" it, and every attempt's for a test that retries its run. A cell is the median over the runs that")
          .append(" caught it (the table above gives how many), so a mode that caught it rarely reads sooner than it is;")
          .append(" a dash is a mode that never did. Counting adds one shared atomic increment per body, which the agent")
          .append(" sees in the two agent modes.\n\n| Finding |");
        MODES.values().forEach(v -> md.append(' ').append(v).append(" |"));
        md.append("\n|---|");
        MODES.values().forEach(v -> md.append("---|"));
        md.append('\n');
        for (Row r : defects) {
            md.append("| #").append(r.finding()).append(" |");
            for (String mode : MODES.keySet()) {
                md.append(' ').append(r.byMode().get(mode)[2] > 0 ? "-" : medianOrDash(r, mode)).append(" |");
            }
            md.append('\n');
        }

        long runner = plainLines(sources);
        md.append("\n## Test code per finding\n\nLines of each defect's test method and of its whole test class, not")
          .append(" counting blank lines, comments, the package line and imports. A method often calls helpers in its class, so the")
          .append(" class is the fuller size; a class holds several defects and their twins, so its lines are shared. A plain test would need the same body and check plus the ")
          .append(runner).append("-line runner above, and a barrier for a body that meets its peers (`LibraryDefectRuns.meet`).")
          .append(" Where a ready-made check catches the defect it would also need its own check in place of that one, and")
          .append(" where a detector does it would need a check its author has not written (a count, say, where the body")
          .append(" returns one); neither is measured here.\n\n| Finding | Test method | Test class | What a plain test adds |\n|---|---|---|---|\n");
        for (Row r : defects) {
            Path source = sources.resolve(r.cls() + ".java");
            String adds = adds(r, kinds.getOrDefault(r.finding(), "?"));
            md.append("| #").append(r.finding()).append(" | ").append(methodLines(source, r.method())).append(" | ")
              .append(classLines(source)).append(" | ").append(adds).append(" |\n");
        }

        md.append("\n## Twins\n\nThe same bodies made correct; a cell is how many runs passed. A twin that asserts a detector stays"
          + " silent can fail only in a mode that reports that detector's findings, so under plain threads, and with the agent"
          + " off for a detector the agent feeds, it passes by construction.\n\n| Test |");
        MODES.values().forEach(v -> md.append(' ').append(v).append(" |"));
        md.append("\n|---|");
        MODES.values().forEach(v -> md.append("---|"));
        md.append('\n');
        for (Row r : twins) {
            md.append("| ").append(r.cls()).append('.').append(r.method()).append(" |");
            for (String mode : MODES.keySet()) {
                md.append(' ').append(cell(r.byMode().get(mode))).append(" |");
            }
            md.append('\n');
        }
        if (regressionRows != null) {
            md.append('\n').append(RegressionUsefulness.section(regressionRows, regressions));
        }
        Path replayRows = dir.resolve("replay.tsv");
        if (Files.exists(replayRows)) {
            md.append('\n').append(replaySection(replayRows, kinds));
        }
        md.append("\n## Not measured here\n\n");
        if (!Files.exists(replayRows)) {
            md.append("- Whether the seed a failing run prints replays its catch: the replay step did not run (#1943).\n");
        }
        if (regressionRows == null) {
            md.append("- The 48 isolated regression builds under `async-findings/regressions/`, about 69 findings: #2083.\n");
        }
        md
          .append("- The lines a plain test would need to replace a ready-made check: neither written nor counted.\n")
          .append("- The recorded miss (#1884, DataSketches): no runner catches it, which is what its test pins.\n");
        Files.writeString(page, md.toString(), StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
    }

    /**
     * The replay section (#1943): for each defect, whether a controlled schedule caught it, the seed
     * its failing round printed, and how many replays on that seed caught it, in their first round
     * and in any, beside how many runs on other seeds did.
     */
    static String replaySection(Path rows, Map<String, String> kinds) throws IOException {
        List<String[]> cells = new ArrayList<>();
        String machine = "";
        for (String line : Files.readAllLines(rows)) {
            if (line.startsWith("# ")) {
                machine = line.substring(line.indexOf(" date=") + 1);
            } else if (!line.isBlank()) {
                cells.add(line.split("\t", -1));
            }
        }
        cells.sort(Comparator.comparing((String[] cell) -> cell[2]));
        int round = 0;
        int later = 0;
        int unclear = 0;
        int not = 0;
        int byReport = 0;
        int afterRun = 0;
        int missed = 0;
        int replays = 0;
        StringBuilder table = new StringBuilder();
        for (String[] cell : cells) {
            boolean caught = "CAUGHT".equals(cell[3]);
            boolean seed = !cell[4].isEmpty();
            int runs = Integer.parseInt(cell[7]);
            replays = Math.max(replays, runs);
            if (!caught) {
                missed++;
            } else if (!seed && "DETECTOR".equals(kinds.get(cell[2]))) {
                byReport++;
            } else if (!seed) {
                afterRun++;
            } else {
                switch (replayVerdict(runs, Integer.parseInt(cell[8]), Integer.parseInt(cell[9]),
                        Integer.parseInt(cell[10]), Integer.parseInt(cell[11]))) {
                    case 2 -> round++;
                    case 1 -> later++;
                    case 3 -> unclear++;
                    default -> not++;
                }
            }
            String at = cell[6].isEmpty() ? "-" : "run " + (Integer.parseInt(cell[6].split(":")[0]) + 1)
                    + ", round " + (Long.parseLong(cell[6].split(":")[1]) + 1);
            table.append("| #").append(cell[2]).append(" | ").append(cell[0]).append('.').append(cell[1]).append(" | ")
                 .append(kinds.getOrDefault(cell[2], "?")).append(" | ")
                 .append(caught ? "yes" : "TIMEOUT".equals(cell[3]) ? "timed out" : "no").append(" | ")
                 .append(seed ? "yes" : "none").append(" | ").append(seed ? cell[5] : "-").append(" | ")
                 .append(seed ? at : "-");
            for (int i = 8; i <= 11; i++) {
                table.append(" | ").append(seed ? cell[i] + "/" + runs : "-");
            }
            table.append(" |\n");
        }
        return "## Does the printed seed replay the failing round\n\n"
            + "A failing run prints the failing round's seed, and under `controlledSchedule = true` says pasting it into"
            + " `replaySeed` replays the interleaving (#1943). Each defect's test ran once more with its pinned settings and"
            + " agent plus `controlledSchedule = true`. When a round failed, the test ran " + replays + " more times with every"
            + " round on the printed seed, as a user pasting the line would, and " + replays + " times with every round on"
            + " another seed; each run counts when the test catches the defect, in its first round (a body throws there)"
            + " or in any. Every round of a replay runs the printed seed's schedule, so a seed that replays its round"
            + " fails at once; a failure that needs state earlier rounds left can only come back in a later round. A seed"
            + " replays its failing round when every replay catches the defect in round 1 and at most half the other"
            + " seeds do, and replays the catch when every replay catches it in some round and at most half the other"
            + " seeds do; when most other seeds catch it in some round as well, the runs cannot tell. Bodies that choose"
            + " at random draw from `LibraryDefectRuns.random()`, which the round's seed decides, as a test that wants its"
            + " seed to replay must. A defect caught by a detector's report, with no"
            + " round failing, prints no round's seed, and neither does a check the test makes after the run returns (a"
            + " ready-made check's verdict, or its own assertion on what the bodies left; #2106). Such a run prints"
            + " the seed of the whole run, for `runSeed`, since 1.17.0; replaying that is measured separately, with"
            + " `RUN_SEED=1 async-findings/replay-compare.sh` (#2216). An escape is a time a"
            + " worker stopped outside a scheduling point (blocked, slept or waited) and left the schedule, or work"
            + " started on a thread the schedule does not control; the printed line says so when its round had any. One run, " + machine + ".\n\n"
            + "Of " + cells.size() + " defects, the controlled run missed " + missed + ", caught " + byReport
            + " through a detector's report and " + afterRun + " through a check after the run, neither with a round's"
            + " seed printed. Of the " + (round + later + unclear + not) + " that printed one, " + round + " replay their failing"
            + " round, " + later + " replay the catch in a later round, " + unclear + " cannot tell, since most other seeds"
            + " catch it too, and " + not + " do not replay every time.\n\n"
            + "| Finding | Test | Caught by | Controlled run caught it | Seed printed | Escapes in that round | Failing round"
            + " | Replays caught in round 1 | Other seeds caught in round 1 | Replays caught | Other seeds caught |\n"
            + "|---|---|---|---|---|---|---|---|---|---|---|\n" + table;
    }

    /**
     * {@return 2 when a seed replays its failing round, 1 when it replays the catch in a later round,
     * 3 when the runs cannot tell because most other seeds catch it in some round too, 0 when the
     * seed does not replay every time}: every replay catches it (in round 1, or at all) and at most
     * half the runs on other seeds do, so one run more or less on either side cannot turn chance
     * into a replay.
     */
    static int replayVerdict(int runs, int replayedFirst, int controlFirst, int replayedAny, int controlAny) {
        if (replayedFirst == runs && controlFirst * 2 <= runs) {
            return 2;
        }
        if (replayedAny == runs && controlAny * 2 <= runs) {
            return 1;
        }
        return controlAny * 2 > runs ? 3 : 0;
    }

    /** The median bodies of a mode's catching runs, or a dash when it caught none. */
    private static String medianOrDash(Row r, String mode) {
        List<Long> caught = r.bodiesWhenCaught().getOrDefault(mode, List.of());
        return caught.isEmpty() ? "-" : Long.toString(median(caught));
    }

    /** The median of the values, the lower middle one for an even count. */
    private static long median(List<Long> values) {
        List<Long> sorted = values.stream().sorted().toList();
        return sorted.get((sorted.size() - 1) / 2);
    }

    /** A table cell: passes of runs, or "no check" when the library's check could not run without its runner. */
    private static String cell(int[] c) {
        return c[2] > 0 ? "no check" : c[0] + "/" + c[1];
    }

    /** What a plain test would add to catch {@code r}'s defect, from how it is caught and what each mode caught. */
    static String adds(Row r, String kind) {
        int[] single = r.byMode().get("single");
        int[] plain = r.byMode().get("plain");
        if (single[0] == single[1]) {
            return "nothing: one thread caught it in every run";
        }
        return switch (kind) {
            case "SPEC" -> "the runner, and its own check in place of the ready-made one";
            case "DETECTOR" -> "the runner, and a check of its own; it cannot read the finding";
            default -> plain[0] == 0 ? "the runner, which caught it in no run" : "the runner";
        };
    }

    /** Whether a line counts as code: not blank and not a comment line. */
    private static boolean code(String line) {
        String t = line.strip();
        return !t.isEmpty() && !t.startsWith("//") && !t.startsWith("/*") && !t.startsWith("*");
    }

    /** {@return the code lines of {@code method} in {@code source}, from its signature to its closing brace} */
    static long methodLines(Path source, String method) throws IOException {
        List<String> lines = Files.readAllLines(source);
        Pattern signature = Pattern.compile("^\\s+(?:public |protected |private )?(?:static )?void " + Pattern.quote(method) + "\\(");
        for (int i = 0; i < lines.size(); i++) {
            if (!signature.matcher(lines.get(i)).find()) {
                continue;
            }
            int depth = 0;
            boolean opened = false;
            long count = 0;
            for (int j = i; j < lines.size(); j++) {
                String l = lines.get(j);
                if (code(l)) {
                    count++;
                }
                for (char c : l.toCharArray()) {
                    if (c == '{') {
                        depth++;
                        opened = true;
                    } else if (c == '}') {
                        depth--;
                    }
                }
                if (opened && depth == 0) {
                    return count;
                }
            }
        }
        throw new IllegalStateException("no method " + method + " in " + source);
    }

    /** {@return the code lines of {@code source}, without the package line and imports} */
    static long classLines(Path source) throws IOException {
        return Files.readAllLines(source).stream().filter(UsefulnessComparison::code)
                .filter(l -> !l.startsWith("package ") && !l.startsWith("import ")).count();
    }

    private static long plainLines(Path sources) throws IOException {
        List<String> lines = Files.readAllLines(sources.resolve("LibraryDefectRuns.java"));
        int from = -1;
        int to = -1;
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).contains("plain-runner-start")) {
                from = i;
            } else if (lines.get(i).contains("plain-runner-end")) {
                to = i;
            }
        }
        return lines.subList(from + 1, to).stream().filter(UsefulnessComparison::code).count();
    }
}
