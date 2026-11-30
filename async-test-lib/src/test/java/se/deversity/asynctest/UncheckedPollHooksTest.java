package se.deversity.asynctest;

import java.util.Queue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.function.Function;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The hooks the weaver hands an unchecked {@code poll()} judge it as the act half of a
 * check-then-act (#1278), and the plain hooks, the safe take, end the check silently. Both tables'
 * hooks: {@code Queue.poll} and {@code BlockingQueue.poll}.
 */
class UncheckedPollHooksTest {

    @SuppressWarnings("unchecked")
    private static boolean overtakenAfter(Queue<Object> queue, Function<Queue<Object>, Object> poll)
            throws InterruptedException {
        AsyncTestContext context = new AsyncTestContext(
                AsyncTestConfig.builder().detectBlockingQueueIssues(true).build());
        context.markInvocationStart();
        AsyncTestContext.install(context);
        try {
            queue.add("first");
            queue.add("second");
            AgentCollectionHooks.queueIsEmpty(queue);
            Thread other = new Thread(queue::poll);
            other.start();
            other.join();
            poll.apply(queue);
            return AsyncTestContext.blockingQueueDetector().analyze().toString().contains("isEmpty-then-poll");
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    @SuppressWarnings("unchecked")
    @Test
    void anUncheckedPollAfterAnOvertakenCheckIsReportedOnEitherHook() throws InterruptedException {
        assertTrue(overtakenAfter(new ConcurrentLinkedQueue<>(), AgentCollectionHooks::queuePollUnchecked),
                "Queue.poll's Unchecked twin");
        assertTrue(overtakenAfter(new LinkedBlockingQueue<>(),
                        q -> AgentConcurrencyUtilHooks.pollUnchecked((BlockingQueue<Object>) (Queue<?>) q)),
                "BlockingQueue.poll's Unchecked twin");
    }

    @SuppressWarnings("unchecked")
    @Test
    void aCheckedPollAfterAnOvertakenCheckIsTheSafeTake() throws InterruptedException {
        assertFalse(overtakenAfter(new ConcurrentLinkedQueue<>(), AgentCollectionHooks::queuePoll));
        assertFalse(overtakenAfter(new LinkedBlockingQueue<>(),
                q -> AgentConcurrencyUtilHooks.poll((BlockingQueue<Object>) (Queue<?>) q)));
    }
}
