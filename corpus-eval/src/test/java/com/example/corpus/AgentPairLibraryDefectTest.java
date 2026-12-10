package com.example.corpus;

// caught-by #1885: DETECTOR AtomicityValidator
// caught-by #1886: DETECTOR SharedCharsetCoderDetector

import org.apache.mina.filter.codec.ProtocolCodecSession;
import org.apache.mina.filter.codec.ProtocolEncoderOutput;
import org.apache.mina.filter.codec.textline.TextLineEncoder;
import org.jgroups.JChannel;
import org.jgroups.ObjectMessage;
import org.jgroups.protocols.SHARED_LOOPBACK;
import org.jgroups.protocols.SHARED_LOOPBACK_PING;
import org.jgroups.protocols.UNICAST3;
import org.jgroups.protocols.pbcast.GMS;
import org.jgroups.protocols.pbcast.NAKACK2;
import org.jgroups.protocols.pbcast.STABLE;
import org.jgroups.stack.Protocol;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncFindings;
import se.deversity.asynctest.report.Violation;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * The two async-findings defects pinned only as agent pairs in {@link Corpus} (#1885, #1886), as
 * defect tests, so the usefulness comparison (#1936, #2083) runs them under every mode it compares.
 *
 * <p>Both are caught only by a detector the agent feeds from the library's own bytecode: JGroups'
 * {@code NAKACK2} counts each send with {@code num_messages_sent++} on a plain {@code int}, and
 * MINA's {@code TextLineEncoder} keeps one {@code CharsetEncoder} per session, which every thread
 * writing to that session shares. The bodies are the agent-pair lane's
 * ({@code CorpusAgentPairLaneTest}), with the same thread and round counts; the lane stays the
 * evidence that the finding comes from the library's class files. Each defect has a twin that
 * orders or separates the same calls and must stay silent.
 */
class AgentPairLibraryDefectTest {

    private static final int THREADS = 6;
    private static final int ROUNDS = 40;
    private static final String NAKACK2_COUNTER = "NAKACK2.num_messages_sent";
    private static final String CODER_DETECTOR = "SharedCharsetCoder";

    /** Opened by {@link #channel()}, on the thread that starts a run, and closed in {@link #closeTheChannel}. */
    private static volatile JChannel channel;
    private static final Object ONE_SENDER = new Object();

    private static final TextLineEncoder LINE_ENCODER = new TextLineEncoder(StandardCharsets.UTF_8);
    private static final ProtocolCodecSession SHARED_SESSION = new ProtocolCodecSession();
    /** Keeps nothing: the session's own output queue is test scaffolding, not the subject. */
    private static final ProtocolEncoderOutput DISCARD = encoded -> { };

    /**
     * {@return the connected channel, opened on first use}
     *
     * <p>Opened here rather than in {@code @BeforeAll}, because the usefulness comparison invokes the
     * test methods without JUnit's lifecycle; and by the test method, on the thread that starts the
     * run, never inside the body, so that the channel's own startup threads are no worker's and no
     * finding's (as in {@code CorpusAgentPairLaneTest}).
     */
    private static synchronized JChannel channel() throws Exception {
        if (channel == null) {
            JChannel opened = new JChannel(new Protocol[] {new SHARED_LOOPBACK(), new SHARED_LOOPBACK_PING(),
                    new NAKACK2(), new UNICAST3(), new STABLE(), new GMS()});
            opened.connect("usefulness");
            channel = opened;
        }
        return channel;
    }

    @AfterAll
    static synchronized void closeTheChannel() {
        if (channel != null) {
            channel.close();
            channel = null;
        }
    }

    @Test
    @Tag("async-finding-1885")
    void jgroupsSendersRaceOnNakack2sPlainCounter() throws Throwable {
        channel();
        AsyncFindings findings = LibraryDefectRuns.run(LibraryDefectRuns.config(THREADS, ROUNDS).build(),
                AgentPairLibraryDefectTest::send);
        assertFalse(atomicityFindingsNaming(findings, NAKACK2_COUNTER).isEmpty(),
                "every thread sends through the one channel, so NAKACK2's num_messages_sent++ races: "
                        + findings.violations());
    }

    @Test
    void jgroupsOneSenderAtATimeIsSilent() throws Throwable {
        channel();
        AsyncFindings findings = LibraryDefectRuns.run(LibraryDefectRuns.config(THREADS, ROUNDS).build(), () -> {
            synchronized (ONE_SENDER) {
                send();
            }
        });
        assertEquals(List.of(), atomicityFindingsNaming(findings, NAKACK2_COUNTER),
                "one sender at a time orders the counter's reads and writes");
    }

    @Test
    @Tag("async-finding-1886")
    void minaWritersShareTheSessionsCharsetEncoder() throws Throwable {
        AsyncFindings findings = LibraryDefectRuns.run(LibraryDefectRuns.config(THREADS, ROUNDS).build(),
                () -> swallowingTheRace(() -> encodeLine(SHARED_SESSION)));
        assertFalse(findings.violationsFrom(CODER_DETECTOR).isEmpty(),
                "every thread writes to the one session, so they share its CharsetEncoder: " + findings.violations());
    }

    @Test
    void minaOneSessionPerCallIsSilent() throws Throwable {
        // Nothing swallowed: a session per call has no race to throw, so a throw here is a broken setup.
        AsyncFindings findings = LibraryDefectRuns.run(LibraryDefectRuns.config(THREADS, ROUNDS).build(),
                () -> encodeLine(new ProtocolCodecSession()));
        assertEquals(List.of(), findings.violationsFrom(CODER_DETECTOR),
                "a session per call gives each CharsetEncoder one thread");
    }

    /** The AtomicityValidator findings that name {@code field}; the agent routes field events to it alone. */
    private static List<Violation> atomicityFindingsNaming(AsyncFindings findings, String field) {
        return LibraryDefectRuns.findingsNaming(findings, field).stream()
                .filter(v -> v.detector().equals("AtomicityValidator")).toList();
    }

    private static void send() {
        try {
            channel.send(new ObjectMessage(null, "usefulness"));
        } catch (Exception e) {
            throw new AssertionError("a connected channel accepts a multicast", e);
        }
    }

    private static void encodeLine(ProtocolCodecSession session) {
        try {
            LINE_ENCODER.encode(session, "usefulness-line", DISCARD);
        } catch (RuntimeException race) {
            throw race;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** The shared encoder fails the race by throwing; the finding, not the throw, is what is pinned. */
    private static void swallowingTheRace(Runnable body) {
        try {
            body.run();
        } catch (RuntimeException expected) {
            // The bug, behaving like the bug.
        }
    }
}
