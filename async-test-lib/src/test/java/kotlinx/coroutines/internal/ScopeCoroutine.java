package kotlinx.coroutines.internal;

import kotlinx.coroutines.Job;
import org.jspecify.annotations.Nullable;

/**
 * kotlinx's {@code withContext} and {@code coroutineScope} coroutine, which runs while its caller
 * waits, so {@code KotlinMutexes.JobReader.root} counts it as its parent (#2202).
 */
public class ScopeCoroutine implements Job {

    private final Job parent;

    /** @param parent the caller's job */
    public ScopeCoroutine(Job parent) {
        this.parent = parent;
    }

    @Override
    public @Nullable Job getParent() {
        return parent;
    }
}
