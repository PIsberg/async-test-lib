package kotlinx.coroutines;

import kotlin.coroutines.CoroutineContext;
import org.jspecify.annotations.Nullable;

/**
 * The shape kotlinx's {@code Job} has where {@code KotlinMutexes.JobReader} reads it: a static
 * {@code Key} and {@code getParent()} (#2202). As in kotlinx, a job is the context element it keys.
 */
public interface Job extends CoroutineContext.Element {

    /** The key a job is stored under in a coroutine's context. */
    CoroutineContext.Key Key = new CoroutineContext.Key() { };

    /** {@return the job this one is a child of, or {@code null} at the top} */
    @Nullable Job getParent();

    @Override
    default CoroutineContext.@Nullable Element get(CoroutineContext.Key key) {
        return key == Key ? this : null;
    }
}
