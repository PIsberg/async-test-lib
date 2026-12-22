package se.deversity.asynctest.diagnostics;

import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * Turns the call sites the agent wove as string constants into places a report can name (#1828).
 *
 * <p>A finding decided only at the end of a run, a lock still held or a dropped future whose task
 * failed, cannot read a stack when it learns there is one, and reading one at every lock or submit
 * would cost over 1,100 bytes each time. The weaver knows the place while it weaves, so it hands the
 * hook a constant, {@code com.example.Orders#place(Orders.java:42)}, and a detector keeps the reference.
 */
final class CallSites {

    /** The most places one finding names. */
    private static final int MAX_NAMED = 4;

    private CallSites() { }

    /** {@return the places {@code woven} names, distinct, in a fixed order and at most four} */
    static List<SiteCapture.Site> of(Collection<String> woven) {
        List<SiteCapture.Site> sites = new ArrayList<>();
        for (String each : new TreeSet<>(woven)) {
            SiteCapture.Site site = parse(each);
            if (site != null && sites.size() < MAX_NAMED) {
                sites.add(site);
            }
        }
        return List.copyOf(sites);
    }

    /** {@return the place {@code woven} names, or none for a call the agent gave no place} */
    static List<SiteCapture.Site> of(@Nullable String woven) {
        return woven == null ? List.of() : of(Set.of(woven));
    }

    /** {@return the place in the weaver's form, or {@code null} for text in any other} */
    static SiteCapture.@Nullable Site parse(String woven) {
        int method = woven.indexOf('#');
        int file = woven.lastIndexOf('(');
        int line = woven.lastIndexOf(':');
        if (method <= 0 || file < method || line < file || !woven.endsWith(")")) {
            return null;
        }
        try {
            return new SiteCapture.Site(woven.substring(0, method), woven.substring(method + 1, file),
                    woven.substring(file + 1, line),
                    Integer.parseInt(woven.substring(line + 1, woven.length() - 1)));
        } catch (NumberFormatException notALine) {
            return null;
        }
    }

    /**
     * Prints a finding, and below it the line naming its places when there are any, in the form
     * {@link AccessSites#print} uses.
     *
     * @param sb      the report being built
     * @param indent  what the finding's own line starts with
     * @param finding what went wrong, as one line of text
     * @param what    what happened at the places, such as {@code "held since"}
     * @param sites   the places, or {@code null} for none
     */
    static void print(StringBuilder sb, String indent, String finding, String what,
                      @Nullable List<SiteCapture.Site> sites) {
        sb.append(indent).append("- ").append(finding).append('\n');
        if (sites == null || sites.isEmpty()) {
            return;
        }
        sb.append(indent).append("  ").append(SiteCapture.REPORT_LINE).append(what);
        String separator = " ";
        for (SiteCapture.Site site : sites) {
            sb.append(separator).append(site.render());
            separator = "; ";
        }
        sb.append('\n');
    }
}
