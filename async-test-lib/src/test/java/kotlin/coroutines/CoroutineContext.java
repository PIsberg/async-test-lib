package kotlin.coroutines;

/**
 * The shape kotlin stdlib's {@code CoroutineContext} has where {@code KotlinMutexes.JobReader} reads
 * it: {@code get(Key)}, erased to {@code Element} (#2202). Kotlin is not on the library's test class
 * path.
 */
public interface CoroutineContext {

    /** A context element's key; {@code kotlinx.coroutines.Job.Key} is one. */
    interface Key {
    }

    /** An element of a context, itself a context of one element. */
    interface Element extends CoroutineContext {
    }

    /**
     * {@return the element under {@code key}, or {@code null}}
     *
     * @param key the element's key
     */
    Element get(Key key);
}
