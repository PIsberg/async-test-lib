package se.deversity.asynctest.diagnostics;

import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Where an object in a finding was used: at most two uses that can race, by two threads with one
 * of them writing (#1721, #1727).
 *
 * <p>Reading a stack allocates over 1,100 bytes, so a detector calls {@link #note} only once it has
 * a finding about the object, and nothing is read once both uses are kept.
 */
final class AccessSites {

    /** One kept use: its place in the code if known, the thread, and what it did. */
    private record Access(SiteCapture.@Nullable Site site, long threadId, boolean write, String what) { }

    /** The kept uses; replaced as a whole, so a reader never sees half a pair. */
    private final AtomicReference<@Nullable List<Access>> kept = new AtomicReference<>();

    private List<Access> uses() {
        List<Access> now = kept.get();
        return now == null ? List.of() : now;
    }

    /**
     * Keeps where the calling thread used the object, unless both uses are known.
     *
     * @param write whether the use changes the object
     * @param what  the word the report puts before the place, such as {@code "write"}
     */
    void note(boolean write, String what) {
        List<Access> now = kept.get();
        if (now != null && now.size() > 1) {
            return;
        }
        long thread = Thread.currentThread().threadId();
        if (now == null) {
            kept.compareAndSet(null, List.of(access(thread, write, what)));
        } else {
            Access first = now.get(0);
            if (first.threadId != thread && (first.write || write)) {
                kept.compareAndSet(now, List.of(first, access(thread, write, what)));
            }
        }
    }

    private static Access access(long thread, boolean write, String what) {
        return new Access(SiteCapture.capture().orElse(null), thread, write, what);
    }

    /** {@return the kept places, for the finding's violation} */
    List<SiteCapture.Site> sites() {
        List<SiteCapture.Site> out = new ArrayList<>();
        for (Access access : uses()) {
            if (access.site != null) {
                out.add(access.site);
            }
        }
        return out;
    }

    /**
     * Prints a finding, and below it the line naming the kept places when one is known.
     *
     * @param sb      the report being built
     * @param indent  what the finding's own line starts with
     * @param finding what went wrong, as one line of text
     */
    void print(StringBuilder sb, String indent, String finding) {
        sb.append(indent).append("- ").append(finding).append('\n');
        String before = indent + "  " + SiteCapture.REPORT_LINE;
        boolean any = false;
        for (Access access : uses()) {
            if (access.site != null) {
                sb.append(any ? "; " : before).append(access.what).append(' ').append(access.site.render());
                any = true;
            }
        }
        if (any) {
            sb.append('\n');
        }
    }
}
