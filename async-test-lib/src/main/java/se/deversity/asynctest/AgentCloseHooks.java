package se.deversity.asynctest;

import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.util.Enumeration;
import java.util.Formatter;
import java.util.Locale;
import java.util.Scanner;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import java.util.stream.Stream;
import java.util.zip.Deflater;
import java.util.zip.Inflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import org.apiguardian.api.API;
import org.apiguardian.api.API.Status;
import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.diagnostics.ConcurrentCloseRaceDetector;

/**
 * The agent feed of {@code CONCURRENT_CLOSE_RACE} (#2180): a woven call to a {@code ZipFile}'s,
 * {@code JarFile}'s, {@code RandomAccessFile}'s, {@code Scanner}'s or {@code Formatter}'s (#2206) operations or {@code close()} lands here,
 * and is made inside a bracket the detector judges.
 *
 * <p>A woven call site cannot tell a close that won its resource's gate from one that returned at
 * it, so it cannot feed a resource of the user's own: the gated twin would fire as the plain
 * {@code boolean closed} does. A JDK {@code ZipFile}'s close is idempotent by the {@code Closeable}
 * contract and needs no gate from its caller, so every close call a subclass does not override is recorded as idempotent
 * ({@link ConcurrentCloseRaceDetector#recordIdempotentCloseStart}) and judged against the
 * operations only: an operation that another thread's close overlaps or precedes. The operation is
 * made, and the bracket ended, in a {@code finally}, so one that throws, as one on a closed zip
 * does, still ends.
 *
 * <p>A close the call site types as {@code Closeable} matches no row for a JDK type, so it arrives
 * through {@link AgentLockHooks#lockOwnerClosing} and {@link #closing} instead.
 *
 * <p>Outside a run each hook costs one context lookup and makes the call; {@code zipClose} and
 * {@code rafClose} on a receiver of a user subclass also end its locks' holds first (#2250).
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
     * {@code zip.close()}, recorded as an idempotent close and bracketed, unless a subclass
     * overrides it.
     *
     * @param zip the receiver
     * @throws IOException as the call does
     */
    public static void zipClose(ZipFile zip) throws IOException {
        AgentLockHooks.userOwnerClosing(zip); // the close weaver never sees this call (#2250)
        ConcurrentCloseRaceDetector detector = AsyncTestContext.currentConcurrentCloseRaceDetector();
        if (detector == null || !inheritsZipClose(zip.getClass())) {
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

    // A RandomAccessFile closed under a thread still using it (#2206): the call fails with an
    // IOException that a store often logs or swallows, so the write is lost without a failure
    // (QuickFIX/J's FileStore.reset, async-findings 90). A read of a file does not wait for a peer,
    // so unlike a Socket's, its close is no way to unblock a reader.

    /**
     * {@code file.read()}, bracketed.
     *
     * @param file the receiver
     * @return what the call returned
     * @throws IOException as the call does
     */
    public static int rafRead(RandomAccessFile file) throws IOException {
        ConcurrentCloseRaceDetector detector = operationStarted(file, "read");
        try {
            return file.read();
        } finally {
            operationEnded(detector, file);
        }
    }

    /**
     * {@code file.read(b)}, bracketed.
     *
     * @param file the receiver
     * @param b the buffer to fill
     * @return what the call returned
     * @throws IOException as the call does
     */
    public static int rafRead(RandomAccessFile file, byte[] b) throws IOException {
        ConcurrentCloseRaceDetector detector = operationStarted(file, "read");
        try {
            return file.read(b);
        } finally {
            operationEnded(detector, file);
        }
    }

    /**
     * {@code file.read(b, off, len)}, bracketed.
     *
     * @param file the receiver
     * @param b the buffer to fill
     * @param off where in the buffer to start
     * @param len how many bytes to ask for
     * @return what the call returned
     * @throws IOException as the call does
     */
    public static int rafRead(RandomAccessFile file, byte[] b, int off, int len) throws IOException {
        ConcurrentCloseRaceDetector detector = operationStarted(file, "read");
        try {
            return file.read(b, off, len);
        } finally {
            operationEnded(detector, file);
        }
    }

    /**
     * {@code file.readFully(b)}, bracketed.
     *
     * @param file the receiver
     * @param b the buffer to fill
     * @throws IOException as the call does
     */
    public static void rafReadFully(RandomAccessFile file, byte[] b) throws IOException {
        ConcurrentCloseRaceDetector detector = operationStarted(file, "readFully");
        try {
            file.readFully(b);
        } finally {
            operationEnded(detector, file);
        }
    }

    /**
     * {@code file.readFully(b, off, len)}, bracketed.
     *
     * @param file the receiver
     * @param b the buffer to fill
     * @param off where in the buffer to start
     * @param len how many bytes to read
     * @throws IOException as the call does
     */
    public static void rafReadFully(RandomAccessFile file, byte[] b, int off, int len) throws IOException {
        ConcurrentCloseRaceDetector detector = operationStarted(file, "readFully");
        try {
            file.readFully(b, off, len);
        } finally {
            operationEnded(detector, file);
        }
    }

    /**
     * {@code file.readInt()}, bracketed.
     *
     * @param file the receiver
     * @return what the call returned
     * @throws IOException as the call does
     */
    public static int rafReadInt(RandomAccessFile file) throws IOException {
        ConcurrentCloseRaceDetector detector = operationStarted(file, "readInt");
        try {
            return file.readInt();
        } finally {
            operationEnded(detector, file);
        }
    }

    /**
     * {@code file.readLong()}, bracketed.
     *
     * @param file the receiver
     * @return what the call returned
     * @throws IOException as the call does
     */
    public static long rafReadLong(RandomAccessFile file) throws IOException {
        ConcurrentCloseRaceDetector detector = operationStarted(file, "readLong");
        try {
            return file.readLong();
        } finally {
            operationEnded(detector, file);
        }
    }

    /**
     * {@code file.readUTF()}, bracketed.
     *
     * @param file the receiver
     * @return what the call returned
     * @throws IOException as the call does
     */
    public static String rafReadUTF(RandomAccessFile file) throws IOException {
        ConcurrentCloseRaceDetector detector = operationStarted(file, "readUTF");
        try {
            return file.readUTF();
        } finally {
            operationEnded(detector, file);
        }
    }

    /**
     * {@code file.write(b)}, bracketed.
     *
     * @param file the receiver
     * @param b the byte to write
     * @throws IOException as the call does
     */
    public static void rafWrite(RandomAccessFile file, int b) throws IOException {
        ConcurrentCloseRaceDetector detector = operationStarted(file, "write");
        try {
            file.write(b);
        } finally {
            operationEnded(detector, file);
        }
    }

    /**
     * {@code file.write(b)}, bracketed.
     *
     * @param file the receiver
     * @param b the bytes to write
     * @throws IOException as the call does
     */
    public static void rafWrite(RandomAccessFile file, byte[] b) throws IOException {
        ConcurrentCloseRaceDetector detector = operationStarted(file, "write");
        try {
            file.write(b);
        } finally {
            operationEnded(detector, file);
        }
    }

    /**
     * {@code file.write(b, off, len)}, bracketed.
     *
     * @param file the receiver
     * @param b the bytes to write
     * @param off where in the array to start
     * @param len how many bytes to write
     * @throws IOException as the call does
     */
    public static void rafWrite(RandomAccessFile file, byte[] b, int off, int len) throws IOException {
        ConcurrentCloseRaceDetector detector = operationStarted(file, "write");
        try {
            file.write(b, off, len);
        } finally {
            operationEnded(detector, file);
        }
    }

    /**
     * {@code file.writeInt(v)}, bracketed.
     *
     * @param file the receiver
     * @param v the value to write
     * @throws IOException as the call does
     */
    public static void rafWriteInt(RandomAccessFile file, int v) throws IOException {
        ConcurrentCloseRaceDetector detector = operationStarted(file, "writeInt");
        try {
            file.writeInt(v);
        } finally {
            operationEnded(detector, file);
        }
    }

    /**
     * {@code file.writeLong(v)}, bracketed.
     *
     * @param file the receiver
     * @param v the value to write
     * @throws IOException as the call does
     */
    public static void rafWriteLong(RandomAccessFile file, long v) throws IOException {
        ConcurrentCloseRaceDetector detector = operationStarted(file, "writeLong");
        try {
            file.writeLong(v);
        } finally {
            operationEnded(detector, file);
        }
    }

    /**
     * {@code file.writeUTF(text)}, bracketed.
     *
     * @param file the receiver
     * @param text the text to write
     * @throws IOException as the call does
     */
    public static void rafWriteUTF(RandomAccessFile file, String text) throws IOException {
        ConcurrentCloseRaceDetector detector = operationStarted(file, "writeUTF");
        try {
            file.writeUTF(text);
        } finally {
            operationEnded(detector, file);
        }
    }

    /**
     * {@code file.seek(pos)}, bracketed.
     *
     * @param file the receiver
     * @param pos the new position
     * @throws IOException as the call does
     */
    public static void rafSeek(RandomAccessFile file, long pos) throws IOException {
        ConcurrentCloseRaceDetector detector = operationStarted(file, "seek");
        try {
            file.seek(pos);
        } finally {
            operationEnded(detector, file);
        }
    }

    /**
     * {@code file.getFilePointer()}, bracketed.
     *
     * @param file the receiver
     * @return what the call returned
     * @throws IOException as the call does
     */
    public static long rafGetFilePointer(RandomAccessFile file) throws IOException {
        ConcurrentCloseRaceDetector detector = operationStarted(file, "getFilePointer");
        try {
            return file.getFilePointer();
        } finally {
            operationEnded(detector, file);
        }
    }

    /**
     * {@code file.length()}, bracketed.
     *
     * @param file the receiver
     * @return what the call returned
     * @throws IOException as the call does
     */
    public static long rafLength(RandomAccessFile file) throws IOException {
        ConcurrentCloseRaceDetector detector = operationStarted(file, "length");
        try {
            return file.length();
        } finally {
            operationEnded(detector, file);
        }
    }

    /**
     * {@code file.setLength(newLength)}, bracketed.
     *
     * @param file the receiver
     * @param newLength the size in bytes to cut or extend the file to
     * @throws IOException as the call does
     */
    public static void rafSetLength(RandomAccessFile file, long newLength) throws IOException {
        ConcurrentCloseRaceDetector detector = operationStarted(file, "setLength");
        try {
            file.setLength(newLength);
        } finally {
            operationEnded(detector, file);
        }
    }

    /**
     * {@code file.readBoolean()}, bracketed.
     *
     * @param file the receiver
     * @return what the call returned
     * @throws IOException as the call does
     * @since 1.17.0
     */
    public static boolean rafReadBoolean(RandomAccessFile file) throws IOException {
        ConcurrentCloseRaceDetector detector = operationStarted(file, "readBoolean");
        try {
            return file.readBoolean();
        } finally {
            operationEnded(detector, file);
        }
    }

    /**
     * {@code file.readByte()}, bracketed.
     *
     * @param file the receiver
     * @return what the call returned
     * @throws IOException as the call does
     * @since 1.17.0
     */
    public static byte rafReadByte(RandomAccessFile file) throws IOException {
        ConcurrentCloseRaceDetector detector = operationStarted(file, "readByte");
        try {
            return file.readByte();
        } finally {
            operationEnded(detector, file);
        }
    }

    /**
     * {@code file.readUnsignedByte()}, bracketed.
     *
     * @param file the receiver
     * @return what the call returned
     * @throws IOException as the call does
     * @since 1.17.0
     */
    public static int rafReadUnsignedByte(RandomAccessFile file) throws IOException {
        ConcurrentCloseRaceDetector detector = operationStarted(file, "readUnsignedByte");
        try {
            return file.readUnsignedByte();
        } finally {
            operationEnded(detector, file);
        }
    }

    /**
     * {@code file.readShort()}, bracketed.
     *
     * @param file the receiver
     * @return what the call returned
     * @throws IOException as the call does
     * @since 1.17.0
     */
    public static short rafReadShort(RandomAccessFile file) throws IOException {
        ConcurrentCloseRaceDetector detector = operationStarted(file, "readShort");
        try {
            return file.readShort();
        } finally {
            operationEnded(detector, file);
        }
    }

    /**
     * {@code file.readUnsignedShort()}, bracketed.
     *
     * @param file the receiver
     * @return what the call returned
     * @throws IOException as the call does
     * @since 1.17.0
     */
    public static int rafReadUnsignedShort(RandomAccessFile file) throws IOException {
        ConcurrentCloseRaceDetector detector = operationStarted(file, "readUnsignedShort");
        try {
            return file.readUnsignedShort();
        } finally {
            operationEnded(detector, file);
        }
    }

    /**
     * {@code file.readChar()}, bracketed.
     *
     * @param file the receiver
     * @return what the call returned
     * @throws IOException as the call does
     * @since 1.17.0
     */
    public static char rafReadChar(RandomAccessFile file) throws IOException {
        ConcurrentCloseRaceDetector detector = operationStarted(file, "readChar");
        try {
            return file.readChar();
        } finally {
            operationEnded(detector, file);
        }
    }

    /**
     * {@code file.readFloat()}, bracketed.
     *
     * @param file the receiver
     * @return what the call returned
     * @throws IOException as the call does
     * @since 1.17.0
     */
    public static float rafReadFloat(RandomAccessFile file) throws IOException {
        ConcurrentCloseRaceDetector detector = operationStarted(file, "readFloat");
        try {
            return file.readFloat();
        } finally {
            operationEnded(detector, file);
        }
    }

    /**
     * {@code file.readDouble()}, bracketed.
     *
     * @param file the receiver
     * @return what the call returned
     * @throws IOException as the call does
     * @since 1.17.0
     */
    public static double rafReadDouble(RandomAccessFile file) throws IOException {
        ConcurrentCloseRaceDetector detector = operationStarted(file, "readDouble");
        try {
            return file.readDouble();
        } finally {
            operationEnded(detector, file);
        }
    }

    /**
     * {@code file.readLine()}, bracketed.
     *
     * @param file the receiver
     * @return what the call returned
     * @throws IOException as the call does
     * @since 1.17.0
     */
    public static @Nullable String rafReadLine(RandomAccessFile file) throws IOException {
        ConcurrentCloseRaceDetector detector = operationStarted(file, "readLine");
        try {
            return file.readLine();
        } finally {
            operationEnded(detector, file);
        }
    }

    /**
     * {@code file.skipBytes(n)}, bracketed.
     *
     * @param file the receiver
     * @param n the bytes to skip
     * @return what the call returned
     * @throws IOException as the call does
     * @since 1.17.0
     */
    public static int rafSkipBytes(RandomAccessFile file, int n) throws IOException {
        ConcurrentCloseRaceDetector detector = operationStarted(file, "skipBytes");
        try {
            return file.skipBytes(n);
        } finally {
            operationEnded(detector, file);
        }
    }

    /**
     * {@code file.writeBoolean(v)}, bracketed.
     *
     * @param file the receiver
     * @param v the value to write
     * @throws IOException as the call does
     * @since 1.17.0
     */
    public static void rafWriteBoolean(RandomAccessFile file, boolean v) throws IOException {
        ConcurrentCloseRaceDetector detector = operationStarted(file, "writeBoolean");
        try {
            file.writeBoolean(v);
        } finally {
            operationEnded(detector, file);
        }
    }

    /**
     * {@code file.writeByte(v)}, bracketed.
     *
     * @param file the receiver
     * @param v the byte to write
     * @throws IOException as the call does
     * @since 1.17.0
     */
    public static void rafWriteByte(RandomAccessFile file, int v) throws IOException {
        ConcurrentCloseRaceDetector detector = operationStarted(file, "writeByte");
        try {
            file.writeByte(v);
        } finally {
            operationEnded(detector, file);
        }
    }

    /**
     * {@code file.writeShort(v)}, bracketed.
     *
     * @param file the receiver
     * @param v the value to write
     * @throws IOException as the call does
     * @since 1.17.0
     */
    public static void rafWriteShort(RandomAccessFile file, int v) throws IOException {
        ConcurrentCloseRaceDetector detector = operationStarted(file, "writeShort");
        try {
            file.writeShort(v);
        } finally {
            operationEnded(detector, file);
        }
    }

    /**
     * {@code file.writeChar(v)}, bracketed.
     *
     * @param file the receiver
     * @param v the character to write
     * @throws IOException as the call does
     * @since 1.17.0
     */
    public static void rafWriteChar(RandomAccessFile file, int v) throws IOException {
        ConcurrentCloseRaceDetector detector = operationStarted(file, "writeChar");
        try {
            file.writeChar(v);
        } finally {
            operationEnded(detector, file);
        }
    }

    /**
     * {@code file.writeFloat(v)}, bracketed.
     *
     * @param file the receiver
     * @param v the value to write
     * @throws IOException as the call does
     * @since 1.17.0
     */
    public static void rafWriteFloat(RandomAccessFile file, float v) throws IOException {
        ConcurrentCloseRaceDetector detector = operationStarted(file, "writeFloat");
        try {
            file.writeFloat(v);
        } finally {
            operationEnded(detector, file);
        }
    }

    /**
     * {@code file.writeDouble(v)}, bracketed.
     *
     * @param file the receiver
     * @param v the value to write
     * @throws IOException as the call does
     * @since 1.17.0
     */
    public static void rafWriteDouble(RandomAccessFile file, double v) throws IOException {
        ConcurrentCloseRaceDetector detector = operationStarted(file, "writeDouble");
        try {
            file.writeDouble(v);
        } finally {
            operationEnded(detector, file);
        }
    }

    /**
     * {@code file.writeBytes(text)}, bracketed.
     *
     * @param file the receiver
     * @param text the text whose low bytes to write
     * @throws IOException as the call does
     * @since 1.17.0
     */
    public static void rafWriteBytes(RandomAccessFile file, String text) throws IOException {
        ConcurrentCloseRaceDetector detector = operationStarted(file, "writeBytes");
        try {
            file.writeBytes(text);
        } finally {
            operationEnded(detector, file);
        }
    }

    /**
     * {@code file.writeChars(text)}, bracketed.
     *
     * @param file the receiver
     * @param text the text to write
     * @throws IOException as the call does
     * @since 1.17.0
     */
    public static void rafWriteChars(RandomAccessFile file, String text) throws IOException {
        ConcurrentCloseRaceDetector detector = operationStarted(file, "writeChars");
        try {
            file.writeChars(text);
        } finally {
            operationEnded(detector, file);
        }
    }

    /**
     * {@code file.close()}, recorded as an idempotent close and bracketed.
     *
     * @param file the receiver
     * @throws IOException as the call does
     */
    public static void rafClose(RandomAccessFile file) throws IOException {
        AgentLockHooks.userOwnerClosing(file); // the close weaver never sees this call (#2250)
        ConcurrentCloseRaceDetector detector = detectorFor(file);
        if (detector != null) {
            detector.recordIdempotentCloseStart(file);
        }
        try {
            file.close();
        } finally {
            if (detector != null) {
                detector.recordCloseEnd(file);
            }
        }
    }

    // A Scanner closed under a thread still reading it (#2206): the read throws
    // IllegalStateException. Scanner is final, so the class is the JDK's, and its close has no effect
    // once it is closed. That holds one close after another only: two at once race on a plain flag
    // inside Scanner, a concurrentClose this feed does not report. hasNext() arrives through
    // AgentSharedInstanceHooks.iteratorHasNext, whose Iterator row takes the call.

    /**
     * {@code scanner.hasNext()}, bracketed.
     *
     * @param scanner the receiver
     * @return what the call returned
     */
    public static boolean scannerHasNext(Scanner scanner) {
        ConcurrentCloseRaceDetector detector = scannerOperationStarted(scanner, "hasNext");
        try {
            return scanner.hasNext();
        } finally {
            if (detector != null) {
                detector.recordOperationEnd(scanner);
            }
        }
    }

    /**
     * {@code scanner.next()}, bracketed.
     *
     * @param scanner the receiver
     * @return what the call returned
     */
    public static String scannerNext(Scanner scanner) {
        ConcurrentCloseRaceDetector detector = scannerOperationStarted(scanner, "next");
        try {
            return scanner.next();
        } finally {
            if (detector != null) {
                detector.recordOperationEnd(scanner);
            }
        }
    }

    /**
     * {@code scanner.hasNextLine()}, bracketed.
     *
     * @param scanner the receiver
     * @return what the call returned
     */
    public static boolean scannerHasNextLine(Scanner scanner) {
        ConcurrentCloseRaceDetector detector = scannerOperationStarted(scanner, "hasNextLine");
        try {
            return scanner.hasNextLine();
        } finally {
            if (detector != null) {
                detector.recordOperationEnd(scanner);
            }
        }
    }

    /**
     * {@code scanner.nextLine()}, bracketed.
     *
     * @param scanner the receiver
     * @return what the call returned
     */
    public static String scannerNextLine(Scanner scanner) {
        ConcurrentCloseRaceDetector detector = scannerOperationStarted(scanner, "nextLine");
        try {
            return scanner.nextLine();
        } finally {
            if (detector != null) {
                detector.recordOperationEnd(scanner);
            }
        }
    }

    /**
     * {@code scanner.hasNextInt()}, bracketed.
     *
     * @param scanner the receiver
     * @return what the call returned
     */
    public static boolean scannerHasNextInt(Scanner scanner) {
        ConcurrentCloseRaceDetector detector = scannerOperationStarted(scanner, "hasNextInt");
        try {
            return scanner.hasNextInt();
        } finally {
            if (detector != null) {
                detector.recordOperationEnd(scanner);
            }
        }
    }

    /**
     * {@code scanner.nextInt()}, bracketed.
     *
     * @param scanner the receiver
     * @return what the call returned
     */
    public static int scannerNextInt(Scanner scanner) {
        ConcurrentCloseRaceDetector detector = scannerOperationStarted(scanner, "nextInt");
        try {
            return scanner.nextInt();
        } finally {
            if (detector != null) {
                detector.recordOperationEnd(scanner);
            }
        }
    }

    /**
     * {@code scanner.hasNextLong()}, bracketed.
     *
     * @param scanner the receiver
     * @return what the call returned
     */
    public static boolean scannerHasNextLong(Scanner scanner) {
        ConcurrentCloseRaceDetector detector = scannerOperationStarted(scanner, "hasNextLong");
        try {
            return scanner.hasNextLong();
        } finally {
            if (detector != null) {
                detector.recordOperationEnd(scanner);
            }
        }
    }

    /**
     * {@code scanner.nextLong()}, bracketed.
     *
     * @param scanner the receiver
     * @return what the call returned
     */
    public static long scannerNextLong(Scanner scanner) {
        ConcurrentCloseRaceDetector detector = scannerOperationStarted(scanner, "nextLong");
        try {
            return scanner.nextLong();
        } finally {
            if (detector != null) {
                detector.recordOperationEnd(scanner);
            }
        }
    }

    /**
     * {@code scanner.close()}, recorded as an idempotent close and bracketed.
     *
     * @param scanner the receiver
     */
    public static void scannerClose(Scanner scanner) {
        ConcurrentCloseRaceDetector detector = AsyncTestContext.currentConcurrentCloseRaceDetector();
        if (detector != null) {
            detector.recordIdempotentCloseStart(scanner);
        }
        try {
            scanner.close();
        } finally {
            if (detector != null) {
                detector.recordCloseEnd(scanner);
            }
        }
    }

    /** Starts an operation on {@code scanner}. {@return the detector to end it with, or {@code null} for none} */
    private static @Nullable ConcurrentCloseRaceDetector scannerOperationStarted(Scanner scanner, String operation) {
        ConcurrentCloseRaceDetector detector = AsyncTestContext.currentConcurrentCloseRaceDetector();
        if (detector != null) {
            detector.recordOperationStart(scanner, operation);
        }
        return detector;
    }

    // A Formatter closed under a thread still writing through it (#2206): every later call throws
    // FormatterClosedException. Formatter is final, and its close has no effect once it is closed,
    // one close after another. format() does not land here: AgentSharedInstanceHooks.format, whose
    // SHARED_FORMATTER row takes the call, brackets it with operationStarted.

    /**
     * {@code formatter.flush()}, bracketed.
     *
     * @param formatter the receiver
     */
    public static void formatterFlush(Formatter formatter) {
        ConcurrentCloseRaceDetector detector = operationStarted(formatter, "flush");
        try {
            formatter.flush();
        } finally {
            operationEnded(detector, formatter);
        }
    }

    /**
     * {@code formatter.out()}, bracketed.
     *
     * @param formatter the receiver
     * @return what the call returned
     */
    public static Appendable formatterOut(Formatter formatter) {
        ConcurrentCloseRaceDetector detector = operationStarted(formatter, "out");
        try {
            return formatter.out();
        } finally {
            operationEnded(detector, formatter);
        }
    }

    /**
     * {@code formatter.locale()}, bracketed.
     *
     * @param formatter the receiver
     * @return what the call returned
     */
    public static @Nullable Locale formatterLocale(Formatter formatter) {
        ConcurrentCloseRaceDetector detector = operationStarted(formatter, "locale");
        try {
            return formatter.locale();
        } finally {
            operationEnded(detector, formatter);
        }
    }

    /**
     * {@code formatter.toString()}, bracketed.
     *
     * @param formatter the receiver
     * @return what the call returned
     */
    public static String formatterToString(Formatter formatter) {
        ConcurrentCloseRaceDetector detector = operationStarted(formatter, "toString");
        try {
            return formatter.toString();
        } finally {
            operationEnded(detector, formatter);
        }
    }

    /**
     * {@code formatter.close()}, recorded as an idempotent close and bracketed.
     *
     * @param formatter the receiver
     */
    public static void formatterClose(Formatter formatter) {
        ConcurrentCloseRaceDetector detector = AsyncTestContext.currentConcurrentCloseRaceDetector();
        if (detector != null) {
            detector.recordIdempotentCloseStart(formatter);
        }
        try {
            formatter.close();
        } finally {
            if (detector != null) {
                detector.recordCloseEnd(formatter);
            }
        }
    }

    /**
     * Starts an operation on a JDK resource whose own class this feed follows, for a hook in another
     * class that takes the call ({@code Formatter.format}, #2206). {@return the detector to end it
     * with, or {@code null} for none}
     */
    static @Nullable ConcurrentCloseRaceDetector operationStarted(Object resource, String operation) {
        ConcurrentCloseRaceDetector detector = AsyncTestContext.currentConcurrentCloseRaceDetector();
        if (detector != null) {
            detector.recordOperationStart(resource, operation);
        }
        return detector;
    }

    /** Ends what {@link #operationStarted(Object, String)} started. */
    static void operationEnded(@Nullable ConcurrentCloseRaceDetector detector, Object resource) {
        if (detector != null) {
            detector.recordOperationEnd(resource);
        }
    }

    /**
     * A close about to be made through {@code Closeable} or {@code AutoCloseable}, which no row for a
     * JDK type matches: a {@code closeQuietly(Closeable)} helper, or a try-with-resources over the
     * interface (#2206). Recorded whole before the call, so an operation already open on another
     * thread overlaps it and one that starts later follows it. One that starts in the gap before the
     * real close is reported as a use after it: the race is real, the order in the text a guess.
     *
     * @param resource the receiver; only one whose close the JDK itself makes idempotent is recorded
     */
    @SuppressWarnings("ReferenceEquality") // exact classes: a subclass's close may do anything
    static void closing(@Nullable Object resource) {
        if (resource == null) {
            return; // the close call itself throws, as it would unwoven
        }
        Class<?> type = resource.getClass();
        if (type != RandomAccessFile.class && type != Deflater.class && type != Inflater.class
                && type != Scanner.class && type != Formatter.class
                && !(resource instanceof ZipFile && inheritsZipClose(type))) {
            return;
        }
        ConcurrentCloseRaceDetector detector = AsyncTestContext.currentConcurrentCloseRaceDetector();
        if (detector != null) {
            detector.recordIdempotentCloseStart(resource);
            detector.recordCloseEnd(resource);
        }
    }

    /** Whether a class of {@code ZipFile} closes as the JDK does, asked once per class. */
    private static final ClassValue<Boolean> INHERITS_ZIP_CLOSE = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            try {
                Class<?> declaring = type.getMethod("close").getDeclaringClass();
                return declaring == ZipFile.class || declaring == JarFile.class;
            } catch (NoSuchMethodException | LinkageError unresolvable) {
                return false;
            }
        }
    };

    /**
     * {@return whether {@code close()} on this {@code ZipFile} class is the JDK's own} A subclass
     * that overrides it may count references or leave the zip to a cache, so its close is no
     * teardown to hold an operation against.
     */
    private static boolean inheritsZipClose(Class<?> type) {
        return type == ZipFile.class || type == JarFile.class || INHERITS_ZIP_CLOSE.get(type);
    }

    /** Starts an operation on {@code file}. {@return the detector to end it with, or {@code null} for none} */
    private static @Nullable ConcurrentCloseRaceDetector operationStarted(RandomAccessFile file, String operation) {
        ConcurrentCloseRaceDetector detector = detectorFor(file);
        if (detector != null) {
            detector.recordOperationStart(file, operation);
        }
        return detector;
    }

    private static void operationEnded(@Nullable ConcurrentCloseRaceDetector detector, RandomAccessFile file) {
        if (detector != null) {
            detector.recordOperationEnd(file);
        }
    }

    /**
     * {@return the run's detector for a {@code RandomAccessFile} itself, or {@code null}} A subclass
     * may override {@code close()} to hand the file back to a pool, so it is not taken at the JDK's
     * idempotent word.
     */
    @SuppressWarnings({"ReferenceEquality", "PMD.CompareObjectsWithEquals"}) // an exact class
    private static @Nullable ConcurrentCloseRaceDetector detectorFor(RandomAccessFile file) {
        return file.getClass() == RandomAccessFile.class
                ? AsyncTestContext.currentConcurrentCloseRaceDetector() : null;
    }
}
