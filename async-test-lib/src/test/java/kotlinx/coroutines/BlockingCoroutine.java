package kotlinx.coroutines;

import org.jspecify.annotations.Nullable;

/**
 * kotlinx's {@code runBlocking} coroutine, whose private {@code blockedThread} names the thread that
 * waits for it; {@code AgentCoroutineHooks} reads that field by name (#2202 review).
 */
public final class BlockingCoroutine implements Job {

    private final Thread blockedThread;

    /** @param blockedThread the thread that called {@code runBlocking} */
    public BlockingCoroutine(Thread blockedThread) {
        this.blockedThread = blockedThread;
    }

    /** {@return the thread this coroutine blocks} */
    public Thread blocked() {
        return blockedThread;
    }

    @Override
    public @Nullable Job getParent() {
        return null;
    }
}
