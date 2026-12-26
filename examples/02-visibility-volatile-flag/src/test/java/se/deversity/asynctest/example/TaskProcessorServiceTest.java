package se.deversity.asynctest.example;

import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.FailOn;
import se.deversity.asynctest.example.service.TaskProcessorService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Test for TaskProcessorService
 *
 * ========================================================================
 * DETECTOR: VisibilityMonitor
 * ========================================================================
 *
 * This test demonstrates a classic Java concurrency bug:
 * **Memory visibility issue - missing volatile keyword**
 *
 * THE BUG:
 * TaskProcessorService uses a non-volatile `running` flag to control worker loops.
 * Without volatile, the Java Memory Model doesn't guarantee that changes made by
 * one thread (calling shutdown()) will be visible to other threads (worker loops).
 *
 * WHY @Test PASSES:
 * - Single-threaded or simple multi-threaded tests often "work" by coincidence
 * - The JVM happens to flush the cache or the timing works out
 * - This gives false confidence that the code is correct
 *
 * WHAT @AsyncTest ADDS:
 * - Workers read the flag and shut the service down in the same round
 * - VisibilityMonitor reports that two threads saw different values of it in one round.
 *   That is an observation to look into, not a proof of a stale read
 */
class TaskProcessorServiceTest {

    private TaskProcessorService service;
    private ExecutorService executor;

    @BeforeEach
    void setUp() {
        service = new TaskProcessorService();
        executor = Executors.newCachedThreadPool();
    }

    @AfterEach
    void tearDown() {
        executor.shutdownNow();
        try {
            if (!executor.awaitTermination(2, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    /**
     * STANDARD TEST - This PASSES
     * 
     * Running sequentially with @Test, the test passes because:
     * - We start a worker, wait a bit, then shutdown
     * - The timing usually works out for the flag to be visible
     * - The safety valve (100 tasks max) prevents infinite loops
     * 
     * This gives FALSE CONFIDENCE that the code works correctly.
     */
    @Test
    void testWorkerStopsOnShutdown_Sequential() throws InterruptedException {
        AtomicBoolean workerFinished = new AtomicBoolean(false);
        
        // Start a worker thread
        executor.submit(() -> {
            service.workerLoop("worker-1");
            workerFinished.set(true);
        });
        
        // Let it process some tasks
        Thread.sleep(100);
        
        // Signal shutdown
        service.shutdown();
        
        // Wait for worker to finish (with timeout)
        executor.shutdown();
        boolean terminated = executor.awaitTermination(3, TimeUnit.SECONDS);
        
        // With sequential execution, worker usually sees the flag change
        assertTrue(terminated || workerFinished.get(), 
            "Worker should stop after shutdown is called");
        
        // Verify some tasks were processed
        assertFalse(service.getProcessedTasks().isEmpty(), 
            "Worker should have processed some tasks");
    }

    /**
     * SEVERAL WORKERS, ONE TEST THREAD - This PASSES too
     *
     * Five workers loop on the flag and one thread clears it. The sleep in the loop and the timing
     * usually let every worker see the write, so the missing volatile stays hidden.
     */
    @Test
    void testWorkerVisibilityUnderConcurrency() throws InterruptedException {
        int workerCount = 5;
        CountDownLatch allWorkersStarted = new CountDownLatch(workerCount);
        CountDownLatch allWorkersFinished = new CountDownLatch(workerCount);
        
        // Start multiple workers simultaneously
        for (int i = 0; i < workerCount; i++) {
            final String workerId = "worker-" + i;
            executor.submit(() -> {
                allWorkersStarted.countDown();
                service.workerLoop(workerId);
                allWorkersFinished.countDown();
            });
        }
        
        // Wait for all workers to start
        assertTrue(allWorkersStarted.await(2, TimeUnit.SECONDS), 
            "All workers should have started");
        
        // Let them process tasks briefly
        Thread.sleep(200);
        
        // Signal shutdown - this is where the visibility bug manifests
        service.shutdown();
        
        executor.shutdown();
        boolean terminated = executor.awaitTermination(5, TimeUnit.SECONDS);
        
        // Usually true, which is the false confidence
        assertTrue(terminated, 
            "All workers should terminate after shutdown. " +
            "If this fails, it's likely a visibility issue - " +
            "try adding 'volatile' to the 'running' field");
        
        // Verify tasks were processed
        int processedCount = (int) service.getProcessedTasks().stream()
            .filter(t -> !t.contains("processed"))
            .count();
        
        assertTrue(processedCount > 0, 
            "Workers should have processed tasks. Got: " + processedCount);
    }

    /**
     * CONCURRENCY TEST - VisibilityMonitor reports the flag
     *
     * Each worker reads the flag, shuts the service down and reads it again, and hands both readings
     * to the monitor. In the first round one worker saw true where another saw false, and that is what
     * the monitor reports: two threads, one round, different values.
     *
     * The monitor cannot tell a stale read from one that simply came before the write, so this finding
     * stays when `running` becomes volatile. It says where to look. The missing volatile is what you
     * find there.
     */
    @Disabled("Remove @Disabled to see the diverging readings reported by VisibilityMonitor")
    @AsyncTest(threads = 4, invocations = 3, failOn = FailOn.LOW, includes = DetectorType.VISIBILITY)
    void testFlagReadings_concurrent() {
        var monitor = AsyncTestContext.visibilityMonitor();
        monitor.recordFieldAccess("TaskProcessorService.running", service.isRunning());
        service.shutdown();
        monitor.recordFieldAccess("TaskProcessorService.running", service.isRunning());
    }
}

/**
 * ============================================================================
 * SOLUTION: TaskProcessorServiceWithVolatileFix
 * ============================================================================
 * 
 * This is how the TaskProcessorService should be written to ensure proper
 * memory visibility across threads. The ONLY change is adding `volatile`.
 * 
 * Copy this fix over TaskProcessorService to resolve the bug.
 */
/*
public class TaskProcessorServiceWithVolatileFix {
    
    // FIX: Add volatile keyword to ensure visibility across threads
    private volatile boolean running = true;  // <-- ONLY CHANGE NEEDED!
    
    private final List<String> processedTasks = new ArrayList<>();
    private int visibilityCheckCount = 0;

    public void workerLoop(String workerId) {
        int tasksProcessed = 0;
        
        while (running) {  // Now guaranteed to see the latest value
            visibilityCheckCount++;
            
            String taskId = workerId + "-task-" + tasksProcessed;
            processedTasks.add(taskId);
            tasksProcessed++;
            
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            
            if (tasksProcessed >= 100) {
                break;
            }
        }
        
        String summary = workerId + " processed " + tasksProcessed + " tasks";
        processedTasks.add(summary);
    }

    public void shutdown() {
        running = false;  // Now guaranteed to be visible to all threads
    }

    // ... rest of the methods remain the same ...
}
*/

/**
 * ============================================================================
 * ALTERNATIVE SOLUTION: Use AtomicBoolean
 * ============================================================================
 * 
 * For more complex scenarios where you need atomic read-modify-write operations,
 * use AtomicBoolean instead of volatile:
 */
/*
import java.util.concurrent.atomic.AtomicBoolean;

public class TaskProcessorServiceWithAtomicFix {
    
    // FIX: Use AtomicBoolean for thread-safe access
    private final AtomicBoolean running = new AtomicBoolean(true);
    
    public void workerLoop(String workerId) {
        while (running.get()) {  // Atomic read with visibility guarantees
            // ... process tasks ...
        }
    }

    public void shutdown() {
        running.set(false);  // Atomic write with visibility guarantees
    }
    
    // Can also use compareAndSet for more complex state transitions:
    public boolean tryPause() {
        return running.compareAndSet(true, false);
    }
}
*/
