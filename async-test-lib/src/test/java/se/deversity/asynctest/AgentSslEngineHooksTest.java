package se.deversity.asynctest;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.report.Violation;

import java.nio.ByteBuffer;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLEngineResult;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The hooks that feed {@code SHARED_SSL_ENGINE} (#2328): each makes its call, and records its direction. */
class AgentSslEngineHooksTest {

    /** One woven call. */
    private interface Call {
        SSLEngineResult on(SSLEngine engine) throws Exception;
    }

    private static final ByteBuffer[] NOTHING = {ByteBuffer.allocate(0)};

    private static final List<Call> WRAPS = List.of(
            engine -> AgentSharedInstanceHooks.wrap(engine, NOTHING[0], ByteBuffer.allocate(20_000)),
            engine -> AgentSharedInstanceHooks.wrap(engine, NOTHING, ByteBuffer.allocate(20_000)),
            engine -> AgentSharedInstanceHooks.wrap(engine, NOTHING, 0, 1, ByteBuffer.allocate(20_000)));

    private static final List<Call> UNWRAPS = List.of(
            engine -> AgentSharedInstanceHooks.unwrap(engine, ByteBuffer.allocate(0), ByteBuffer.allocate(20_000)),
            engine -> AgentSharedInstanceHooks.unwrap(engine, ByteBuffer.allocate(0), new ByteBuffer[] {ByteBuffer.allocate(20_000)}),
            engine -> AgentSharedInstanceHooks.unwrap(engine, ByteBuffer.allocate(0), new ByteBuffer[] {ByteBuffer.allocate(20_000)}, 0, 1));

    private SSLEngine engine;

    @BeforeEach
    void install() {
        AsyncTestContext.install(new AsyncTestContext(AsyncTestConfig.builder()
                .includes(new DetectorType[] {DetectorType.SHARED_SSL_ENGINE}).build()));
        engine = client();
    }

    @AfterEach
    void uninstall() {
        AsyncTestContext.uninstall();
    }

    /** {@return an engine that has met no peer: the first record it makes begins the handshake} */
    static SSLEngine client() {
        try {
            SSLEngine engine = SSLContext.getDefault().createSSLEngine();
            engine.setUseClientMode(true);
            return engine;
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Makes {@code call} on a thread that works for the same run. */
    private void onAnotherThread(Call call) throws Exception {
        AsyncTestContext context = AsyncTestContext.get();
        FutureTask<SSLEngineResult> task = new FutureTask<>((Callable<SSLEngineResult>) () -> {
            AsyncTestContext.install(context);
            try {
                return call.on(engine);
            } finally {
                AsyncTestContext.uninstall();
            }
        });
        new Thread(task).start();
        task.get(10, TimeUnit.SECONDS);
    }

    private static List<Violation> findings() {
        return AsyncTestContext.sharedSslEngineDetector().analyze().structuredViolations;
    }

    @Test
    void eachWrapMakesItsCall() throws Exception {
        for (Call wrap : WRAPS) {
            SSLEngineResult made = wrap.on(client());
            assertTrue(made.bytesProduced() > 0, "the first record of a client begins the handshake: " + made);
        }
    }

    @Test
    void eachUnwrapMakesItsCall() throws Exception {
        for (Call unwrap : UNWRAPS) {
            SSLEngine fresh = client();
            WRAPS.get(0).on(fresh);
            assertEquals(SSLEngineResult.Status.BUFFER_UNDERFLOW, unwrap.on(fresh).getStatus(), "nothing has arrived");
        }
    }

    @Test
    void eachWrapIsRecordedAsOne() throws Exception {
        for (Call wrap : WRAPS) {
            engine = client();
            wrap.on(engine);
            onAnotherThread(wrap);
        }

        assertEquals(3, findings().size(), findings()::toString);
        assertTrue(findings().stream().allMatch(v -> "wrap".equals(v.attributes().get("method"))), findings()::toString);
    }

    @Test
    void eachUnwrapIsRecordedAsOne() throws Exception {
        for (Call unwrap : UNWRAPS) {
            engine = client();
            unwrap.on(engine);
            onAnotherThread(unwrap);
        }

        assertEquals(3, findings().size(), findings()::toString);
        assertTrue(findings().stream().allMatch(v -> "unwrap".equals(v.attributes().get("method"))), findings()::toString);
    }

    @Test
    void oneThreadPerDirectionIsSilent() throws Exception {
        WRAPS.get(0).on(engine);
        onAnotherThread(UNWRAPS.get(0));

        assertTrue(findings().isEmpty(), findings()::toString);
    }

    @Test
    void outsideARunTheCallIsOnlyMadeAndWhatItThrowsIsThrown() throws Exception {
        AsyncTestContext.uninstall();

        for (Call call : Stream.concat(WRAPS.stream(), UNWRAPS.stream()).toList()) {
            call.on(client());
        }
        SSLEngine undecided = SSLContext.getDefault().createSSLEngine();
        assertThrows(IllegalStateException.class, () -> WRAPS.get(0).on(undecided), "neither client nor server");
    }
}
