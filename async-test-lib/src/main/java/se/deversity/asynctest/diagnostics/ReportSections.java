package se.deversity.asynctest.diagnostics;

import se.deversity.asynctest.report.Violation;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Text that several detector reports render the same way. */
final class ReportSections {

    private ReportSections() {
    }

    /**
     * Names a thread for a report: its name and id, or {@code #id} alone when it has no name,
     * which is every virtual thread created without one. Named by name only, those threads all
     * printed as "" and collapsed into one entry (#766, #790); the id also keeps two threads that
     * share a name apart.
     *
     * @param thread the thread to name
     * @return the label the report prints for it
     */
    static String threadLabel(Thread thread) {
        String name = thread.getName();
        return name.isEmpty() ? "#" + thread.threadId() : name + " (id=" + thread.threadId() + ")";
    }

    /**
     * Renders a detector report the way most of them print: {@code "<TITLE> - clean"} when there are
     * no findings, otherwise {@code "<TITLE> DETECTED:"}, one {@code "  - "} line per finding and a
     * closing {@code "  Fix: "} line.
     *
     * @param title    the report's heading, such as {@code "NIO SELECTOR CONCURRENCY"}
     * @param findings the findings' text lines
     * @param fix      what to do about them
     * @return the report text
     */
    static String findingsText(String title, List<String> findings, String fix) {
        if (findings.isEmpty()) {
            return title + " - clean";
        }
        StringBuilder sb = new StringBuilder(title).append(" DETECTED:\n");
        for (String finding : findings) {
            sb.append("  - ").append(finding).append('\n');
        }
        sb.append("  Fix: ").append(fix).append('\n');
        return sb.toString();
    }

    /**
     * Adds one finding to a report's two lists: its text line and its structured form.
     *
     * @param lines      the report's text lines
     * @param structured the report's structured findings
     * @param detector   the name the structured finding carries
     * @param severity   its severity
     * @param message    its text, the same in both lists
     * @param attributes its attributes, copied
     */
    static void addFinding(List<String> lines, List<Violation> structured, String detector,
            IssueSeverity severity, String message, Map<String, Object> attributes) {
        lines.add(message);
        structured.add(new Violation(detector, severity, message, List.of(), Map.copyOf(attributes), Instant.now()));
    }

    /**
     * Appends a titled bullet list, preceded by a blank line; appends nothing when {@code items}
     * is empty.
     */
    static void appendSection(StringBuilder sb, String title, List<String> items) {
        if (items.isEmpty()) return;
        sb.append("\n  ").append(title).append(":\n");
        for (String item : items) {
            sb.append("    - ").append(item).append("\n");
        }
    }
}
