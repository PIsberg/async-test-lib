package se.deversity.asynctest.runner;

import se.deversity.asynctest.diagnostics.SiteCapture;
import se.deversity.asynctest.report.Baseline;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Shows report lines that differ only in numbers once, with a count (#1722).
 *
 * <p>One race can give a line per round or per object, which buries the other findings. This is for
 * the console alone: listeners, baselines and report files get the report as the detector wrote it.
 */
final class RepeatedLines {

    /** A place in the code, whose line number tells two findings apart. */
    private static final Pattern PLACE = Pattern.compile("\\([^()\\s]+:[0-9]+\\)");

    /** A finding numbered the way {@code UnboundedQueueDetector} numbers them, {@code [1] ...} (#1794). */
    private static final Pattern NUMBERED = Pattern.compile("\\[[0-9]+] .*");

    /**
     * A list of two or more names that carry a number and are the same once numbers are gone, such
     * as {@code Thread-#, Thread-#, Thread-#}: one part, however many threads it names (#1794). A
     * name with no number is kept as it is, so {@code (thenApply, thenApply)} and a three-stage
     * chain stay apart. The list may end a sentence.
     */
    private static final Pattern SAME_PARTS = Pattern.compile(
            "(?<![^\\s(\\[])([^\\s,()\\[\\]]*#[^\\s,()\\[\\]]*)(?:, \\1)+(?=$|[\\s,)\\];]|[.:](?:\\s|$))");

    /** One line and the more indented lines below it. */
    private record Block(String line, int indent, List<Block> below) {

        boolean isItem() {
            String text = line.strip();
            return text.startsWith("- ") || text.startsWith("* ") || NUMBERED.matcher(text).matches();
        }

        /** {@return what two blocks have in common when they differ only in numbers} */
        String shape() {
            StringBuilder sb = new StringBuilder(shapeOf(line));
            below.forEach(block -> sb.append('\n').append(block.shape()));
            return sb.toString();
        }
    }

    private RepeatedLines() {
    }

    /** {@return {@code report} with every item that differs only in numbers from an earlier one counted below it} */
    static String collapse(String report) {
        List<Block> top = new ArrayList<>();
        Deque<Block> open = new ArrayDeque<>();
        for (String line : report.split("\n", -1)) {
            int indent = line.isBlank() ? 0 : line.length() - line.stripLeading().length();
            Block block = new Block(line, indent, new ArrayList<>());
            while (!open.isEmpty() && open.element().indent >= indent) {
                open.pop();
            }
            (open.isEmpty() ? top : open.element().below).add(block);
            open.push(block);
        }
        List<String> out = new ArrayList<>();
        print(top, out);
        return String.join("\n", out);
    }

    private static void print(List<Block> blocks, List<String> out) {
        int i = 0;
        while (i < blocks.size()) {
            if (!blocks.get(i).isItem()) {
                out.add(blocks.get(i).line);
                print(blocks.get(i).below, out);
                i++;
                continue;
            }
            // A run of items; a line of another kind starts a new section.
            Map<String, List<Block>> alike = new LinkedHashMap<>();
            for (; i < blocks.size() && blocks.get(i).isItem(); i++) {
                alike.computeIfAbsent(blocks.get(i).shape(), shape -> new ArrayList<>()).add(blocks.get(i));
            }
            for (List<Block> same : alike.values()) {
                Block first = same.get(0);
                out.add(first.line);
                print(first.below, out);
                if (same.size() > 1) {
                    out.add(" ".repeat(first.indent + 2) + more(same.size() - 1));
                }
            }
        }
    }

    /** {@return the lines in groups that differ only in numbers}, in the order each group first appears */
    static Collection<List<String>> alike(List<String> lines) {
        Map<String, List<String>> alike = new LinkedHashMap<>();
        lines.forEach(line -> alike.computeIfAbsent(shapeOf(line), shape -> new ArrayList<>()).add(line));
        return alike.values();
    }

    /** {@return what is printed instead of {@code count} repeated lines} */
    static String more(int count) {
        return "... and " + count + " more like it, different only in numbers";
    }

    /** {@return the text as two lines that differ only in numbers share it}, places in the code kept */
    static String shapeOf(String text) {
        if (text.stripLeading().startsWith(SiteCapture.REPORT_LINE)) {
            return text;
        }
        StringBuilder sb = new StringBuilder(
                SAME_PARTS.matcher(Baseline.nameKeepingFingerprint(text)).replaceAll("$1, ..."));
        Matcher places = PLACE.matcher(text);
        while (places.find()) {
            sb.append(' ').append(places.group());
        }
        return sb.toString();
    }
}
