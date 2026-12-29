package se.deversity.asynctest.example;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.FailOn;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.example.service.ConnectionHandlerService;

import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Demonstrates {@code ThreadLeakDetector}.
 *
 * <p>The passing tests show normal single-threaded usage. The disabled test
 * shows the leak: every concurrent invocation spawns a handler thread and
 * registers it with the detector, but {@code shutdown()} is never called so
 * all threads remain alive when the detector judges them, which it does once
 * the test's {@code @AfterEach} methods have run. That is why the disabled test
 * has a service of its own: stopping the threads in {@code @AfterEach} is the
 * fix, and with it there is no leak to report.
 *
 * <p>Remove {@code @Disabled} to see the detector fire.
 */
class ConnectionHandlerServiceTest {

    private ConnectionHandlerService service;

    /** The leaking service of the disabled test. BUG: nobody shuts it down, the teardown below included. */
    private final ConnectionHandlerService neverShutDown = new ConnectionHandlerService();

    @BeforeEach
    void setUp() {
        service = new ConnectionHandlerService();
    }

    @AfterEach
    void tearDown() throws InterruptedException {
        // Cleans up after the passing tests. The @Disabled async test uses neverShutDown.
        service.shutdown();
    }

    @Test
    void test_singleThread_handlesConnection() {
        // Verify the service is constructed and a connection can be handled.
        assertNotNull(service);
        service.handleConnection("single-001");
        // tearDown will call shutdown() and join the thread.
    }

    @Test
    void test_singleThread_multipleConnections() {
        service.handleConnection("conn-A");
        service.handleConnection("conn-B");
        // Both threads are cleaned up in tearDown.
        assertNotNull(service.getConnectionThreads());
    }

    /**
     * Remove {@code @Disabled} to see {@code ThreadLeakDetector} report leaked
     * threads. Each invocation calls {@code handleConnection()}, records the
     * new thread with the detector, and then returns — without ever calling
     * {@code shutdown()}. The threads are still alive after {@code @AfterEach}.
     */
    @Disabled("Remove @Disabled to see bug detected by ThreadLeakDetector")
    @AsyncTest(threads = 8, invocations = 50, failOn = FailOn.LOW, includes = DetectorType.THREAD_LEAKS)
    void test_concurrent_detectsThreadLeak() {
        String connId = "conn-" + Thread.currentThread().threadId();
        neverShutDown.handleConnection(connId);

        // Register the leaked thread with the detector so it can track it.
        for (Thread t : neverShutDown.getConnectionThreads()) {
            if (t.isAlive() && t.getName().contains(connId)) {
                AsyncTestContext.threadLeakDetector()
                        .recordThreadStart(t, t.getName());
            }
        }
        // BUG: shutdown() is never called — threads stay alive after the test.
    }
}
