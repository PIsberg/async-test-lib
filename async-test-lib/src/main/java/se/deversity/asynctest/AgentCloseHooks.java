package se.deversity.asynctest;

import java.io.IOException;
import java.io.InputStream;
import java.util.Enumeration;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import org.apiguardian.api.API;
import org.apiguardian.api.API.Status;
import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.diagnostics.ConcurrentCloseRaceDetector;

/**
 * The agent feed of {@code CONCURRENT_CLOSE_RACE} (#2180): a woven call to a {@code ZipFile}'s or
 * {@code JarFile}'s operations or {@code close()} lands here, and is made inside a bracket the
 * detector judges.
 *
 * <p>A woven call site cannot tell a close that won its resource's gate from one that returned at
 * it, so it cannot feed a resource of the user's own: the gated twin would fire as the plain
 * {@code boolean closed} does. A JDK {@code ZipFile}'s close is idempotent by the {@code Closeable}
 * contract and needs no gate from its caller, so every close call is recorded as idempotent
 * ({@link ConcurrentCloseRaceDetector#recordIdempotentCloseStart}) and judged against the
 * operations only: an operation that another thread's close overlaps or precedes. The operation is
 * made, and the bracket ended, in a {@code finally}, so one that throws, as one on a closed zip
 * does, still ends.
 *
 * <p>Outside a run each hook costs one context lookup and makes the call.
 *
 * @since 1.16.0
 */
@API(status = Status.INTERNAL, since = "1.16.0")
public final class AgentCloseHooks {

    private AgentCloseHooks() {
    }

    /**
     * {@code zip.getEntry(name)}, bracketed.
     *
     * @param zip  the receiver
     * @param name the entry's name
     * @return what the call returned
     */
    public static @Nullable ZipEntry zipGetEntry(ZipFile zip, String name) {
        ConcurrentCloseRaceDetector detector = AsyncTestContext.currentConcurrentCloseRaceDetector();
        if (detector == null) {
            return zip.getEntry(name);
        }
        detector.recordOperationStart(zip, "getEntry");
        try {
            return zip.getEntry(name);
        } finally {
            detector.recordOperationEnd(zip);
        }
    }

    /**
     * {@code zip.getInputStream(entry)}, bracketed.
     *
     * @param zip   the receiver
     * @param entry the entry to open, one this zip handed out
     * @return what the call returned
     * @throws IOException as the call does
     */
    public static InputStream zipGetInputStream(ZipFile zip, ZipEntry entry) throws IOException {
        ConcurrentCloseRaceDetector detector = AsyncTestContext.currentConcurrentCloseRaceDetector();
        if (detector == null) {
            return zip.getInputStream(entry);
        }
        detector.recordOperationStart(zip, "getInputStream");
        try {
            return zip.getInputStream(entry);
        } finally {
            detector.recordOperationEnd(zip);
        }
    }

    /**
     * {@code zip.entries()}, bracketed.
     *
     * @param zip the receiver
     * @return what the call returned
     */
    public static Enumeration<? extends ZipEntry> zipEntries(ZipFile zip) {
        ConcurrentCloseRaceDetector detector = AsyncTestContext.currentConcurrentCloseRaceDetector();
        if (detector == null) {
            return zip.entries();
        }
        detector.recordOperationStart(zip, "entries");
        try {
            return zip.entries();
        } finally {
            detector.recordOperationEnd(zip);
        }
    }

    /**
     * {@code zip.stream()}, bracketed.
     *
     * @param zip the receiver
     * @return what the call returned
     */
    public static Stream<? extends ZipEntry> zipStream(ZipFile zip) {
        ConcurrentCloseRaceDetector detector = AsyncTestContext.currentConcurrentCloseRaceDetector();
        if (detector == null) {
            return zip.stream();
        }
        detector.recordOperationStart(zip, "stream");
        try {
            return zip.stream();
        } finally {
            detector.recordOperationEnd(zip);
        }
    }

    /**
     * {@code zip.size()}, bracketed.
     *
     * @param zip the receiver
     * @return what the call returned
     */
    public static int zipSize(ZipFile zip) {
        ConcurrentCloseRaceDetector detector = AsyncTestContext.currentConcurrentCloseRaceDetector();
        if (detector == null) {
            return zip.size();
        }
        detector.recordOperationStart(zip, "size");
        try {
            return zip.size();
        } finally {
            detector.recordOperationEnd(zip);
        }
    }

    /**
     * {@code zip.getComment()}, bracketed.
     *
     * @param zip the receiver
     * @return what the call returned
     */
    public static @Nullable String zipGetComment(ZipFile zip) {
        ConcurrentCloseRaceDetector detector = AsyncTestContext.currentConcurrentCloseRaceDetector();
        if (detector == null) {
            return zip.getComment();
        }
        detector.recordOperationStart(zip, "getComment");
        try {
            return zip.getComment();
        } finally {
            detector.recordOperationEnd(zip);
        }
    }

    /**
     * {@code jar.getJarEntry(name)}, bracketed.
     *
     * @param jar  the receiver
     * @param name the entry's name
     * @return what the call returned
     */
    public static @Nullable JarEntry jarGetJarEntry(JarFile jar, String name) {
        ConcurrentCloseRaceDetector detector = AsyncTestContext.currentConcurrentCloseRaceDetector();
        if (detector == null) {
            return jar.getJarEntry(name);
        }
        detector.recordOperationStart(jar, "getJarEntry");
        try {
            return jar.getJarEntry(name);
        } finally {
            detector.recordOperationEnd(jar);
        }
    }

    /**
     * {@code jar.getManifest()}, bracketed.
     *
     * @param jar the receiver
     * @return what the call returned
     * @throws IOException as the call does
     */
    public static @Nullable Manifest jarGetManifest(JarFile jar) throws IOException {
        ConcurrentCloseRaceDetector detector = AsyncTestContext.currentConcurrentCloseRaceDetector();
        if (detector == null) {
            return jar.getManifest();
        }
        detector.recordOperationStart(jar, "getManifest");
        try {
            return jar.getManifest();
        } finally {
            detector.recordOperationEnd(jar);
        }
    }

    /**
     * {@code zip.close()}, recorded as an idempotent close and bracketed.
     *
     * @param zip the receiver
     * @throws IOException as the call does
     */
    public static void zipClose(ZipFile zip) throws IOException {
        ConcurrentCloseRaceDetector detector = AsyncTestContext.currentConcurrentCloseRaceDetector();
        if (detector == null) {
            zip.close();
            return;
        }
        detector.recordIdempotentCloseStart(zip);
        try {
            zip.close();
        } finally {
            detector.recordCloseEnd(zip);
        }
    }
}
