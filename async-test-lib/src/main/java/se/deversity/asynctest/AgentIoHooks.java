package se.deversity.asynctest;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.MappedByteBuffer;
import java.util.concurrent.Callable;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Stream;
import java.nio.channels.AsynchronousByteChannel;
import java.nio.channels.AsynchronousChannelGroup;
import java.nio.channels.AsynchronousFileChannel;
import java.nio.channels.AsynchronousSocketChannel;
import java.nio.channels.CompletionHandler;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.SelectableChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.CopyOption;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileAttribute;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

import org.jspecify.annotations.Nullable;

import se.deversity.asynctest.diagnostics.BlockingIoUnderLockDetector;
import se.deversity.asynctest.diagnostics.FileCheckThenActDetector;
import se.deversity.asynctest.diagnostics.HeldLocks;
import se.deversity.asynctest.diagnostics.AlienCallUnderLockDetector;
import se.deversity.asynctest.diagnostics.MappedByteBufferLifecycleRaceDetector;
import se.deversity.asynctest.diagnostics.NioAsyncChannelConcurrencyDetector;
import se.deversity.asynctest.diagnostics.NioFileLockConcurrencyDetector;
import se.deversity.asynctest.diagnostics.NioSelectorConcurrencyDetector;
import se.deversity.vibetags.annotations.AIContract;

/**
 * Hooks for the blocking I/O calls {@code BLOCKING_IO_UNDER_LOCK} judges (#2185).
 *
 * <p>{@code BlockingIoUnderLockDetector} already took its lock half from the agent: the woven
 * {@code synchronized} blocks and methods and the substituted {@code Lock} calls fill
 * {@link HeldLocks}. The I/O half was a {@code recordBlockingIo} call someone had to write at each
 * blocking call. These hooks are that call, made by the weaver at every call site of the
 * blocking boundaries below, so a {@code synchronized} cache whose load reads a file is reported
 * with nothing written in the test.
 *
 * <h2>What is woven</h2>
 *
 * <ul>
 *   <li>{@code Files.readString}, {@code readAllBytes}, {@code readAllLines}, {@code write} and
 *       {@code writeString};</li>
 *   <li>{@code InetAddress.getByName}, {@code getAllByName} and {@code getLocalHost}, except a
 *       numeric address, which is parsed rather than looked up;</li>
 *   <li>{@code HttpClient.send}, {@code Socket.connect};</li>
 *   <li>{@code FileChannel.read}, {@code write} and {@code force};</li>
 *   <li>{@code InputStream.read}, {@code readAllBytes}, {@code readNBytes} and
 *       {@code OutputStream.write}, {@code flush}, but only on a stream that is itself a file or a
 *       socket ({@link #realIo(Object)}): the weaver sees the static type, so a
 *       {@code ByteArrayInputStream} or a {@code BufferedInputStream} typed {@code InputStream}
 *       reaches the same hook, and a wrapper does not say what it wraps;</li>
 *   <li>{@code DataSource.getConnection} and the {@code execute*} calls of {@code Statement} and
 *       {@code PreparedStatement}.</li>
 * </ul>
 *
 * <p>The same {@code Files} reads and writes, with {@code exists}, {@code notExists}, {@code copy},
 * {@code move}, {@code newOutputStream}, {@code newBufferedWriter}, {@code newInputStream},
 * {@code newBufferedReader}, {@code lines} and {@code File.exists}, feed
 * {@code FILE_CHECK_THEN_ACT} (#2034), which needs no lock held. So do {@code FileChannel.open} when
 * it empties or claims the file, and the {@code java.io} constructors that open a file by name, which
 * {@code FileOpenWeaver} brackets with the hooks below (#2238).
 *
 * <p>The file lock calls of {@code FileChannel} and {@code AsynchronousFileChannel} feed
 * {@code NIO_FILE_LOCK_CONCURRENCY} from here too (#2188): each attempt with its range, and the
 * {@code FileLock} it returned, against the file {@link FileChannelPaths} finds for the channel.
 * The {@code Selector} calls, {@code SelectableChannel.register} and the {@code SelectionKey}
 * interest setters feed {@code NIO_SELECTOR_CONCURRENCY} (#2189).
 *
 * <p>{@code DriverManager.getConnection} is not woven: it is caller-sensitive, and called from
 * here it would look for drivers through the library's class loader instead of the caller's.
 *
 * <h2>The cost outside a lock</h2>
 *
 * <p>Every hook asks {@link HeldLocks#anyHeld()} first, a field read on the calling thread, and
 * goes straight to the original call when nothing is held. Before that it reads one counter, which
 * says whether any Cleaner action runs (#2233). A stream read in a loop, the hottest call here, pays
 * those two reads and nothing else, and allocates nothing.
 *
 * @since 1.16.0
 */
@AIContract(reason = "Called from bytecode the agent rewrites: the method names and erased signatures here are matched by IoCloseSubstitutionTable.IO_ENTRIES and cannot change independently of it, and each hook returns exactly what the call it replaces returns (one exception, for FileCheckThenActDetector, below). Every hook records before it makes the call, because the finding is that the lock was held while the thread blocked, which a call that blocks forever or throws still did, and then makes the original call with the same arguments and propagates its exceptions unchanged. The HeldLocks.anyHeld() check comes before anything but BlockingCleanerActionDetector.anyActionRuns(), one read of a counter that is zero unless a watched Cleaner action runs (#2233), so a call outside any lock costs two reads and allocates nothing: InputStream.read is among the hottest calls in user code. A stream is recorded only when it is a file or socket stream itself (realIo), because the weaver sees the static type and a ByteArrayInputStream or a buffering wrapper typed InputStream reaches the same hook; a numeric InetAddress is parsed, not resolved, and records nothing. DriverManager.getConnection must never be woven here: it is caller-sensitive and would search for drivers through this class's loader. The Files checks, reads, writes, copies and moves, and File.exists, also feed FileCheckThenActDetector (#2034) whether or not a lock is held: the moment before the call is taken first and the event recorded once the call ended, a write that threw as one that failed; the one exception to returning what the replaced call returns: a default file system stream newInputStream or newBufferedReader hands back is wrapped so its read is recorded once its first read returned, not at the open (#2247), and realIo still counts it as a file's; another provider's stream is returned as it is and read at the open. fileAppending, fileOpeningToWrite, fileOpeningToRead and fileOpened (#2238) replace no call: FileOpenWeaver inserts them around a java.io constructor, so none of them may throw. The FileChannel and AsynchronousFileChannel lock hooks (#2188) feed NioFileLockConcurrencyDetector instead and are not guarded by HeldLocks, because an unserialized file lock is the finding whether or not a JVM lock is held: they record the attempt with its range before the call and the returned lock after it, and the file comes from FileChannelPaths, so a channel whose file cannot be read records nothing. The Selector, SelectableChannel.register and SelectionKey.interestOps hooks (#2189) feed NioSelectorConcurrencyDetector, also without the HeldLocks gate since the detector confirms the locks itself: a select or a key-set read is recorded before the call, and an open, a register, an interest change or a wakeup after it, because each of those is only true once the call returned. The asynchronous channel hooks (#2190) feed NioAsyncChannelConcurrencyDetector: the submission is recorded before the call, a handler is wrapped inside the hook (never at the call site, which stays stack-neutral) so the completion is recorded before the user's handler runs, and a returned Future is queued in AsyncChannelOps and swept as completed once done, so a finished operation is never judged pending. asyncBufferAccess is called from the woven ByteBuffer hooks and must stay a single volatile read until an asynchronous operation was woven, "
        + "and so must mappedAccess until a woven map was recorded (#2191). The functional-interface hooks (#2184) make the original call in every case: "
        + "outside a lock they cost one field read, and a callback frame they open is closed in a finally, so a callback that throws still closes it.")
public final class AgentIoHooks {

    private AgentIoHooks() {
    }

    // ---- A check or a read of a file, and the write it decides (#2034) ----

    /** {@return where the run is now, for a check about to be made, or 0 when nobody asks} */
    private static long moment() {
        FileCheckThenActDetector detector = AsyncTestContext.currentFileCheckThenActDetector();
        return detector == null ? 0 : detector.moment();
    }

    private static <T> T read(Path path, T content) {
        FileCheckThenActDetector detector = AsyncTestContext.currentFileCheckThenActDetector();
        if (detector != null) {
            detector.recordRead(path);
        }
        return content;
    }

    private static boolean checked(@Nullable Path path, long before, boolean exists) {
        FileCheckThenActDetector detector = AsyncTestContext.currentFileCheckThenActDetector();
        if (detector != null && !exists) {
            detector.recordObservedAbsent(path, before);
        }
        return exists;
    }

    /** A call that writes a file. */
    private interface Write<T> {
        T make() throws IOException;
    }

    private static <T> T write(Path path, OpenOption[] options, Write<T> call) throws IOException {
        List<OpenOption> chosen = List.of(options);
        return write(path, true, !chosen.contains(StandardOpenOption.CREATE_NEW)
                && !chosen.contains(StandardOpenOption.APPEND), call);
    }

    private static <T> T write(Path path, boolean inPlace, boolean replaces, Write<T> call) throws IOException {
        FileCheckThenActDetector detector = AsyncTestContext.currentFileCheckThenActDetector();
        if (detector == null) {
            return call.make();
        }
        long start = detector.moment();
        boolean done = false;
        try {
            T made = call.make();
            done = true;
            return made;
        } finally {
            detector.recordObservedWrite(path, start, inPlace, replaces, done);
        }
    }

    /** Weaves {@code Files.exists(Path, LinkOption[])}. */
    public static boolean filesExists(Path path, LinkOption... options) {
        long before = moment();
        return checked(path, before, Files.exists(path, options));
    }

    /** Weaves {@code Files.notExists(Path, LinkOption[])}. */
    public static boolean filesNotExists(Path path, LinkOption... options) {
        long before = moment();
        return !checked(path, before, !Files.notExists(path, options));
    }

    /** Weaves {@code File.exists()}. */
    public static boolean fileExists(File file) {
        long before = moment();
        boolean exists = file.exists();
        if (!exists && before > 0) {
            try {
                checked(file.toPath(), before, false);
            } catch (RuntimeException e) { // NOPMD - a name no Path can hold, or a File whose toPath() throws
                return false;
            }
        }
        return exists;
    }

    /** Weaves {@code Files.copy(InputStream, Path, CopyOption[])}. */
    public static long filesCopy(InputStream in, Path target, CopyOption... options) throws IOException {
        return write(target, true, List.of(options).contains(StandardCopyOption.REPLACE_EXISTING),
                () -> Files.copy(in, target, options));
    }

    /** Weaves {@code Files.copy(Path, Path, CopyOption[])}. */
    public static Path filesCopy(Path source, Path target, CopyOption... options) throws IOException {
        return write(target, true, List.of(options).contains(StandardCopyOption.REPLACE_EXISTING),
                () -> Files.copy(source, target, options));
    }

    /** Weaves {@code Files.copy(Path, OutputStream)}, which reads the file. */
    public static long filesCopy(Path source, OutputStream out) throws IOException {
        return read(source, Files.copy(source, out));
    }

    /** Weaves {@code Files.move(Path, Path, CopyOption[])}. */
    public static Path filesMove(Path source, Path target, CopyOption... options) throws IOException {
        List<CopyOption> chosen = List.of(options);
        return write(target, false, chosen.contains(StandardCopyOption.REPLACE_EXISTING)
                || chosen.contains(StandardCopyOption.ATOMIC_MOVE), () -> Files.move(source, target, options));
    }

    /** Weaves {@code Files.newOutputStream(Path, OpenOption[])}, which empties the file when it opens it. */
    public static OutputStream filesNewOutputStream(Path path, OpenOption... options) throws IOException {
        return write(path, options, () -> Files.newOutputStream(path, options));
    }

    /** Weaves {@code Files.newBufferedWriter(Path, OpenOption[])}. */
    public static BufferedWriter filesNewBufferedWriter(Path path, OpenOption... options) throws IOException {
        return write(path, options, () -> Files.newBufferedWriter(path, options));
    }

    /** Weaves {@code Files.newBufferedWriter(Path, Charset, OpenOption[])}. */
    public static BufferedWriter filesNewBufferedWriter(Path path, Charset charset, OpenOption... options)
            throws IOException {
        return write(path, options, () -> Files.newBufferedWriter(path, charset, options));
    }

    /**
     * Weaves {@code Files.newInputStream(Path, OpenOption[])} (#2238): the read counts where the stream
     * is first read, not where it opens, since code may open it before taking the lock that guards
     * its reads (#2247).
     */
    public static InputStream filesNewInputStream(Path path, OpenOption... options) throws IOException {
        InputStream in = Files.newInputStream(path, options);
        FileCheckThenActDetector detector = AsyncTestContext.currentFileCheckThenActDetector();
        if (detector == null) {
            return in;
        }
        // Only the default file system's own stream is wrapped: another provider's class is left as the
        // caller may expect it, and its read counts at the open, as before (#2247 review).
        return realIo(in) ? new ReadWhereRead(in, detector, path) : read(path, in);
    }

    /** Weaves {@code Files.newBufferedReader(Path)}: built as the JDK builds it, on a stream read where read. */
    public static BufferedReader filesNewBufferedReader(Path path) throws IOException {
        return filesNewBufferedReader(path, StandardCharsets.UTF_8);
    }

    /** Weaves {@code Files.newBufferedReader(Path, Charset)}: built as the JDK builds it, on a stream read where read. */
    public static BufferedReader filesNewBufferedReader(Path path, Charset charset) throws IOException {
        FileCheckThenActDetector detector = AsyncTestContext.currentFileCheckThenActDetector();
        if (detector == null) {
            return Files.newBufferedReader(path, charset);
        }
        CharsetDecoder decoder = charset.newDecoder();
        return new BufferedReader(new InputStreamReader(filesNewInputStream(path), decoder));
    }

    /**
     * A default file system stream that tells {@link FileCheckThenActDetector} it was read once its
     * first read returned, on the thread that read it (#2247). Every read delegates, so the stream
     * behaves as the one it wraps; one that is never read, or whose reads all threw, records nothing.
     * Only the first read counts: a header read before a lock and the rest inside it are judged from
     * the header, and another thread reading on is not recorded. Both are misses, never a finding.
     */
    private static final class ReadWhereRead extends FilterInputStream {
        private final FileCheckThenActDetector detector;
        private final Path path;
        private volatile boolean counted;

        ReadWhereRead(InputStream in, FileCheckThenActDetector detector, Path path) {
            super(in);
            this.detector = detector;
            this.path = path;
        }

        private void reading() {
            if (!counted) {
                counted = true;
                detector.recordRead(path);
            }
        }

        // Each records after the call returned, as every other read hook does: a write that
        // overlapped the read may be what it saw.
        @Override
        public int read() throws IOException {
            int b = in.read();
            reading();
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = in.read(b, off, len);
            reading();
            return n;
        }

        @Override
        public byte[] readAllBytes() throws IOException {
            byte[] all = in.readAllBytes();
            reading();
            return all;
        }

        @Override
        public byte[] readNBytes(int len) throws IOException {
            byte[] some = in.readNBytes(len);
            reading();
            return some;
        }

        @Override
        public int readNBytes(byte[] b, int off, int len) throws IOException {
            int n = in.readNBytes(b, off, len);
            reading();
            return n;
        }

        @Override
        public long transferTo(OutputStream out) throws IOException {
            long n = in.transferTo(out);
            reading();
            return n;
        }
    }

    /** Weaves {@code Files.lines(Path)}. */
    public static Stream<String> filesLines(Path path) throws IOException {
        return read(path, Files.lines(path));
    }

    /** Weaves {@code Files.lines(Path, Charset)}. */
    public static Stream<String> filesLines(Path path, Charset charset) throws IOException {
        return read(path, Files.lines(path, charset));
    }

    /** Weaves {@code FileChannel.open(Path, OpenOption[])}. */
    public static FileChannel fileChannelOpen(Path path, OpenOption... options) throws IOException {
        return open(path, List.of(options), () -> FileChannel.open(path, options));
    }

    /** Weaves {@code FileChannel.open(Path, Set, FileAttribute[])}. */
    public static FileChannel fileChannelOpen(Path path, Set<? extends OpenOption> options,
                                              FileAttribute<?>... attributes) throws IOException {
        return open(path, options, () -> FileChannel.open(path, options, attributes));
    }

    /**
     * Opens a channel, which is a write of the file only where it empties or claims it. Any other open
     * changes nothing, and code has to open a file before it can lock it and then check (#2238).
     */
    private static FileChannel open(Path path, Collection<? extends OpenOption> options, Write<FileChannel> call)
            throws IOException {
        boolean claims = options.contains(StandardOpenOption.CREATE_NEW);
        if (!options.contains(StandardOpenOption.WRITE)
                || (!claims && !options.contains(StandardOpenOption.TRUNCATE_EXISTING))) {
            return call.make();
        }
        return write(path, true, !claims, call);
    }

    /**
     * What a {@code java.io} constructor is about to do to a file.
     *
     * @param path   the file, {@code null} where the name is none a {@code Path} can hold
     * @param start  the moment before the constructor ran; 0 for a read
     * @param writes whether it empties or appends to the file, rather than reading it
     * @param append whether it keeps what is there
     */
    private record Opening(@Nullable Path path, long start, boolean writes, boolean append, boolean wasEmpty) {
    }

    private static final Opening APPENDING = new Opening(null, 0, true, true, false);

    /**
     * The calling thread's last constructor that opened an empty file to write it: if the thread locks
     * that file next, the open was the lock-file idiom, which loses nothing (#2242 review). Replaced by
     * the next constructor, and taken by the next {@code FileChannel} lock.
     */
    private static final ThreadLocal<Emptied> EMPTIED = new ThreadLocal<>();

    /** A recorded open that lost nothing, and the detector of the run that recorded it. */
    private record Emptied(FileCheckThenActDetector detector, Path path, long start) {
    }

    /**
     * The constructor the calling thread is about to run. Set immediately before it and taken
     * immediately after; one that threw leaves its entry for the next to replace.
     */
    private static final ThreadLocal<Opening> OPENING = new ThreadLocal<>();

    /** Inserted before {@link #fileOpeningToWrite}, with the constructor's {@code append} argument (#2238). */
    public static void fileAppending(boolean append) {
        if (append && AsyncTestContext.currentFileCheckThenActDetector() != null) {
            OPENING.set(APPENDING);
        }
    }

    /**
     * Inserted before a {@code FileOutputStream}, {@code FileWriter}, {@code PrintStream} or
     * {@code PrintWriter} constructor that opens a file (#2238).
     *
     * @param fileOrName the {@code File} or file name it was given
     */
    public static void fileOpeningToWrite(@Nullable Object fileOrName) {
        long start = moment();
        if (start > 0) {
            boolean append = APPENDING.equals(OPENING.get());
            Path path = pathOf(fileOrName);
            OPENING.set(new Opening(path, start, true, append, !append && losesNothing(path)));
        }
    }

    /**
     * {@return whether opening {@code path} to write it would lose nothing}: it is not there, or is a
     * file that holds nothing. Code that only opens such a file to lock it writes nothing (#2242 review).
     * A file still being written by the thread that created it is empty too, so this alone decides
     * nothing: {@link #lockingAfterAnOpen} does, when the same thread locks the file next.
     */
    private static boolean losesNothing(@Nullable Path path) {
        if (path == null) {
            return false;
        }
        try {
            BasicFileAttributes found = Files.readAttributes(path, BasicFileAttributes.class);
            return found.isRegularFile() && found.size() == 0;
        } catch (NoSuchFileException absent) {
            return true;
        } catch (IOException | RuntimeException e) { // NOPMD - not known to lose nothing, so the open counts
            return false;
        }
    }

    /** Inserted before a {@code FileInputStream} or {@code FileReader} constructor that opens a file (#2238). */
    public static void fileOpeningToRead(@Nullable Object fileOrName) {
        if (AsyncTestContext.currentFileCheckThenActDetector() != null) {
            OPENING.set(new Opening(pathOf(fileOrName), 0, false, false, false));
        }
    }

    /** Inserted after either constructor: the file is open (#2238). */
    public static void fileOpened() {
        FileCheckThenActDetector detector = AsyncTestContext.currentFileCheckThenActDetector();
        Opening opening = detector == null ? null : OPENING.get();
        if (detector == null || opening == null) {
            return;
        }
        OPENING.remove();
        EMPTIED.remove();
        if (opening.writes()) {
            detector.recordObservedWrite(opening.path(), opening.start(), true, !opening.append(), true);
            Path opened = opening.path();
            if (opening.wasEmpty() && opened != null) {
                EMPTIED.set(new Emptied(detector, opened, opening.start()));
            }
        } else {
            detector.recordRead(opening.path());
        }
    }

    private static @Nullable Path pathOf(@Nullable Object fileOrName) {
        try {
            return fileOrName instanceof File file ? file.toPath()
                    : fileOrName instanceof String name ? Path.of(name) : null;
        } catch (RuntimeException e) { // NOPMD - an invalid name, or a File whose toPath() throws: never into user code
            return null;
        }
    }

    /** Weaves {@code Files.readString(Path)}. */
    public static String filesReadString(Path path) throws IOException {
        record(path, "Files.readString");
        return read(path, Files.readString(path));
    }

    /** Weaves {@code Files.readString(Path, Charset)}. */
    public static String filesReadString(Path path, Charset charset) throws IOException {
        record(path, "Files.readString");
        return read(path, Files.readString(path, charset));
    }

    /** Weaves {@code Files.readAllBytes(Path)}. */
    public static byte[] filesReadAllBytes(Path path) throws IOException {
        record(path, "Files.readAllBytes");
        return read(path, Files.readAllBytes(path));
    }

    /** Weaves {@code Files.readAllLines(Path)}. */
    public static List<String> filesReadAllLines(Path path) throws IOException {
        record(path, "Files.readAllLines");
        return read(path, Files.readAllLines(path));
    }

    /** Weaves {@code Files.readAllLines(Path, Charset)}. */
    public static List<String> filesReadAllLines(Path path, Charset charset) throws IOException {
        record(path, "Files.readAllLines");
        return read(path, Files.readAllLines(path, charset));
    }

    /** Weaves {@code Files.write(Path, byte[], OpenOption[])}. */
    public static Path filesWrite(Path path, byte[] bytes, OpenOption... options) throws IOException {
        record(path, "Files.write");
        return write(path, options, () -> Files.write(path, bytes, options));
    }

    /** Weaves {@code Files.write(Path, Iterable, OpenOption[])}. */
    public static Path filesWrite(Path path, Iterable<? extends CharSequence> lines, OpenOption... options) throws IOException {
        record(path, "Files.write");
        return write(path, options, () -> Files.write(path, lines, options));
    }

    /** Weaves {@code Files.write(Path, Iterable, Charset, OpenOption[])}. */
    public static Path filesWrite(Path path, Iterable<? extends CharSequence> lines, Charset charset, OpenOption... options) throws IOException {
        record(path, "Files.write");
        return write(path, options, () -> Files.write(path, lines, charset, options));
    }

    /** Weaves {@code Files.writeString(Path, CharSequence, OpenOption[])}. */
    public static Path filesWriteString(Path path, CharSequence text, OpenOption... options) throws IOException {
        record(path, "Files.writeString");
        return write(path, options, () -> Files.writeString(path, text, options));
    }

    /** Weaves {@code Files.writeString(Path, CharSequence, Charset, OpenOption[])}. */
    public static Path filesWriteString(Path path, CharSequence text, Charset charset, OpenOption... options) throws IOException {
        record(path, "Files.writeString");
        return write(path, options, () -> Files.writeString(path, text, charset, options));
    }

    /** Weaves {@code InetAddress.getByName(String)}. */
    public static InetAddress inetGetByName(@Nullable String host) throws UnknownHostException {
        if (!literal(host)) {
            record(host, "InetAddress.getByName");
        }
        return InetAddress.getByName(host);
    }

    /** Weaves {@code InetAddress.getAllByName(String)}. */
    public static InetAddress[] inetGetAllByName(@Nullable String host) throws UnknownHostException {
        if (!literal(host)) {
            record(host, "InetAddress.getAllByName");
        }
        return InetAddress.getAllByName(host);
    }

    /** Weaves {@code InetAddress.getLocalHost()}. */
    public static InetAddress inetGetLocalHost() throws UnknownHostException {
        record(null, "InetAddress.getLocalHost");
        return InetAddress.getLocalHost();
    }

    /** Weaves {@code HttpClient.send(HttpRequest, HttpResponse.BodyHandler)}. */
    public static <T> HttpResponse<T> httpClientSend(HttpClient client, HttpRequest request,
            HttpResponse.BodyHandler<T> handler) throws IOException, InterruptedException {
        record(client, "HttpClient.send");
        return client.send(request, handler);
    }

    /** Weaves {@code Socket.connect(SocketAddress)}. */
    public static void socketConnect(Socket socket, SocketAddress endpoint) throws IOException {
        record(socket, "Socket.connect");
        socket.connect(endpoint);
    }

    /** Weaves {@code Socket.connect(SocketAddress, int)}. */
    public static void socketConnect(Socket socket, SocketAddress endpoint, int timeout) throws IOException {
        record(socket, "Socket.connect");
        socket.connect(endpoint, timeout);
    }

    /** Weaves {@code FileChannel.read(ByteBuffer)}. */
    public static int fileChannelRead(FileChannel channel, ByteBuffer dst) throws IOException {
        record(channel, "FileChannel.read");
        return channel.read(dst);
    }

    /** Weaves {@code FileChannel.read(ByteBuffer[])}. */
    public static long fileChannelRead(FileChannel channel, ByteBuffer[] dsts) throws IOException {
        record(channel, "FileChannel.read");
        return channel.read(dsts);
    }

    /** Weaves {@code FileChannel.read(ByteBuffer[], int, int)}. */
    public static long fileChannelRead(FileChannel channel, ByteBuffer[] dsts, int offset, int length) throws IOException {
        record(channel, "FileChannel.read");
        return channel.read(dsts, offset, length);
    }

    /** Weaves {@code FileChannel.read(ByteBuffer, long)}. */
    public static int fileChannelRead(FileChannel channel, ByteBuffer dst, long position) throws IOException {
        record(channel, "FileChannel.read");
        return channel.read(dst, position);
    }

    /** Weaves {@code FileChannel.write(ByteBuffer)}. */
    public static int fileChannelWrite(FileChannel channel, ByteBuffer src) throws IOException {
        record(channel, "FileChannel.write");
        return channel.write(src);
    }

    /** Weaves {@code FileChannel.write(ByteBuffer[])}. */
    public static long fileChannelWrite(FileChannel channel, ByteBuffer[] srcs) throws IOException {
        record(channel, "FileChannel.write");
        return channel.write(srcs);
    }

    /** Weaves {@code FileChannel.write(ByteBuffer[], int, int)}. */
    public static long fileChannelWrite(FileChannel channel, ByteBuffer[] srcs, int offset, int length) throws IOException {
        record(channel, "FileChannel.write");
        return channel.write(srcs, offset, length);
    }

    /** Weaves {@code FileChannel.write(ByteBuffer, long)}. */
    public static int fileChannelWrite(FileChannel channel, ByteBuffer src, long position) throws IOException {
        record(channel, "FileChannel.write");
        return channel.write(src, position);
    }

    /** Weaves {@code FileChannel.force(boolean)}. */
    public static void fileChannelForce(FileChannel channel, boolean metaData) throws IOException {
        record(channel, "FileChannel.force");
        channel.force(metaData);
    }

    /** Weaves {@code InputStream.read()}. */
    public static int streamRead(InputStream in) throws IOException {
        if (realIo(in)) {
            record(in, "InputStream.read");
        }
        return in.read();
    }

    /** Weaves {@code InputStream.read(byte[])}. */
    public static int streamRead(InputStream in, byte[] b) throws IOException {
        if (realIo(in)) {
            record(in, "InputStream.read");
        }
        return in.read(b);
    }

    /** Weaves {@code InputStream.read(byte[], int, int)}. */
    public static int streamRead(InputStream in, byte[] b, int off, int len) throws IOException {
        if (realIo(in)) {
            record(in, "InputStream.read");
        }
        return in.read(b, off, len);
    }

    /** Weaves {@code InputStream.readAllBytes()}. */
    public static byte[] streamReadAllBytes(InputStream in) throws IOException {
        if (realIo(in)) {
            record(in, "InputStream.readAllBytes");
        }
        return in.readAllBytes();
    }

    /** Weaves {@code InputStream.readNBytes(int)}. */
    public static byte[] streamReadNBytes(InputStream in, int len) throws IOException {
        if (realIo(in)) {
            record(in, "InputStream.readNBytes");
        }
        return in.readNBytes(len);
    }

    /** Weaves {@code InputStream.readNBytes(byte[], int, int)}. */
    public static int streamReadNBytes(InputStream in, byte[] b, int off, int len) throws IOException {
        if (realIo(in)) {
            record(in, "InputStream.readNBytes");
        }
        return in.readNBytes(b, off, len);
    }

    /** Weaves {@code OutputStream.write(int)}. */
    public static void streamWrite(OutputStream out, int b) throws IOException {
        if (realIo(out)) {
            record(out, "OutputStream.write");
        }
        out.write(b);
    }

    /** Weaves {@code OutputStream.write(byte[])}. */
    public static void streamWrite(OutputStream out, byte[] b) throws IOException {
        if (realIo(out)) {
            record(out, "OutputStream.write");
        }
        out.write(b);
    }

    /** Weaves {@code OutputStream.write(byte[], int, int)}. */
    public static void streamWrite(OutputStream out, byte[] b, int off, int len) throws IOException {
        if (realIo(out)) {
            record(out, "OutputStream.write");
        }
        out.write(b, off, len);
    }

    /** Weaves {@code OutputStream.flush()}. */
    public static void streamFlush(OutputStream out) throws IOException {
        if (realIo(out)) {
            record(out, "OutputStream.flush");
        }
        out.flush();
    }

    /** Weaves {@code DataSource.getConnection()}. */
    public static Connection dataSourceGetConnection(DataSource dataSource) throws SQLException {
        record(dataSource, "DataSource.getConnection");
        return dataSource.getConnection();
    }

    /** Weaves {@code DataSource.getConnection(String, String)}. */
    public static Connection dataSourceGetConnection(DataSource dataSource, String user, String password) throws SQLException {
        record(dataSource, "DataSource.getConnection");
        return dataSource.getConnection(user, password);
    }

    /** Weaves {@code Statement.execute(String)}. */
    public static boolean statementExecute(Statement statement, String sql) throws SQLException {
        record(statement, "Statement.execute");
        return statement.execute(sql);
    }

    /** Weaves {@code Statement.execute(String, int)}. */
    public static boolean statementExecute(Statement statement, String sql, int autoGeneratedKeys) throws SQLException {
        record(statement, "Statement.execute");
        return statement.execute(sql, autoGeneratedKeys);
    }

    /** Weaves {@code Statement.execute(String, int[])}. */
    public static boolean statementExecute(Statement statement, String sql, int[] columnIndexes) throws SQLException {
        record(statement, "Statement.execute");
        return statement.execute(sql, columnIndexes);
    }

    /** Weaves {@code Statement.execute(String, String[])}. */
    public static boolean statementExecute(Statement statement, String sql, String[] columnNames) throws SQLException {
        record(statement, "Statement.execute");
        return statement.execute(sql, columnNames);
    }

    /** Weaves {@code Statement.executeQuery(String)}. */
    public static ResultSet statementExecuteQuery(Statement statement, String sql) throws SQLException {
        record(statement, "Statement.executeQuery");
        return statement.executeQuery(sql);
    }

    /** Weaves {@code Statement.executeUpdate(String)}. */
    public static int statementExecuteUpdate(Statement statement, String sql) throws SQLException {
        record(statement, "Statement.executeUpdate");
        return statement.executeUpdate(sql);
    }

    /** Weaves {@code Statement.executeUpdate(String, int)}. */
    public static int statementExecuteUpdate(Statement statement, String sql, int autoGeneratedKeys) throws SQLException {
        record(statement, "Statement.executeUpdate");
        return statement.executeUpdate(sql, autoGeneratedKeys);
    }

    /** Weaves {@code Statement.executeUpdate(String, int[])}. */
    public static int statementExecuteUpdate(Statement statement, String sql, int[] columnIndexes) throws SQLException {
        record(statement, "Statement.executeUpdate");
        return statement.executeUpdate(sql, columnIndexes);
    }

    /** Weaves {@code Statement.executeUpdate(String, String[])}. */
    public static int statementExecuteUpdate(Statement statement, String sql, String[] columnNames) throws SQLException {
        record(statement, "Statement.executeUpdate");
        return statement.executeUpdate(sql, columnNames);
    }

    /** Weaves {@code Statement.executeLargeUpdate(String)}. */
    public static long statementExecuteLargeUpdate(Statement statement, String sql) throws SQLException {
        record(statement, "Statement.executeLargeUpdate");
        return statement.executeLargeUpdate(sql);
    }

    /** Weaves {@code Statement.executeLargeUpdate(String, int)}. */
    public static long statementExecuteLargeUpdate(Statement statement, String sql, int autoGeneratedKeys) throws SQLException {
        record(statement, "Statement.executeLargeUpdate");
        return statement.executeLargeUpdate(sql, autoGeneratedKeys);
    }

    /** Weaves {@code Statement.executeLargeUpdate(String, int[])}. */
    public static long statementExecuteLargeUpdate(Statement statement, String sql, int[] columnIndexes) throws SQLException {
        record(statement, "Statement.executeLargeUpdate");
        return statement.executeLargeUpdate(sql, columnIndexes);
    }

    /** Weaves {@code Statement.executeLargeUpdate(String, String[])}. */
    public static long statementExecuteLargeUpdate(Statement statement, String sql, String[] columnNames) throws SQLException {
        record(statement, "Statement.executeLargeUpdate");
        return statement.executeLargeUpdate(sql, columnNames);
    }

    /** Weaves {@code Statement.executeBatch()}. */
    public static int[] statementExecuteBatch(Statement statement) throws SQLException {
        record(statement, "Statement.executeBatch");
        return statement.executeBatch();
    }

    /** Weaves {@code Statement.executeLargeBatch()}. */
    public static long[] statementExecuteLargeBatch(Statement statement) throws SQLException {
        record(statement, "Statement.executeLargeBatch");
        return statement.executeLargeBatch();
    }

    /** Weaves {@code PreparedStatement.execute()}. */
    public static boolean preparedExecute(PreparedStatement statement) throws SQLException {
        record(statement, "PreparedStatement.execute");
        return statement.execute();
    }

    /** Weaves {@code PreparedStatement.executeQuery()}. */
    public static ResultSet preparedExecuteQuery(PreparedStatement statement) throws SQLException {
        record(statement, "PreparedStatement.executeQuery");
        return statement.executeQuery();
    }

    /** Weaves {@code PreparedStatement.executeUpdate()}. */
    public static int preparedExecuteUpdate(PreparedStatement statement) throws SQLException {
        record(statement, "PreparedStatement.executeUpdate");
        return statement.executeUpdate();
    }

    /** Weaves {@code PreparedStatement.executeLargeUpdate()}. */
    public static long preparedExecuteLargeUpdate(PreparedStatement statement) throws SQLException {
        record(statement, "PreparedStatement.executeLargeUpdate");
        return statement.executeLargeUpdate();
    }

    // ---- Callbacks dispatched under a lock (#2184) ----

    /** Finds the class that dispatched a callback; walked only under a lock with the detector on. */
    private static final StackWalker CALLERS = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);

    /** Weaves {@code Runnable.run}. */
    public static void callbackRun(Runnable target) {
        AlienCallUnderLockDetector detector = openCallback(target, "Runnable.run");
        if (detector == null) {
            if (target instanceof FutureTask<?> task) {
                FutureTaskRuns.run(task);
            } else {
                target.run(); // from here: a task that runs another, and so on, has less of the stack to go
            }
            return;
        }
        try {
            FutureTaskRuns.runAny(target);
        } finally {
            detector.exitWovenCallback();
        }
    }

    /** Weaves {@code Callable.call}. */
    public static @Nullable Object callbackCall(Callable<Object> target) throws Exception {
        AlienCallUnderLockDetector detector = openCallback(target, "Callable.call");
        if (detector == null) {
            return target.call();
        }
        try {
            return target.call();
        } finally {
            detector.exitWovenCallback();
        }
    }

    /** Weaves {@code Supplier.get}. */
    public static @Nullable Object callbackGet(Supplier<Object> target) {
        AlienCallUnderLockDetector detector = openCallback(target, "Supplier.get");
        if (detector == null) {
            return target.get();
        }
        try {
            return target.get();
        } finally {
            detector.exitWovenCallback();
        }
    }

    /** Weaves {@code Consumer.accept}. */
    public static void callbackAccept(Consumer<Object> target, @Nullable Object value) {
        AlienCallUnderLockDetector detector = openCallback(target, "Consumer.accept");
        if (detector == null) {
            target.accept(value);
            return;
        }
        try {
            target.accept(value);
        } finally {
            detector.exitWovenCallback();
        }
    }

    /** Weaves {@code BiConsumer.accept}. */
    public static void callbackAccept(BiConsumer<Object, Object> target, @Nullable Object first, @Nullable Object second) {
        AlienCallUnderLockDetector detector = openCallback(target, "BiConsumer.accept");
        if (detector == null) {
            target.accept(first, second);
            return;
        }
        try {
            target.accept(first, second);
        } finally {
            detector.exitWovenCallback();
        }
    }

    /** Weaves {@code Function.apply}. */
    public static @Nullable Object callbackApply(Function<Object, Object> target, @Nullable Object value) {
        AlienCallUnderLockDetector detector = openCallback(target, "Function.apply");
        if (detector == null) {
            return target.apply(value);
        }
        try {
            return target.apply(value);
        } finally {
            detector.exitWovenCallback();
        }
    }

    /** Weaves {@code BiFunction.apply}. */
    public static @Nullable Object callbackApply(BiFunction<Object, Object, Object> target, @Nullable Object first, @Nullable Object second) {
        AlienCallUnderLockDetector detector = openCallback(target, "BiFunction.apply");
        if (detector == null) {
            return target.apply(first, second);
        }
        try {
            return target.apply(first, second);
        } finally {
            detector.exitWovenCallback();
        }
    }

    /** Weaves {@code Predicate.test}. */
    public static boolean callbackTest(Predicate<Object> target, @Nullable Object value) {
        AlienCallUnderLockDetector detector = openCallback(target, "Predicate.test");
        if (detector == null) {
            return target.test(value);
        }
        try {
            return target.test(value);
        } finally {
            detector.exitWovenCallback();
        }
    }

    /** Weaves {@code BiPredicate.test}. */
    public static boolean callbackTest(BiPredicate<Object, Object> target, @Nullable Object first, @Nullable Object second) {
        AlienCallUnderLockDetector detector = openCallback(target, "BiPredicate.test");
        if (detector == null) {
            return target.test(first, second);
        }
        try {
            return target.test(first, second);
        } finally {
            detector.exitWovenCallback();
        }
    }

    /**
     * Opens a callback frame when a functional-interface target is dispatched under a lock and its
     * class lies in another package than the dispatching class's: a lambda, a nested class or a task
     * class of the dispatcher's own package is the component's own code, while a listener, a supplier
     * or a function handed in from another package is alien. A nest is too narrow a boundary: Caffeine
     * runs its maintenance tasks, separate classes of its own package, under its eviction lock, and
     * they re-take that lock by design.
     * Outside any lock this costs one field read and allocates nothing.
     *
     * @param target   the receiver of the dispatch; {@code null} opens nothing
     * @param callback the interface method, for the report
     * @return the detector the frame was opened in, which the hook closes it in, or {@code null}
     */
    static @Nullable AlienCallUnderLockDetector openCallback(@Nullable Object target, String callback) {
        if (target == null || !HeldLocks.anyHeld()
                || target.getClass() == java.util.concurrent.FutureTask.class) { // NOPMD CompareObjectsWithEquals - an exact class
            // A JDK FutureTask hides whose task it runs, so the package rule below cannot tell the
            // component's own task from a foreign one: left out rather than reported (#2206 review).
            return null;
        }
        AlienCallUnderLockDetector detector = AsyncTestContext.currentAlienCallUnderLockDetector();
        Object lock = detector == null ? null : HeldLocks.topHeld();
        if (detector == null || lock == null) {
            return null;
        }
        Class<?> caller = CALLERS.walk(frames -> frames.map(StackWalker.StackFrame::getDeclaringClass)
                .filter(c -> !isHook(c)).findFirst().orElse(null));
        if (caller == null || target.getClass().getPackageName().equals(caller.getPackageName())) {
            return null;
        }
        detector.enterWovenCallback(lock, callback);
        return detector;
    }

    /**
     * Whether {@code type} is one of the library's agent hook classes, or nested in one. The walk
     * passes over them because a woven call whose own frame is hidden, as the body of a
     * {@code Runnable::run} executor is, otherwise names the hook that wove the call around it as the
     * dispatcher: Caffeine's interner runs its maintenance task that way, inside the woven
     * {@code Executor.execute}.
     */
    private static boolean isHook(Class<?> type) {
        Class<?> host = type.getNestHost();
        String name = host.getSimpleName();
        return host.getPackageName().equals(AgentIoHooks.class.getPackageName())
                && name.startsWith("Agent") && name.endsWith("Hooks");
    }

    // ---- Mapped buffers (#2191) ----

    /** Set once a woven map was recorded, so buffer calls before then cost one volatile read. */
    private static volatile boolean mappedSeen;

    /** Weaves {@code FileChannel.map(MapMode, long, long)}: the mapping is recorded once it exists. */
    public static MappedByteBuffer fileChannelMap(FileChannel channel, FileChannel.MapMode mode, long position,
            long size) throws IOException {
        MappedByteBuffer mapping = channel.map(mode, position, size);
        MappedByteBufferLifecycleRaceDetector detector = AsyncTestContext.currentMappedByteBufferLifecycleRaceDetector();
        if (detector != null) {
            Path file = FileChannelPaths.of(channel);
            if (file != null) {
                mappedSeen = true;
                detector.recordMapped(file, mapping, position);
            }
        }
        return mapping;
    }

    /** Weaves {@code FileChannel.truncate(long)}: recorded before the call, which may fault a reader. */
    public static FileChannel fileChannelTruncate(FileChannel channel, long size) throws IOException {
        if (mappedSeen) {
            MappedByteBufferLifecycleRaceDetector detector =
                    AsyncTestContext.currentMappedByteBufferLifecycleRaceDetector();
            Path file = detector == null ? null : FileChannelPaths.of(channel);
            if (detector != null && file != null) {
                detector.recordTruncate(file, size);
            }
        }
        return channel.truncate(size);
    }

    /** Weaves {@code ByteBuffer.slice()}: the view starts at the parent's position. */
    public static ByteBuffer byteBufferSlice(ByteBuffer parent) {
        int offset = parent.position();
        ByteBuffer view = parent.slice();
        mappedView(parent, view, offset);
        return view;
    }

    /** Weaves {@code ByteBuffer.slice(int, int)}. */
    public static ByteBuffer byteBufferSlice(ByteBuffer parent, int index, int length) {
        ByteBuffer view = parent.slice(index, length);
        mappedView(parent, view, index);
        return view;
    }

    /** Weaves {@code ByteBuffer.duplicate()}. */
    public static ByteBuffer byteBufferDuplicate(ByteBuffer parent) {
        ByteBuffer view = parent.duplicate();
        mappedView(parent, view, 0);
        return view;
    }

    /** Weaves {@code ByteBuffer.asReadOnlyBuffer()}. */
    public static ByteBuffer byteBufferAsReadOnly(ByteBuffer parent) {
        ByteBuffer view = parent.asReadOnlyBuffer();
        mappedView(parent, view, 0);
        return view;
    }

    /** Weaves {@code MappedByteBuffer.slice()}, which a call site typed as the mapping links to. */
    public static MappedByteBuffer mappedSlice(MappedByteBuffer parent) {
        int offset = parent.position();
        MappedByteBuffer view = parent.slice();
        mappedView(parent, view, offset);
        return view;
    }

    /** Weaves {@code MappedByteBuffer.slice(int, int)}. */
    public static MappedByteBuffer mappedSlice(MappedByteBuffer parent, int index, int length) {
        MappedByteBuffer view = parent.slice(index, length);
        mappedView(parent, view, index);
        return view;
    }

    /** Weaves {@code MappedByteBuffer.duplicate()}. */
    public static MappedByteBuffer mappedDuplicate(MappedByteBuffer parent) {
        MappedByteBuffer view = parent.duplicate();
        mappedView(parent, view, 0);
        return view;
    }

    /** Weaves {@code MappedByteBuffer.force()}, which reads the mapping to write it back. */
    public static MappedByteBuffer mappedForce(MappedByteBuffer mapping) {
        mappedAccess(mapping);
        return mapping.force();
    }

    /** Weaves {@code MappedByteBuffer.force(int, int)}. */
    public static MappedByteBuffer mappedForce(MappedByteBuffer mapping, int index, int length) {
        mappedAccess(mapping);
        return mapping.force(index, length);
    }

    /** Weaves the absolute {@code ByteBuffer.get(int)}. */
    public static byte bufferGet(ByteBuffer buffer, int index) {
        mappedAccess(buffer);
        return buffer.get(index);
    }

    /** Weaves the absolute {@code ByteBuffer.put(int, byte)}. */
    public static ByteBuffer bufferPut(ByteBuffer buffer, int index, byte value) {
        mappedAccess(buffer);
        return buffer.put(index, value);
    }

    /** Weaves the absolute {@code ByteBuffer.getInt(int)}. */
    public static int bufferGetInt(ByteBuffer buffer, int index) {
        mappedAccess(buffer);
        return buffer.getInt(index);
    }

    /** Weaves the absolute {@code ByteBuffer.putInt(int, int)}. */
    public static ByteBuffer bufferPutInt(ByteBuffer buffer, int index, int value) {
        mappedAccess(buffer);
        return buffer.putInt(index, value);
    }

    /** Weaves the absolute {@code ByteBuffer.getLong(int)}. */
    public static long bufferGetLong(ByteBuffer buffer, int index) {
        mappedAccess(buffer);
        return buffer.getLong(index);
    }

    /** Weaves the absolute {@code ByteBuffer.putLong(int, long)}. */
    public static ByteBuffer bufferPutLong(ByteBuffer buffer, int index, long value) {
        mappedAccess(buffer);
        return buffer.putLong(index, value);
    }

    /** Weaves the relative {@code ByteBuffer.getShort()}. */
    public static short bufferGetShort(ByteBuffer buffer) {
        mappedAccess(buffer);
        return buffer.getShort();
    }

    /** Weaves the absolute {@code ByteBuffer.getShort(int)}. */
    public static short bufferGetShort(ByteBuffer buffer, int index) {
        mappedAccess(buffer);
        return buffer.getShort(index);
    }

    /** Weaves the relative {@code ByteBuffer.putShort(short)}. */
    public static ByteBuffer bufferPutShort(ByteBuffer buffer, short value) {
        mappedAccess(buffer);
        return buffer.putShort(value);
    }

    /** Weaves the absolute {@code ByteBuffer.putShort(int, short)}. */
    public static ByteBuffer bufferPutShort(ByteBuffer buffer, int index, short value) {
        mappedAccess(buffer);
        return buffer.putShort(index, value);
    }

    /** Weaves the relative {@code ByteBuffer.getChar()}. */
    public static char bufferGetChar(ByteBuffer buffer) {
        mappedAccess(buffer);
        return buffer.getChar();
    }

    /** Weaves the absolute {@code ByteBuffer.getChar(int)}. */
    public static char bufferGetChar(ByteBuffer buffer, int index) {
        mappedAccess(buffer);
        return buffer.getChar(index);
    }

    /** Weaves the relative {@code ByteBuffer.putChar(char)}. */
    public static ByteBuffer bufferPutChar(ByteBuffer buffer, char value) {
        mappedAccess(buffer);
        return buffer.putChar(value);
    }

    /** Weaves the absolute {@code ByteBuffer.putChar(int, char)}. */
    public static ByteBuffer bufferPutChar(ByteBuffer buffer, int index, char value) {
        mappedAccess(buffer);
        return buffer.putChar(index, value);
    }

    /** Weaves the relative {@code ByteBuffer.getFloat()}. */
    public static float bufferGetFloat(ByteBuffer buffer) {
        mappedAccess(buffer);
        return buffer.getFloat();
    }

    /** Weaves the absolute {@code ByteBuffer.getFloat(int)}. */
    public static float bufferGetFloat(ByteBuffer buffer, int index) {
        mappedAccess(buffer);
        return buffer.getFloat(index);
    }

    /** Weaves the relative {@code ByteBuffer.putFloat(float)}. */
    public static ByteBuffer bufferPutFloat(ByteBuffer buffer, float value) {
        mappedAccess(buffer);
        return buffer.putFloat(value);
    }

    /** Weaves the absolute {@code ByteBuffer.putFloat(int, float)}. */
    public static ByteBuffer bufferPutFloat(ByteBuffer buffer, int index, float value) {
        mappedAccess(buffer);
        return buffer.putFloat(index, value);
    }

    /** Weaves the relative {@code ByteBuffer.getDouble()}. */
    public static double bufferGetDouble(ByteBuffer buffer) {
        mappedAccess(buffer);
        return buffer.getDouble();
    }

    /** Weaves the absolute {@code ByteBuffer.getDouble(int)}. */
    public static double bufferGetDouble(ByteBuffer buffer, int index) {
        mappedAccess(buffer);
        return buffer.getDouble(index);
    }

    /** Weaves the relative {@code ByteBuffer.putDouble(double)}. */
    public static ByteBuffer bufferPutDouble(ByteBuffer buffer, double value) {
        mappedAccess(buffer);
        return buffer.putDouble(value);
    }

    /** Weaves the absolute {@code ByteBuffer.putDouble(int, double)}. */
    public static ByteBuffer bufferPutDouble(ByteBuffer buffer, int index, double value) {
        mappedAccess(buffer);
        return buffer.putDouble(index, value);
    }

    /**
     * Weaves {@code sun.misc.Unsafe.invokeCleaner(ByteBuffer)}, the unmap storage engines call:
     * recorded before the cleaner runs, since a use it races is the finding. An unmap made through a
     * {@code MethodHandle}, as netty and kafka make it, has no call site to weave.
     */
    @SuppressWarnings("removal")
    public static void unsafeInvokeCleaner(sun.misc.Unsafe unsafe, ByteBuffer buffer) {
        if (mappedSeen) {
            MappedByteBufferLifecycleRaceDetector detector =
                    AsyncTestContext.currentMappedByteBufferLifecycleRaceDetector();
            if (detector != null) {
                detector.recordWovenUnmap(buffer);
            }
        }
        unsafe.invokeCleaner(buffer);
    }

    /**
     * Hands a woven {@code ByteBuffer} call to the mapped-buffer detector, which records it only for a
     * buffer it tracks; before any woven map this is one volatile read, and a buffer the detector
     * does not track allocates nothing.
     *
     * @param buffer the buffer about to be read or written
     */
    static void mappedAccess(ByteBuffer buffer) {
        if (!mappedSeen) {
            return;
        }
        MappedByteBufferLifecycleRaceDetector detector = AsyncTestContext.currentMappedByteBufferLifecycleRaceDetector();
        if (detector != null) {
            detector.recordWovenAccess(buffer);
        }
    }

    private static void mappedView(ByteBuffer parent, ByteBuffer view, long offset) {
        if (!mappedSeen) {
            return;
        }
        MappedByteBufferLifecycleRaceDetector detector = AsyncTestContext.currentMappedByteBufferLifecycleRaceDetector();
        if (detector != null) {
            detector.recordView(parent, view, offset);
        }
    }

    // ---- Asynchronous channels (#2190) ----

    /** Weaves {@code AsynchronousByteChannel.read(ByteBuffer)}. */
    public static Future<Integer> asyncRead(AsynchronousByteChannel channel, ByteBuffer dst) {
        NioAsyncChannelConcurrencyDetector detector = AsyncTestContext.currentNioAsyncChannelConcurrencyDetector();
        AsyncChannelOps.submit(detector, channel, false, dst);
        Future<Integer> future = channel.read(dst);
        AsyncChannelOps.track(detector, channel, dst, future);
        return future;
    }

    /** Weaves {@code AsynchronousByteChannel.read(ByteBuffer, Object, CompletionHandler)}. */
    public static <A> void asyncRead(AsynchronousByteChannel channel, ByteBuffer dst, A attachment,
            CompletionHandler<Integer, ? super A> handler) {
        NioAsyncChannelConcurrencyDetector detector = AsyncTestContext.currentNioAsyncChannelConcurrencyDetector();
        AsyncChannelOps.submit(detector, channel, false, dst);
        channel.read(dst, attachment, AsyncChannelOps.completing(detector, channel, dst, handler));
    }

    /** Weaves {@code AsynchronousByteChannel.write(ByteBuffer)}. */
    public static Future<Integer> asyncWrite(AsynchronousByteChannel channel, ByteBuffer src) {
        NioAsyncChannelConcurrencyDetector detector = AsyncTestContext.currentNioAsyncChannelConcurrencyDetector();
        AsyncChannelOps.submit(detector, channel, true, src);
        Future<Integer> future = channel.write(src);
        AsyncChannelOps.track(detector, channel, src, future);
        return future;
    }

    /** Weaves {@code AsynchronousByteChannel.write(ByteBuffer, Object, CompletionHandler)}. */
    public static <A> void asyncWrite(AsynchronousByteChannel channel, ByteBuffer src, A attachment,
            CompletionHandler<Integer, ? super A> handler) {
        NioAsyncChannelConcurrencyDetector detector = AsyncTestContext.currentNioAsyncChannelConcurrencyDetector();
        AsyncChannelOps.submit(detector, channel, true, src);
        channel.write(src, attachment, AsyncChannelOps.completing(detector, channel, src, handler));
    }

    /** Weaves {@code AsynchronousSocketChannel.read(ByteBuffer, long, TimeUnit, Object, CompletionHandler)}. */
    public static <A> void asyncRead(AsynchronousSocketChannel channel, ByteBuffer dst, long timeout, TimeUnit unit,
            A attachment, CompletionHandler<Integer, ? super A> handler) {
        NioAsyncChannelConcurrencyDetector detector = AsyncTestContext.currentNioAsyncChannelConcurrencyDetector();
        AsyncChannelOps.submit(detector, channel, false, dst);
        channel.read(dst, timeout, unit, attachment, AsyncChannelOps.completing(detector, channel, dst, handler));
    }

    /**
     * Weaves the scattering {@code AsynchronousSocketChannel.read}: the operation is keyed by its first
     * buffer, so a second read is caught while one is pending and the first buffer is watched.
     */
    public static <A> void asyncRead(AsynchronousSocketChannel channel, ByteBuffer[] dsts, int offset, int length,
            long timeout, TimeUnit unit, A attachment, CompletionHandler<Long, ? super A> handler) {
        NioAsyncChannelConcurrencyDetector detector = AsyncTestContext.currentNioAsyncChannelConcurrencyDetector();
        ByteBuffer first = firstOf(dsts, offset, length);
        AsyncChannelOps.submit(detector, channel, false, first);
        channel.read(dsts, offset, length, timeout, unit, attachment,
                AsyncChannelOps.completing(detector, channel, first, handler));
    }

    /** Weaves {@code AsynchronousSocketChannel.write(ByteBuffer, long, TimeUnit, Object, CompletionHandler)}. */
    public static <A> void asyncWrite(AsynchronousSocketChannel channel, ByteBuffer src, long timeout, TimeUnit unit,
            A attachment, CompletionHandler<Integer, ? super A> handler) {
        NioAsyncChannelConcurrencyDetector detector = AsyncTestContext.currentNioAsyncChannelConcurrencyDetector();
        AsyncChannelOps.submit(detector, channel, true, src);
        channel.write(src, timeout, unit, attachment, AsyncChannelOps.completing(detector, channel, src, handler));
    }

    /** Weaves the gathering {@code AsynchronousSocketChannel.write}, keyed by its first buffer. */
    public static <A> void asyncWrite(AsynchronousSocketChannel channel, ByteBuffer[] srcs, int offset, int length,
            long timeout, TimeUnit unit, A attachment, CompletionHandler<Long, ? super A> handler) {
        NioAsyncChannelConcurrencyDetector detector = AsyncTestContext.currentNioAsyncChannelConcurrencyDetector();
        ByteBuffer first = firstOf(srcs, offset, length);
        AsyncChannelOps.submit(detector, channel, true, first);
        channel.write(srcs, offset, length, timeout, unit, attachment,
                AsyncChannelOps.completing(detector, channel, first, handler));
    }

    /** Weaves {@code AsynchronousFileChannel.read(ByteBuffer, long)}. */
    public static Future<Integer> asyncFileRead(AsynchronousFileChannel channel, ByteBuffer dst, long position) {
        NioAsyncChannelConcurrencyDetector detector = AsyncTestContext.currentNioAsyncChannelConcurrencyDetector();
        AsyncChannelOps.submit(detector, channel, false, dst);
        Future<Integer> future = channel.read(dst, position);
        AsyncChannelOps.track(detector, channel, dst, future);
        return future;
    }

    /** Weaves {@code AsynchronousFileChannel.read(ByteBuffer, long, Object, CompletionHandler)}. */
    public static <A> void asyncFileRead(AsynchronousFileChannel channel, ByteBuffer dst, long position,
            A attachment, CompletionHandler<Integer, ? super A> handler) {
        NioAsyncChannelConcurrencyDetector detector = AsyncTestContext.currentNioAsyncChannelConcurrencyDetector();
        AsyncChannelOps.submit(detector, channel, false, dst);
        channel.read(dst, position, attachment, AsyncChannelOps.completing(detector, channel, dst, handler));
    }

    /** Weaves {@code AsynchronousFileChannel.write(ByteBuffer, long)}. */
    public static Future<Integer> asyncFileWrite(AsynchronousFileChannel channel, ByteBuffer src, long position) {
        NioAsyncChannelConcurrencyDetector detector = AsyncTestContext.currentNioAsyncChannelConcurrencyDetector();
        AsyncChannelOps.submit(detector, channel, true, src);
        Future<Integer> future = channel.write(src, position);
        AsyncChannelOps.track(detector, channel, src, future);
        return future;
    }

    /** Weaves {@code AsynchronousFileChannel.write(ByteBuffer, long, Object, CompletionHandler)}. */
    public static <A> void asyncFileWrite(AsynchronousFileChannel channel, ByteBuffer src, long position,
            A attachment, CompletionHandler<Integer, ? super A> handler) {
        NioAsyncChannelConcurrencyDetector detector = AsyncTestContext.currentNioAsyncChannelConcurrencyDetector();
        AsyncChannelOps.submit(detector, channel, true, src);
        channel.write(src, position, attachment, AsyncChannelOps.completing(detector, channel, src, handler));
    }

    /** Weaves {@code AsynchronousChannelGroup.withFixedThreadPool(int, ThreadFactory)}. */
    public static AsynchronousChannelGroup groupWithFixedThreadPool(int threads, ThreadFactory factory)
            throws IOException {
        return groupCreated(AsynchronousChannelGroup.withFixedThreadPool(threads, factory));
    }

    /** Weaves {@code AsynchronousChannelGroup.withCachedThreadPool(ExecutorService, int)}. */
    public static AsynchronousChannelGroup groupWithCachedThreadPool(ExecutorService executor, int initialSize)
            throws IOException {
        return groupCreated(AsynchronousChannelGroup.withCachedThreadPool(executor, initialSize));
    }

    /** Weaves {@code AsynchronousChannelGroup.withThreadPool(ExecutorService)}. */
    public static AsynchronousChannelGroup groupWithThreadPool(ExecutorService executor) throws IOException {
        return groupCreated(AsynchronousChannelGroup.withThreadPool(executor));
    }

    /**
     * Hands a woven {@code ByteBuffer} call to the asynchronous channel detector, which reports it
     * when an operation still owns the buffer. Before any asynchronous operation was woven this is
     * one volatile read.
     *
     * @param buffer the buffer about to be read or changed
     */
    static void asyncBufferAccess(ByteBuffer buffer) {
        if (!AsyncChannelOps.seen()) {
            return;
        }
        AsyncChannelOps.sweep();
        NioAsyncChannelConcurrencyDetector detector = AsyncTestContext.currentNioAsyncChannelConcurrencyDetector();
        if (detector != null) {
            detector.recordBufferAccess(buffer);
        }
    }

    private static AsynchronousChannelGroup groupCreated(AsynchronousChannelGroup group) {
        NioAsyncChannelConcurrencyDetector detector = AsyncTestContext.currentNioAsyncChannelConcurrencyDetector();
        if (detector != null) {
            detector.recordGroupCreated(group);
        }
        return group;
    }

    private static @Nullable ByteBuffer firstOf(ByteBuffer[] buffers, int offset, int length) {
        return length > 0 && offset >= 0 && offset < buffers.length ? buffers[offset] : null;
    }

    /** Weaves {@code Selector.open()}: the selector is recorded once it exists. */
    public static Selector selectorOpen() throws IOException {
        Selector selector = Selector.open();
        NioSelectorConcurrencyDetector detector = AsyncTestContext.currentNioSelectorConcurrencyDetector();
        if (detector != null) {
            detector.recordOpened(selector);
        }
        return selector;
    }

    /** Weaves {@code Selector.select()}. */
    public static int selectorSelect(Selector selector) throws IOException {
        recordSelect(selector);
        return selector.select();
    }

    /** Weaves {@code Selector.select(long)}. */
    public static int selectorSelect(Selector selector, long timeout) throws IOException {
        recordSelect(selector);
        return selector.select(timeout);
    }

    /** Weaves {@code Selector.select(Consumer)}. */
    public static int selectorSelect(Selector selector, Consumer<SelectionKey> action)
            throws IOException {
        recordSelect(selector);
        return selector.select(action);
    }

    /** Weaves {@code Selector.select(Consumer, long)}. */
    public static int selectorSelect(Selector selector, Consumer<SelectionKey> action,
            long timeout) throws IOException {
        recordSelect(selector);
        return selector.select(action, timeout);
    }

    /** Weaves {@code Selector.selectNow()}. */
    public static int selectorSelectNow(Selector selector) throws IOException {
        recordSelect(selector);
        return selector.selectNow();
    }

    /** Weaves {@code Selector.selectNow(Consumer)}. */
    public static int selectorSelectNow(Selector selector, Consumer<SelectionKey> action)
            throws IOException {
        recordSelect(selector);
        return selector.selectNow(action);
    }

    /** Weaves {@code Selector.selectedKeys()}. */
    public static Set<SelectionKey> selectorSelectedKeys(Selector selector) {
        NioSelectorConcurrencyDetector detector = AsyncTestContext.currentNioSelectorConcurrencyDetector();
        if (detector != null) {
            detector.recordKeySetAccess(selector);
        }
        return selector.selectedKeys();
    }

    /** Weaves {@code Selector.keys()}. */
    public static Set<SelectionKey> selectorKeys(Selector selector) {
        NioSelectorConcurrencyDetector detector = AsyncTestContext.currentNioSelectorConcurrencyDetector();
        if (detector != null) {
            detector.recordKeySetAccess(selector);
        }
        return selector.keys();
    }

    /** Weaves {@code Selector.wakeup()}. */
    public static Selector selectorWakeup(Selector selector) {
        Selector woken = selector.wakeup();
        NioSelectorConcurrencyDetector detector = AsyncTestContext.currentNioSelectorConcurrencyDetector();
        if (detector != null) {
            detector.recordWakeup(selector);
        }
        return woken;
    }

    /** Weaves {@code SelectableChannel.register(Selector, int)}: recorded once the key exists. */
    public static SelectionKey channelRegister(SelectableChannel channel, Selector selector, int ops)
            throws ClosedChannelException {
        SelectionKey key = channel.register(selector, ops);
        recordRegister(selector);
        return key;
    }

    /** Weaves {@code SelectableChannel.register(Selector, int, Object)}. */
    public static SelectionKey channelRegister(SelectableChannel channel, Selector selector, int ops,
            @Nullable Object attachment) throws ClosedChannelException {
        SelectionKey key = channel.register(selector, ops, attachment);
        recordRegister(selector);
        return key;
    }

    /** Weaves {@code SelectionKey.interestOps(int)}. */
    public static SelectionKey keyInterestOps(SelectionKey key, int ops) {
        SelectionKey same = key.interestOps(ops);
        recordInterestOps(key);
        return same;
    }

    /** Weaves {@code SelectionKey.interestOpsOr(int)}. */
    public static int keyInterestOpsOr(SelectionKey key, int ops) {
        int previous = key.interestOpsOr(ops);
        recordInterestOps(key);
        return previous;
    }

    /** Weaves {@code SelectionKey.interestOpsAnd(int)}. */
    public static int keyInterestOpsAnd(SelectionKey key, int ops) {
        int previous = key.interestOpsAnd(ops);
        recordInterestOps(key);
        return previous;
    }

    private static void recordSelect(Selector selector) {
        NioSelectorConcurrencyDetector detector = AsyncTestContext.currentNioSelectorConcurrencyDetector();
        if (detector != null) {
            detector.recordSelect(selector);
        }
    }

    private static void recordRegister(Selector selector) {
        NioSelectorConcurrencyDetector detector = AsyncTestContext.currentNioSelectorConcurrencyDetector();
        if (detector != null) {
            detector.recordRegister(selector);
        }
    }

    private static void recordInterestOps(SelectionKey key) {
        NioSelectorConcurrencyDetector detector = AsyncTestContext.currentNioSelectorConcurrencyDetector();
        if (detector != null) {
            detector.recordInterestOpsChange(key.selector());
        }
    }

    /**
     * Withdraws the write the calling thread's last {@code java.io} constructor recorded, when it emptied
     * a file that was empty and {@code channel} is that file's: the thread opened it to lock it, the
     * lock-file idiom, and wrote nothing anyone could lose (#2242 review). One {@code ThreadLocal} read
     * otherwise.
     */
    private static void lockingAfterAnOpen(FileChannel channel) {
        Emptied opened = EMPTIED.get();
        if (opened == null) {
            return;
        }
        EMPTIED.remove();
        // Only the run that recorded the open: a pooled thread may carry one over from an earlier run.
        if (opened.detector() != AsyncTestContext.currentFileCheckThenActDetector()) { // NOPMD CompareObjectsWithEquals - this very run
            return;
        }
        Path file = FileChannelPaths.of(channel);
        if (file != null && file.toAbsolutePath().normalize().equals(opened.path().toAbsolutePath().normalize())) {
            opened.detector().withdrawWrite(opened.path(), opened.start());
        }
    }

    /** Weaves {@code FileChannel.lock()}. */
    public static FileLock fileChannelLock(FileChannel channel) throws IOException {
        lockingAfterAnOpen(channel);
        Path file = lockAttempt(channel, 0, Long.MAX_VALUE);
        FileLock lock = channel.lock();
        lockAcquired(file, lock);
        return lock;
    }

    /** Weaves {@code FileChannel.lock(long, long, boolean)}. */
    public static FileLock fileChannelLock(FileChannel channel, long position, long size, boolean shared)
            throws IOException {
        lockingAfterAnOpen(channel);
        Path file = lockAttempt(channel, position, size);
        FileLock lock = channel.lock(position, size, shared);
        lockAcquired(file, lock);
        return lock;
    }

    /** Weaves {@code FileChannel.tryLock()}. */
    public static @Nullable FileLock fileChannelTryLock(FileChannel channel) throws IOException {
        lockingAfterAnOpen(channel);
        Path file = lockAttempt(channel, 0, Long.MAX_VALUE);
        FileLock lock = channel.tryLock();
        lockAcquired(file, lock);
        return lock;
    }

    /** Weaves {@code FileChannel.tryLock(long, long, boolean)}. */
    public static @Nullable FileLock fileChannelTryLock(FileChannel channel, long position, long size,
            boolean shared) throws IOException {
        lockingAfterAnOpen(channel);
        Path file = lockAttempt(channel, position, size);
        FileLock lock = channel.tryLock(position, size, shared);
        lockAcquired(file, lock);
        return lock;
    }

    /** Weaves {@code AsynchronousFileChannel.open(Path, OpenOption...)}, remembering the file. */
    public static AsynchronousFileChannel asyncFileChannelOpen(Path path, OpenOption... options)
            throws IOException {
        AsynchronousFileChannel channel = AsynchronousFileChannel.open(path, options);
        FileChannelPaths.opened(channel, path);
        return channel;
    }

    /** Weaves {@code AsynchronousFileChannel.open(Path, Set, ExecutorService, FileAttribute...)}. */
    public static AsynchronousFileChannel asyncFileChannelOpen(Path path, Set<? extends OpenOption> options,
            @Nullable ExecutorService executor, FileAttribute<?>... attrs) throws IOException {
        AsynchronousFileChannel channel = AsynchronousFileChannel.open(path, options, executor, attrs);
        FileChannelPaths.opened(channel, path);
        return channel;
    }

    /** Weaves {@code AsynchronousFileChannel.lock()}: the attempt only, since the lock arrives later. */
    public static Future<FileLock> asyncFileChannelLock(AsynchronousFileChannel channel) {
        asyncLockAttempt(channel, 0, Long.MAX_VALUE);
        return channel.lock();
    }

    /** Weaves {@code AsynchronousFileChannel.lock(long, long, boolean)}. */
    public static Future<FileLock> asyncFileChannelLock(AsynchronousFileChannel channel, long position,
            long size, boolean shared) {
        asyncLockAttempt(channel, position, size);
        return channel.lock(position, size, shared);
    }

    /** Weaves {@code AsynchronousFileChannel.lock(Object, CompletionHandler)}. */
    public static <A> void asyncFileChannelLock(AsynchronousFileChannel channel, A attachment,
            CompletionHandler<FileLock, ? super A> handler) {
        asyncLockAttempt(channel, 0, Long.MAX_VALUE);
        channel.lock(attachment, handler);
    }

    /** Weaves {@code AsynchronousFileChannel.lock(long, long, boolean, Object, CompletionHandler)}. */
    public static <A> void asyncFileChannelLock(AsynchronousFileChannel channel, long position, long size,
            boolean shared, A attachment, CompletionHandler<FileLock, ? super A> handler) {
        asyncLockAttempt(channel, position, size);
        channel.lock(position, size, shared, attachment, handler);
    }

    /** Weaves {@code AsynchronousFileChannel.tryLock()}. */
    public static @Nullable FileLock asyncFileChannelTryLock(AsynchronousFileChannel channel) throws IOException {
        Path file = asyncLockAttempt(channel, 0, Long.MAX_VALUE);
        FileLock lock = channel.tryLock();
        lockAcquired(file, lock);
        return lock;
    }

    /** Weaves {@code AsynchronousFileChannel.tryLock(long, long, boolean)}. */
    public static @Nullable FileLock asyncFileChannelTryLock(AsynchronousFileChannel channel, long position,
            long size, boolean shared) throws IOException {
        Path file = asyncLockAttempt(channel, position, size);
        FileLock lock = channel.tryLock(position, size, shared);
        lockAcquired(file, lock);
        return lock;
    }

    /**
     * Records a file lock attempt on {@code channel}'s file and {@return the file, or {@code null}
     * when no run hears it or the file is unknown}
     */
    private static @Nullable Path lockAttempt(FileChannel channel, long position, long size) {
        NioFileLockConcurrencyDetector detector = AsyncTestContext.currentNioFileLockConcurrencyDetector();
        if (detector == null) {
            return null;
        }
        Path file = FileChannelPaths.of(channel);
        if (file != null) {
            detector.recordLockAttempt(file, position, size);
        }
        return file;
    }

    private static @Nullable Path asyncLockAttempt(AsynchronousFileChannel channel, long position, long size) {
        NioFileLockConcurrencyDetector detector = AsyncTestContext.currentNioFileLockConcurrencyDetector();
        if (detector == null) {
            return null;
        }
        Path file = FileChannelPaths.of(channel);
        if (file != null) {
            detector.recordLockAttempt(file, position, size);
        }
        return file;
    }

    private static void lockAcquired(@Nullable Path file, @Nullable FileLock lock) {
        if (file == null || lock == null) {
            return;
        }
        NioFileLockConcurrencyDetector detector = AsyncTestContext.currentNioFileLockConcurrencyDetector();
        if (detector != null) {
            detector.recordLockAcquired(file, lock);
        }
    }

    /**
     * Hands one blocking call to the detector when the calling thread holds a lock, and to
     * {@link BlockingPlaces}, whose detectors judge it by where it is made: one that waits for another
     * host or a database inside a Cleaner action (#2233), and either kind inside the function of a
     * {@code ConcurrentHashMap} (#2325).
     *
     * @param target    what the call uses, never charged as its own lock; may be {@code null}
     * @param operation the call, for the report
     */
    static void record(@Nullable Object target, String operation) {
        if (BlockingPlaces.watched()) {
            if (waitsForAnother(target, operation)) {
                BlockingPlaces.blocking(operation);
            } else {
                BlockingPlaces.fileIo(operation);
            }
        }
        if (!HeldLocks.anyHeld()) {
            return;
        }
        AlienCallUnderLockDetector.wovenBlocking(operation);
        BlockingIoUnderLockDetector detector = AsyncTestContext.currentBlockingIoUnderLockDetector();
        if (detector != null) {
            detector.recordBlockingIo(target, operation);
        }
    }

    /**
     * {@return whether the call waits for another host or a database, rather than for a local file}
     * Releasing a file is what a Cleaner is for, and flushing or deleting one is part of it.
     */
    private static boolean waitsForAnother(@Nullable Object target, String operation) {
        if (operation.startsWith("Files.") || operation.startsWith("FileChannel.")) {
            return false;
        }
        return !(target instanceof InputStream || target instanceof OutputStream)
                || "java.net".equals(target.getClass().getPackageName());
    }

    /**
     * {@return whether {@code stream} itself reads or writes a file or a socket}
     *
     * <p>A {@code FileInputStream} or {@code FileOutputStream}, a user subclass of one included, or a
     * JDK stream from the socket and channel packages: {@code Socket.getInputStream()},
     * {@code Files.newInputStream} and {@code Channels.newInputStream} return those. Everything else
     * is either in memory or a wrapper whose source this cannot see, and records nothing.
     *
     * @param stream the receiver of a woven stream call
     */
    static boolean realIo(Object stream) {
        if (stream instanceof FileInputStream || stream instanceof FileOutputStream
                || stream instanceof ReadWhereRead) { // wraps only a default file system stream (#2247)
            return true;
        }
        String pkg = stream.getClass().getPackageName();
        return "sun.nio.ch".equals(pkg) || "java.net".equals(pkg) || "java.nio.channels".equals(pkg)
                || pkg.startsWith("sun.net.");
    }

    /**
     * {@return whether {@code host} is a numeric address or empty, which {@code InetAddress} parses
     * or answers as the loopback without a lookup}
     *
     * @param host the host argument of a woven lookup
     */
    static boolean literal(@Nullable String host) {
        if (host == null || host.isEmpty() || host.indexOf(':') >= 0) {
            return true;
        }
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            if (c != '.' && (c < '0' || c > '9')) {
                return false;
            }
        }
        return true;
    }
}
