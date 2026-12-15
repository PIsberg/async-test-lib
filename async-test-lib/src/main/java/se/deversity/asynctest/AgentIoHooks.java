package se.deversity.asynctest;

import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

import javax.sql.DataSource;

import org.jspecify.annotations.Nullable;

import se.deversity.asynctest.diagnostics.BlockingIoUnderLockDetector;
import se.deversity.asynctest.diagnostics.HeldLocks;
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
 * <p>{@code DriverManager.getConnection} is not woven: it is caller-sensitive, and called from
 * here it would look for drivers through the library's class loader instead of the caller's.
 *
 * <h2>The cost outside a lock</h2>
 *
 * <p>Every hook asks {@link HeldLocks#anyHeld()} first, a field read on the calling thread, and
 * goes straight to the original call when nothing is held. A stream read in a loop, the hottest
 * call here, pays that read and nothing else, and allocates nothing.
 *
 * @since 1.16.0
 */
@AIContract(reason = "Called from bytecode the agent rewrites: the method names and erased signatures here are matched by CollectionAccessWeaver.IO_ENTRIES and cannot change independently of it, and each hook returns exactly what the call it replaces returns. Every hook records before it makes the call, because the finding is that the lock was held while the thread blocked, which a call that blocks forever or throws still did, and then makes the original call with the same arguments and propagates its exceptions unchanged. The HeldLocks.anyHeld() check comes first so a call outside any lock costs one field read and allocates nothing: InputStream.read is among the hottest calls in user code. A stream is recorded only when it is a file or socket stream itself (realIo), because the weaver sees the static type and a ByteArrayInputStream or a buffering wrapper typed InputStream reaches the same hook; a numeric InetAddress is parsed, not resolved, and records nothing. DriverManager.getConnection must never be woven here: it is caller-sensitive and would search for drivers through this class's loader.")
public final class AgentIoHooks {

    private AgentIoHooks() {
    }

    /** Weaves {@code Files.readString(Path)}. */
    public static String filesReadString(Path path) throws IOException {
        record(path, "Files.readString");
        return Files.readString(path);
    }

    /** Weaves {@code Files.readString(Path, Charset)}. */
    public static String filesReadString(Path path, Charset charset) throws IOException {
        record(path, "Files.readString");
        return Files.readString(path, charset);
    }

    /** Weaves {@code Files.readAllBytes(Path)}. */
    public static byte[] filesReadAllBytes(Path path) throws IOException {
        record(path, "Files.readAllBytes");
        return Files.readAllBytes(path);
    }

    /** Weaves {@code Files.readAllLines(Path)}. */
    public static List<String> filesReadAllLines(Path path) throws IOException {
        record(path, "Files.readAllLines");
        return Files.readAllLines(path);
    }

    /** Weaves {@code Files.readAllLines(Path, Charset)}. */
    public static List<String> filesReadAllLines(Path path, Charset charset) throws IOException {
        record(path, "Files.readAllLines");
        return Files.readAllLines(path, charset);
    }

    /** Weaves {@code Files.write(Path, byte[], OpenOption[])}. */
    public static Path filesWrite(Path path, byte[] bytes, OpenOption... options) throws IOException {
        record(path, "Files.write");
        return Files.write(path, bytes, options);
    }

    /** Weaves {@code Files.write(Path, Iterable, OpenOption[])}. */
    public static Path filesWrite(Path path, Iterable<? extends CharSequence> lines, OpenOption... options) throws IOException {
        record(path, "Files.write");
        return Files.write(path, lines, options);
    }

    /** Weaves {@code Files.write(Path, Iterable, Charset, OpenOption[])}. */
    public static Path filesWrite(Path path, Iterable<? extends CharSequence> lines, Charset charset, OpenOption... options) throws IOException {
        record(path, "Files.write");
        return Files.write(path, lines, charset, options);
    }

    /** Weaves {@code Files.writeString(Path, CharSequence, OpenOption[])}. */
    public static Path filesWriteString(Path path, CharSequence text, OpenOption... options) throws IOException {
        record(path, "Files.writeString");
        return Files.writeString(path, text, options);
    }

    /** Weaves {@code Files.writeString(Path, CharSequence, Charset, OpenOption[])}. */
    public static Path filesWriteString(Path path, CharSequence text, Charset charset, OpenOption... options) throws IOException {
        record(path, "Files.writeString");
        return Files.writeString(path, text, charset, options);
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

    /**
     * Hands one blocking call to the detector when the calling thread holds a lock.
     *
     * @param target    what the call uses, never charged as its own lock; may be {@code null}
     * @param operation the call, for the report
     */
    static void record(@Nullable Object target, String operation) {
        if (!HeldLocks.anyHeld()) {
            return;
        }
        BlockingIoUnderLockDetector detector = AsyncTestContext.currentBlockingIoUnderLockDetector();
        if (detector != null) {
            detector.recordBlockingIo(target, operation);
        }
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
        if (stream instanceof FileInputStream || stream instanceof FileOutputStream) {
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
