package se.deversity.asynctest;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import se.deversity.asynctest.foreign.ForeignCallbacks;

import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.AsynchronousChannelGroup;
import java.nio.channels.AsynchronousFileChannel;
import java.nio.channels.AsynchronousServerSocketChannel;
import java.nio.channels.AsynchronousSocketChannel;
import java.nio.channels.CompletionHandler;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.Pipe;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import javax.sql.DataSource;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every {@link AgentIoHooks} hook stands in for one JDK call, so it must make that call and hand
 * back what it returned: the woven code under test cannot tell the difference. Each group runs
 * under a held lock inside a run with every detector on, so the recording side runs too, and
 * asserts the JDK's own answer (#2184, #2185, #2188 to #2191).
 */
class AgentIoHooksForwardingTest {

    @TempDir
    Path dir;

    private final Object lock = new Object();

    @BeforeEach
    void install() {
        AsyncTestContext.install(new AsyncTestContext(AsyncTestConfig.builder().detectAll(true).build()));
    }

    @AfterEach
    void uninstall() {
        AsyncTestContext.uninstall();
    }

    /** A step that may throw. */
    interface Body {
        void run() throws Exception;
    }

    private void underLock(Body body) throws Exception {
        synchronized (lock) {
            try (var held = AsyncTestContext.holdingLock(lock)) {
                body.run();
            }
        }
    }

    private static <V> CompletionHandler<V, Object> into(CompletableFuture<V> done) {
        return new CompletionHandler<>() {
            @Override
            public void completed(V result, Object attachment) {
                done.complete(result);
            }

            @Override
            public void failed(Throwable exc, Object attachment) {
                done.completeExceptionally(exc);
            }
        };
    }

    private static <T> T proxy(Class<T> type, BiFunction<Method, Object[], Object> answer) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, (self, m, args) -> {
            if (m.getDeclaringClass() == Object.class) {
                return switch (m.getName()) {
                    case "hashCode" -> System.identityHashCode(self);
                    case "equals" -> self == args[0];
                    default -> type.getSimpleName();
                };
            }
            return answer.apply(m, args);
        }));
    }

    @Test
    void fileHooksReadAndWriteWhatTheFilesCallsDo() throws Exception {
        Path f = dir.resolve("a.txt");
        underLock(() -> {
            assertEquals(f, AgentIoHooks.filesWriteString(f, "one"));
            assertEquals("one", AgentIoHooks.filesReadString(f));
            assertEquals(f, AgentIoHooks.filesWriteString(f, "two", UTF_8));
            assertEquals("two", AgentIoHooks.filesReadString(f, UTF_8));
            assertEquals(f, AgentIoHooks.filesWrite(f, "abc".getBytes(UTF_8)));
            assertArrayEquals("abc".getBytes(UTF_8), AgentIoHooks.filesReadAllBytes(f));
            assertEquals(f, AgentIoHooks.filesWrite(f, List.of("x", "y")));
            assertEquals(List.of("x", "y"), AgentIoHooks.filesReadAllLines(f));
            assertEquals(f, AgentIoHooks.filesWrite(f, List.of("z"), UTF_8));
            assertEquals(List.of("z"), AgentIoHooks.filesReadAllLines(f, UTF_8));
        });
        assertTrue(AsyncTestContext.blockingIoUnderLockDetector().analyze().hasIssues());
    }

    @Test
    void fileChannelHooksMoveTheSameBytes() throws Exception {
        Path f = dir.resolve("c.bin");
        try (FileChannel ch = FileChannel.open(f, StandardOpenOption.CREATE, StandardOpenOption.READ,
                StandardOpenOption.WRITE)) {
            underLock(() -> {
                assertEquals(2, AgentIoHooks.fileChannelWrite(ch, ByteBuffer.wrap(new byte[] {1, 2})));
                assertEquals(2L, AgentIoHooks.fileChannelWrite(ch, new ByteBuffer[] {ByteBuffer.wrap(new byte[] {3, 4})}));
                assertEquals(1L, AgentIoHooks.fileChannelWrite(ch, new ByteBuffer[] {ByteBuffer.wrap(new byte[] {5})}, 0, 1));
                assertEquals(1, AgentIoHooks.fileChannelWrite(ch, ByteBuffer.wrap(new byte[] {6}), 5));
                AgentIoHooks.fileChannelForce(ch, false);
                ch.position(0);
                assertEquals(1, AgentIoHooks.fileChannelRead(ch, ByteBuffer.allocate(1)));
                assertEquals(1L, AgentIoHooks.fileChannelRead(ch, new ByteBuffer[] {ByteBuffer.allocate(1)}));
                assertEquals(1L, AgentIoHooks.fileChannelRead(ch, new ByteBuffer[] {ByteBuffer.allocate(1)}, 0, 1));
                ByteBuffer at = ByteBuffer.allocate(1);
                assertEquals(1, AgentIoHooks.fileChannelRead(ch, at, 5));
                assertEquals(6, at.get(0));
            });
        }
    }

    @Test
    void streamHooksReadAndWriteTheSameBytes() throws Exception {
        Path f = dir.resolve("s.bin");
        try (OutputStream out = new FileOutputStream(f.toFile())) {
            underLock(() -> {
                AgentIoHooks.streamWrite(out, 1);
                AgentIoHooks.streamWrite(out, new byte[] {2, 3});
                AgentIoHooks.streamWrite(out, new byte[] {9, 4, 9}, 1, 1);
                AgentIoHooks.streamFlush(out);
            });
        }
        try (InputStream in = new FileInputStream(f.toFile())) {
            underLock(() -> {
                assertEquals(1, AgentIoHooks.streamRead(in));
                byte[] one = new byte[1];
                assertEquals(1, AgentIoHooks.streamRead(in, one));
                assertEquals(2, one[0]);
                assertEquals(1, AgentIoHooks.streamRead(in, new byte[1], 0, 1));
                assertArrayEquals(new byte[] {4}, AgentIoHooks.streamReadNBytes(in, 1));
            });
        }
        try (InputStream in = new FileInputStream(f.toFile())) {
            assertEquals(2, AgentIoHooks.streamReadNBytes(in, new byte[2], 0, 2));
            assertArrayEquals(new byte[] {3, 4}, AgentIoHooks.streamReadAllBytes(in));
        }
    }

    @Test
    void jdbcHooksReturnWhatTheDriverReturned() throws Exception {
        Connection connection = proxy(Connection.class, (m, a) -> null);
        DataSource source = proxy(DataSource.class, (m, a) -> connection);
        ResultSet rows = proxy(ResultSet.class, (m, a) -> null);
        BiFunction<Method, Object[], Object> driver = (m, a) -> switch (m.getName()) {
            case "execute" -> true;
            case "executeQuery" -> rows;
            case "executeUpdate" -> 3;
            case "executeLargeUpdate" -> 4L;
            case "executeBatch" -> new int[] {1};
            case "executeLargeBatch" -> new long[] {2};
            default -> null;
        };
        Statement st = proxy(Statement.class, driver);
        PreparedStatement ps = proxy(PreparedStatement.class, driver);
        underLock(() -> {
            assertSame(connection, AgentIoHooks.dataSourceGetConnection(source));
            assertSame(connection, AgentIoHooks.dataSourceGetConnection(source, "user", "secret"));
            assertTrue(AgentIoHooks.statementExecute(st, "select 1"));
            assertTrue(AgentIoHooks.statementExecute(st, "select 1", Statement.NO_GENERATED_KEYS));
            assertTrue(AgentIoHooks.statementExecute(st, "select 1", new int[] {1}));
            assertTrue(AgentIoHooks.statementExecute(st, "select 1", new String[] {"id"}));
            assertSame(rows, AgentIoHooks.statementExecuteQuery(st, "select 1"));
            assertEquals(3, AgentIoHooks.statementExecuteUpdate(st, "update t"));
            assertEquals(3, AgentIoHooks.statementExecuteUpdate(st, "update t", Statement.NO_GENERATED_KEYS));
            assertEquals(3, AgentIoHooks.statementExecuteUpdate(st, "update t", new int[] {1}));
            assertEquals(3, AgentIoHooks.statementExecuteUpdate(st, "update t", new String[] {"id"}));
            assertEquals(4L, AgentIoHooks.statementExecuteLargeUpdate(st, "update t"));
            assertEquals(4L, AgentIoHooks.statementExecuteLargeUpdate(st, "update t", Statement.NO_GENERATED_KEYS));
            assertEquals(4L, AgentIoHooks.statementExecuteLargeUpdate(st, "update t", new int[] {1}));
            assertEquals(4L, AgentIoHooks.statementExecuteLargeUpdate(st, "update t", new String[] {"id"}));
            assertArrayEquals(new int[] {1}, AgentIoHooks.statementExecuteBatch(st));
            assertArrayEquals(new long[] {2}, AgentIoHooks.statementExecuteLargeBatch(st));
            assertTrue(AgentIoHooks.preparedExecute(ps));
            assertSame(rows, AgentIoHooks.preparedExecuteQuery(ps));
            assertEquals(3, AgentIoHooks.preparedExecuteUpdate(ps));
            assertEquals(4L, AgentIoHooks.preparedExecuteLargeUpdate(ps));
        });
    }

    @Test
    void networkHooksConnectResolveAndSendAsTheJdkDoes() throws Exception {
        InetAddress loopback = InetAddress.getLoopbackAddress();
        HttpServer http = HttpServer.create(new InetSocketAddress(loopback, 0), 0);
        http.createContext("/", exchange -> {
            byte[] body = "ok".getBytes(UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        http.start();
        try (ServerSocket server = new ServerSocket(0, 50, loopback);
                Socket a = new Socket();
                Socket b = new Socket();
                HttpClient client = HttpClient.newHttpClient()) {
            InetSocketAddress to = new InetSocketAddress(loopback, server.getLocalPort());
            URI uri = URI.create("http://" + loopback.getHostAddress() + ":" + http.getAddress().getPort() + "/");
            underLock(() -> {
                AgentIoHooks.socketConnect(a, to);
                AgentIoHooks.socketConnect(b, to, 5_000);
                assertEquals(InetAddress.getByName("127.0.0.1"), AgentIoHooks.inetGetByName("127.0.0.1"));
                assertEquals(1, AgentIoHooks.inetGetAllByName("127.0.0.1").length);
                HttpResponse<String> response = AgentIoHooks.httpClientSend(client, HttpRequest.newBuilder(uri).build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals("ok", response.body());
            });
            assertTrue(a.isConnected() && b.isConnected());
        } finally {
            http.stop(0);
        }
    }

    @Test
    void bufferHooksReadAndWriteTheSameValues() {
        ByteBuffer b = ByteBuffer.allocate(64);
        assertSame(b, AgentIoHooks.bufferPut(b, 0, (byte) 7));
        assertEquals(7, AgentIoHooks.bufferGet(b, 0));
        assertSame(b, AgentIoHooks.bufferPutInt(b, 4, 11));
        assertEquals(11, AgentIoHooks.bufferGetInt(b, 4));
        assertSame(b, AgentIoHooks.bufferPutLong(b, 8, 13L));
        assertEquals(13L, AgentIoHooks.bufferGetLong(b, 8));
        assertSame(b, AgentIoHooks.bufferPutShort(b, 16, (short) 5));
        assertEquals(5, AgentIoHooks.bufferGetShort(b, 16));
        assertSame(b, AgentIoHooks.bufferPutChar(b, 18, 'c'));
        assertEquals('c', AgentIoHooks.bufferGetChar(b, 18));
        assertSame(b, AgentIoHooks.bufferPutFloat(b, 20, 1.5f));
        assertEquals(1.5f, AgentIoHooks.bufferGetFloat(b, 20));
        assertSame(b, AgentIoHooks.bufferPutDouble(b, 24, 2.5));
        assertEquals(2.5, AgentIoHooks.bufferGetDouble(b, 24));
        b.position(32);
        AgentIoHooks.bufferPutShort(b, (short) 6);
        AgentIoHooks.bufferPutChar(b, 'd');
        AgentIoHooks.bufferPutFloat(b, 3.5f);
        AgentIoHooks.bufferPutDouble(b, 4.5);
        b.position(32);
        assertEquals(6, AgentIoHooks.bufferGetShort(b));
        assertEquals('d', AgentIoHooks.bufferGetChar(b));
        assertEquals(3.5f, AgentIoHooks.bufferGetFloat(b));
        assertEquals(4.5, AgentIoHooks.bufferGetDouble(b));
        b.position(4);
        assertEquals(11, AgentIoHooks.byteBufferSlice(b).getInt(0));
        assertEquals(8, AgentIoHooks.byteBufferSlice(b, 8, 8).capacity());
        assertEquals(64, AgentIoHooks.byteBufferDuplicate(b).capacity());
        assertTrue(AgentIoHooks.byteBufferAsReadOnly(b).isReadOnly());
    }

    @Test
    void mappedHooksMapViewForceAndUnmapAsTheJdkDoes() throws Exception {
        Path f = dir.resolve("m.bin");
        MappedByteBuffer m;
        try (FileChannel ch = FileChannel.open(f, StandardOpenOption.CREATE, StandardOpenOption.READ,
                StandardOpenOption.WRITE)) {
            m = AgentIoHooks.fileChannelMap(ch, FileChannel.MapMode.READ_WRITE, 0, 64);
            assertEquals(64, m.capacity());
            assertSame(ch, AgentIoHooks.fileChannelTruncate(ch, 64));
        }
        AgentIoHooks.bufferPutInt(m, 8, 42);
        assertEquals(42, AgentIoHooks.mappedSlice(m, 8, 4).getInt(0));
        m.position(8);
        assertEquals(42, AgentIoHooks.mappedSlice(m).getInt(0));
        assertEquals(42, AgentIoHooks.mappedDuplicate(m).getInt(8));
        assertSame(m, AgentIoHooks.mappedForce(m));
        assertSame(m, AgentIoHooks.mappedForce(m, 0, 16));
        Field theUnsafe = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        theUnsafe.setAccessible(true);
        AgentIoHooks.unsafeInvokeCleaner((sun.misc.Unsafe) theUnsafe.get(null), m);
        assertFalse(AsyncTestContext.mappedByteBufferLifecycleRaceDetector().analyze().hasIssues(),
                "one thread mapped, used and unmapped the segment in order");
    }

    @Test
    void callbackHooksReturnWhatTheCallbackReturned() throws Exception {
        StringBuilder seen = new StringBuilder();
        for (int pass = 0; pass < 2; pass++) {
            Body calls = () -> {
                AgentIoHooks.callbackRun(() -> seen.append('r'));
                assertEquals("called", AgentIoHooks.callbackCall(ForeignCallbacks.callable()));
                assertEquals("supplied", AgentIoHooks.callbackGet(ForeignCallbacks.supplier()));
                AgentIoHooks.callbackAccept(ForeignCallbacks.consumer(seen), "a");
                AgentIoHooks.callbackAccept(ForeignCallbacks.biConsumer(seen), "b", "c");
                assertEquals("x!", AgentIoHooks.callbackApply(ForeignCallbacks.function(), "x"));
                assertEquals("x+y", AgentIoHooks.callbackApply(ForeignCallbacks.biFunction(), "x", "y"));
                assertTrue(AgentIoHooks.callbackTest(ForeignCallbacks.predicate(), "yes"));
                assertFalse(AgentIoHooks.callbackTest(ForeignCallbacks.biPredicate(), "a", "b"));
            };
            if (pass == 0) {
                calls.run();
            } else {
                underLock(calls);
            }
        }
        assertEquals("rabcrabc", seen.toString());
        assertFalse(AsyncTestContext.alienCallUnderLockDetector().analyze().hasIssues(),
                "callbacks that take no lock and do not block are not findings");
        underLock(() -> AgentIoHooks.callbackRun(ForeignCallbacks.lockingRunnable()));
        assertTrue(AsyncTestContext.alienCallUnderLockDetector().analyze().hasIssues(),
                "a callback from another class took its own lock under ours");
    }

    /**
     * A {@code FutureTask} run through a variable of its own type reaches the concurrency table's
     * hook, not the {@code Runnable.run} row, since a call is substituted once: it is a callback
     * under the lock all the same (#2184, CrossTableOverlapTest).
     */
    @Test
    void aFutureTaskRunUnderALockIsACallbackToo() throws Exception {
        java.util.concurrent.FutureTask<Object> quiet = new java.util.concurrent.FutureTask<>(() -> { }, null);
        underLock(() -> AgentConcurrencyUtilHooks.futureTaskRun(quiet));
        assertTrue(quiet.isDone(), "the hook runs the task");
        underLock(() -> AgentConcurrencyUtilHooks.futureTaskRun(new java.util.concurrent.FutureTask<>(
                ForeignCallbacks.lockingRunnable(), null)));
        underLock(() -> AgentIoHooks.callbackRun(new java.util.concurrent.FutureTask<>(
                ForeignCallbacks.lockingRunnable(), null)));
        underLock(() -> AgentConcurrencyUtilHooks.futureTaskRun(new OwnLockingTask()));
        assertFalse(AsyncTestContext.alienCallUnderLockDetector().analyze().hasIssues(),
                "a JDK FutureTask hides whose task it runs, so it is left out, however typed; and a task "
                        + "class of the dispatcher's own package is the component's own code");
        java.util.concurrent.FutureTask<Object> foreign = ForeignCallbacks.lockingTask();
        underLock(() -> AgentConcurrencyUtilHooks.futureTaskRun(foreign));
        assertTrue(foreign.isDone(), "the hook runs the task");
        assertTrue(AsyncTestContext.alienCallUnderLockDetector().analyze().hasIssues(),
                "a task class of another package took its own lock under ours");
    }

    /** A task class of this package that takes a lock of its own. */
    private static final class OwnLockingTask extends java.util.concurrent.FutureTask<Object> {
        OwnLockingTask() {
            super(ForeignCallbacks.lockingRunnable(), null);
        }
    }

    @Test
    void asynchronousFileHooksReadWriteAndLockAsTheJdkDoes() throws Exception {
        Path f = dir.resolve("af.bin");
        try (AsynchronousFileChannel ch = AgentIoHooks.asyncFileChannelOpen(f, StandardOpenOption.CREATE,
                StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            assertEquals(2, AgentIoHooks.asyncFileWrite(ch, ByteBuffer.wrap(new byte[] {1, 2}), 0).get());
            CompletableFuture<Integer> wrote = new CompletableFuture<>();
            AgentIoHooks.asyncFileWrite(ch, ByteBuffer.wrap(new byte[] {3}), 2, null, into(wrote));
            assertEquals(1, wrote.get(10, TimeUnit.SECONDS));
            ByteBuffer two = ByteBuffer.allocate(2);
            assertEquals(2, AgentIoHooks.asyncFileRead(ch, two, 0).get());
            assertEquals(2, two.get(1));
            CompletableFuture<Integer> read = new CompletableFuture<>();
            AgentIoHooks.asyncFileRead(ch, ByteBuffer.allocate(1), 2, null, into(read));
            assertEquals(1, read.get(10, TimeUnit.SECONDS));
            AgentIoHooks.asyncFileChannelLock(ch).get().release();
            AgentIoHooks.asyncFileChannelLock(ch, 0, 1, false).get().release();
            CompletableFuture<FileLock> locked = new CompletableFuture<>();
            AgentIoHooks.asyncFileChannelLock(ch, null, into(locked));
            locked.get(10, TimeUnit.SECONDS).release();
            CompletableFuture<FileLock> ranged = new CompletableFuture<>();
            AgentIoHooks.asyncFileChannelLock(ch, 0, 1, false, null, into(ranged));
            ranged.get(10, TimeUnit.SECONDS).release();
            FileLock tried = AgentIoHooks.asyncFileChannelTryLock(ch);
            assertNotNull(tried);
            tried.release();
            FileLock triedRange = AgentIoHooks.asyncFileChannelTryLock(ch, 0, 1, false);
            assertNotNull(triedRange);
            triedRange.release();
        }
        try (AsynchronousFileChannel again = AgentIoHooks.asyncFileChannelOpen(f, Set.of(StandardOpenOption.READ), null)) {
            assertEquals(3, again.size());
        }
    }

    @Test
    void asynchronousSocketHooksMoveTheSameBytes() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        AsynchronousChannelGroup fixed = AgentIoHooks.groupWithFixedThreadPool(1, Executors.defaultThreadFactory());
        AsynchronousChannelGroup cached = AgentIoHooks.groupWithCachedThreadPool(Executors.newCachedThreadPool(), 1);
        AsynchronousChannelGroup group = AgentIoHooks.groupWithThreadPool(pool);
        try (AsynchronousServerSocketChannel server = AsynchronousServerSocketChannel.open(group)
                .bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
                AsynchronousSocketChannel client = AsynchronousSocketChannel.open(group)) {
            client.connect(server.getLocalAddress()).get(10, TimeUnit.SECONDS);
            try (AsynchronousSocketChannel peer = server.accept().get(10, TimeUnit.SECONDS)) {
                assertEquals(1, AgentIoHooks.asyncWrite(client, ByteBuffer.wrap(new byte[] {1})).get());
                assertEquals(1, AgentIoHooks.asyncRead(peer, ByteBuffer.allocate(1)).get());
                CompletableFuture<Integer> w1 = new CompletableFuture<>();
                AgentIoHooks.asyncWrite(client, ByteBuffer.wrap(new byte[] {2}), null, into(w1));
                assertEquals(1, w1.get(10, TimeUnit.SECONDS));
                CompletableFuture<Integer> r1 = new CompletableFuture<>();
                AgentIoHooks.asyncRead(peer, ByteBuffer.allocate(1), null, into(r1));
                assertEquals(1, r1.get(10, TimeUnit.SECONDS));
                CompletableFuture<Integer> w2 = new CompletableFuture<>();
                AgentIoHooks.asyncWrite(client, ByteBuffer.wrap(new byte[] {3}), 10, TimeUnit.SECONDS, null, into(w2));
                assertEquals(1, w2.get(10, TimeUnit.SECONDS));
                CompletableFuture<Integer> r2 = new CompletableFuture<>();
                AgentIoHooks.asyncRead(peer, ByteBuffer.allocate(1), 10, TimeUnit.SECONDS, null, into(r2));
                assertEquals(1, r2.get(10, TimeUnit.SECONDS));
                CompletableFuture<Long> w3 = new CompletableFuture<>();
                AgentIoHooks.asyncWrite(client, new ByteBuffer[] {ByteBuffer.wrap(new byte[] {4})}, 0, 1,
                        10, TimeUnit.SECONDS, null, into(w3));
                assertEquals(1L, w3.get(10, TimeUnit.SECONDS));
                CompletableFuture<Long> r3 = new CompletableFuture<>();
                AgentIoHooks.asyncRead(peer, new ByteBuffer[] {ByteBuffer.allocate(1)}, 0, 1,
                        10, TimeUnit.SECONDS, null, into(r3));
                assertEquals(1L, r3.get(10, TimeUnit.SECONDS));
            }
        } finally {
            fixed.shutdownNow();
            cached.shutdownNow();
            group.shutdownNow();
        }
    }

    @Test
    void selectorHooksSelectRegisterAndChangeInterestAsTheJdkDoes() throws Exception {
        Pipe pipe = Pipe.open();
        Pipe other = Pipe.open();
        try (Selector selector = AgentIoHooks.selectorOpen(); Pipe.SourceChannel source = pipe.source();
                Pipe.SinkChannel sink = pipe.sink(); Pipe.SourceChannel otherSource = other.source();
                Pipe.SinkChannel otherSink = other.sink()) {
            source.configureBlocking(false);
            otherSource.configureBlocking(false);
            SelectionKey key = AgentIoHooks.channelRegister(source, selector, SelectionKey.OP_READ);
            SelectionKey attached = AgentIoHooks.channelRegister(otherSource, selector, 0, "attachment");
            assertEquals("attachment", attached.attachment());
            sink.write(ByteBuffer.wrap(new byte[] {1}));
            underLock(() -> {
                assertEquals(1, AgentIoHooks.selectorSelect(selector));
                assertEquals(Set.of(key), AgentIoHooks.selectorSelectedKeys(selector));
                AgentIoHooks.selectorSelectedKeys(selector).clear();
                assertEquals(1, AgentIoHooks.selectorSelect(selector, 1_000));
                selector.selectedKeys().clear();
                assertEquals(1, AgentIoHooks.selectorSelectNow(selector));
                selector.selectedKeys().clear();
                assertEquals(1, AgentIoHooks.selectorSelect(selector, k -> { }));
                assertEquals(1, AgentIoHooks.selectorSelect(selector, k -> { }, 1_000));
                assertEquals(1, AgentIoHooks.selectorSelectNow(selector, k -> { }));
                assertEquals(2, AgentIoHooks.selectorKeys(selector).size());
                assertSame(selector, AgentIoHooks.selectorWakeup(selector));
                assertSame(key, AgentIoHooks.keyInterestOps(key, SelectionKey.OP_READ));
                assertEquals(SelectionKey.OP_READ, AgentIoHooks.keyInterestOpsOr(key, 0));
                assertEquals(SelectionKey.OP_READ, AgentIoHooks.keyInterestOpsAnd(key, SelectionKey.OP_READ));
            });
            otherSink.write(ByteBuffer.wrap(new byte[] {2}));
        }
    }

    @Test
    void fileLockHooksLockAsTheJdkDoes() throws Exception {
        Path f = dir.resolve("l.bin");
        try (FileChannel ch = FileChannel.open(f, StandardOpenOption.CREATE, StandardOpenOption.READ,
                StandardOpenOption.WRITE)) {
            AgentIoHooks.fileChannelLock(ch).release();
            AgentIoHooks.fileChannelLock(ch, 0, 10, false).release();
            FileLock tried = AgentIoHooks.fileChannelTryLock(ch);
            assertNotNull(tried);
            tried.release();
            FileLock shared = AgentIoHooks.fileChannelTryLock(ch, 0, 10, true);
            assertNotNull(shared);
            assertTrue(shared.isShared());
            shared.release();
        }
    }
}
