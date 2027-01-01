package se.deversity.asynctest;

import org.apiguardian.api.API;
import org.apiguardian.api.API.Status;

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.diagnostics.DetectorTrust;
import se.deversity.asynctest.diagnostics.TrustTier;
import se.deversity.vibetags.annotations.AIImmutable;
import se.deversity.vibetags.annotations.AIPublicAPI;

import java.util.EnumSet;
import java.util.Set;

/**
 * Curated bundles of detectors selectable via {@link AsyncTest#preset()}.
 *
 * <p>There are well over a hundred detectors; in practice most test suites want one of a
 * handful of standard combinations. Pick a preset rather than listing detectors in
 * {@code includes = {...}}, then layer {@code excludes = {...}} on top if you need to opt out
 * of a specific detector.
 *
 * <p>Example:
 * <pre>{@code
 * @AsyncTest(preset = Preset.ESSENTIALS, excludes = DetectorType.LIVELOCKS)
 * void tight_loop_under_stress() { ... }
 * }</pre>
 *
 * <p>Bundles add up (#2335): {@code @AsyncTest(presets = {Preset.ESSENTIALS, Preset.VIRTUAL_THREADS})}
 * runs the detectors of both. A domain bundle holds only what its domain needs, so name
 * {@link #ESSENTIALS} beside it to keep the deadlock, race and leak checks.
 *
 * <p>{@link #ESSENTIALS} is the default since 1.13.0 (#923): a bare {@code @AsyncTest} runs it.
 * {@link #ALL} and {@link #STRICT} run every detector, as {@code detectAll = true} does; the
 * other presets enable only the listed {@link DetectorType}s.
 *
 * @since 1.6.0
 */
@AIPublicAPI
@AIImmutable(note = "Enum constants — JVM guarantees structural immutability. Internal enabled-set is captured at class init.")
@API(status = Status.STABLE)
public enum Preset {

    /**
     * Run every available detector, the same selection as {@code @AsyncTest(detectAll = true)}
     * and the default before 1.13.0. Picks up new detectors automatically
     * as they are added in future releases. Highest signal, highest cost.
     */
    ALL(null),

    /**
     * High-signal detectors covering the bugs that production teams encounter
     * most often: deadlocks, races, atomicity violations, lock/thread leaks,
     * interrupt mishandling, concurrent modification, and CompletableFuture
     * exception loss. The default since 1.13.0 (#923): what a bare {@code @AsyncTest} runs. It
     * holds no {@link se.deversity.asynctest.diagnostics.TrustTier#ADVISORY} detector, and
     * {@code LeanDefaultSelectionTest} keeps it that way.
     */
    ESSENTIALS(EnumSet.of(
            DetectorType.DEADLOCKS,
            DetectorType.RACE_CONDITIONS,
            DetectorType.LIVELOCKS,
            DetectorType.LOCK_LEAKS,
            DetectorType.THREAD_LEAKS,
            DetectorType.ATOMICITY_VIOLATIONS,
            DetectorType.INTERRUPT_MISHANDLING,
            DetectorType.CONCURRENT_MODIFICATIONS,
            DetectorType.COMPLETABLE_FUTURE_EXCEPTIONS,
            DetectorType.COMPLETABLE_FUTURE_COMPLETION_LEAKS,
            DetectorType.RESOURCE_LEAKS,
            DetectorType.UNCAUGHT_EXCEPTION_HANDLER)),

    /**
     * Same detector set as {@link #ALL}. Listed separately for intent — use
     * STRICT on libraries / SDKs where you want every check on by name in the
     * annotation, independent of whatever ALL evolves to mean in future versions.
     */
    STRICT(null),

    /**
     * Subset of {@link #ESSENTIALS} that omits the heavier detectors (visibility
     * monitoring, virtual-thread carrier exhaustion, etc.) to keep CI runs fast.
     * Designed for pull-request gates where ESSENTIALS would be too slow.
     */
    CI_FAST(EnumSet.of(
            DetectorType.DEADLOCKS,
            DetectorType.RACE_CONDITIONS,
            DetectorType.ATOMICITY_VIOLATIONS,
            DetectorType.LOCK_LEAKS,
            DetectorType.CONCURRENT_MODIFICATIONS,
            DetectorType.COMPLETABLE_FUTURE_EXCEPTIONS)),

    /**
     * Every detector whose findings are {@link TrustTier#VERDICT}: the code is wrong, not merely worth a look. Meant for
     * a build that has to fail on a finding, as {@code @AsyncTest(preset = Preset.CI_GATE, failOn = FailOn.HIGH)};
     * without {@link AsyncTest#failOn()} it only reports. Picks up new detectors of that grade as they are added.
     *
     * <p>It leaves out more than {@link #CI_FAST} does. {@link DetectorType#RACE_CONDITIONS} and
     * {@link DetectorType#ATOMICITY_VIOLATIONS} are not in it, because they can be wrong about code that synchronizes in
     * a way they cannot see. To see their findings without failing on them, add {@link #ESSENTIALS} and set
     * {@code minTrust = TrustTier.VERDICT}.
     *
     * @since 1.17.0
     */
    CI_GATE(verdicts()),

    /**
     * Code that runs on virtual threads: pinning, carriers held or used up, pooled virtual threads, thread-locals that
     * no longer cache, structured concurrency and scoped values.
     *
     * @since 1.17.0
     */
    VIRTUAL_THREADS(EnumSet.of(
            DetectorType.VIRTUAL_THREAD_PINNING,
            DetectorType.VIRTUAL_THREAD_CARRIER_EXHAUSTION,
            DetectorType.VIRTUAL_THREAD_NATIVE_CARRIER_HOLD,
            DetectorType.VIRTUAL_THREAD_MONITOR_SERIALIZATION,
            DetectorType.VIRTUAL_THREAD_RESOURCE_SATURATION,
            DetectorType.VIRTUAL_THREAD_CPU_BOUND,
            DetectorType.VIRTUAL_THREAD_CONTEXT_LEAKS,
            DetectorType.VIRTUAL_THREAD_POOLING,
            DetectorType.PLATFORM_THREAD_PER_TASK,
            DetectorType.THREAD_LOCAL_CACHE_DEGRADATION,
            DetectorType.INHERITABLE_THREAD_LOCAL,
            DetectorType.STRUCTURED_CONCURRENCY,
            DetectorType.STRUCTURED_TASK_SCOPE_MISUSE,
            DetectorType.SCOPE_JOINER_MISUSE,
            DetectorType.SCOPE_CONFIGURATION_MISUSE,
            DetectorType.SCOPE_RESULT_ESCAPE,
            DetectorType.SCOPED_VALUE)),

    /**
     * Code that reads, writes and has to close what it opens: files, channels, selectors, buffers, processes, streams,
     * connections, pooled objects, cleaners and shutdown hooks.
     *
     * @since 1.17.0
     */
    IO_AND_RESOURCES(EnumSet.of(
            DetectorType.RESOURCE_LEAKS,
            DetectorType.CONCURRENT_CLOSE_RACE,
            DetectorType.POOLED_OBJECT_USE_AFTER_RETURN,
            DetectorType.BLOCKING_IO_UNDER_LOCK,
            DetectorType.FILE_CHANNEL_POSITION_RACE,
            DetectorType.FILE_CHECK_THEN_ACT,
            DetectorType.NIO_FILE_LOCK_CONCURRENCY,
            DetectorType.NIO_SELECTOR_CONCURRENCY,
            DetectorType.NIO_ASYNC_CHANNEL_CONCURRENCY,
            DetectorType.MAPPED_BYTE_BUFFER_LIFECYCLE_RACE,
            DetectorType.SHARED_BYTE_BUFFER,
            DetectorType.CONFINED_ARENA_THREAD_ESCAPE,
            DetectorType.SHARED_MEMORY_SEGMENT_RACE,
            DetectorType.PROCESS_STREAM_STARVATION,
            DetectorType.STREAM_CLOSING,
            DetectorType.HTTP_CLIENT,
            DetectorType.JDBC_CONNECTION_SHARED,
            DetectorType.BLOCKING_CLEANER_ACTION,
            DetectorType.CLEANER_SELF_REFERENCE_LEAK,
            DetectorType.SHUTDOWN_HOOK_MISUSE)),

    /**
     * Ciphers, digests, signatures, key derivation, TLS engines and secure random sources that threads share. A shared
     * one can give a wrong result without an exception.
     *
     * @since 1.17.0
     */
    CRYPTO_AND_SECURITY(EnumSet.of(
            DetectorType.SHARED_STATEFUL_CRYPTO,
            DetectorType.SHARED_MESSAGE_DIGEST,
            DetectorType.SHARED_KDF,
            DetectorType.SHARED_SSL_ENGINE,
            DetectorType.SHARED_SECURE_RANDOM)),

    /**
     * Kotlin coroutines: swallowed cancellation, scopes nobody joins, a mutex locked twice, flows and channels, and a
     * blocking call on a dispatcher that must not block.
     *
     * @since 1.17.0
     */
    KOTLIN(EnumSet.of(
            DetectorType.COROUTINE_CANCELLATION_SWALLOWING,
            DetectorType.UNSTRUCTURED_COROUTINE_LEAK,
            DetectorType.KOTLIN_MUTEX_REENTRANCY,
            DetectorType.KOTLIN_FLOW_AND_CHANNEL_CONCURRENCY,
            DetectorType.BLOCKING_ON_NON_BLOCKING_THREAD)),

    /**
     * Disable every detector. The runner still drives N×M concurrent execution
     * (so the test body still exercises concurrent code) but no diagnostic
     * machinery is engaged. Useful when you want raw stress execution with no
     * diagnostics; to run a few detectors, list them in {@code includes} instead.
     */
    NONE(EnumSet.noneOf(DetectorType.class));

    // effectively immutable: captured once at class init, stored unmodifiable
    @SuppressWarnings("ImmutableEnumChecker")
    private final @Nullable Set<DetectorType> enabled;

    Preset(@Nullable Set<DetectorType> enabled) {
        this.enabled = enabled == null ? null : Set.copyOf(enabled);
    }

    /** Read from the table of tiers, so the two cannot disagree. */
    private static Set<DetectorType> verdicts() {
        Set<DetectorType> verdicts = EnumSet.noneOf(DetectorType.class);
        for (DetectorType type : DetectorType.values()) {
            if (DetectorTrust.tierOf(type) == TrustTier.VERDICT) {
                verdicts.add(type);
            }
        }
        return verdicts;
    }

    /**
     * Returns the explicit set of enabled detectors, or {@code null} for {@link #ALL}
     * / {@link #STRICT} which mean "every detector". The {@code null} sentinel
     * lets callers distinguish "use everything available right now" from "use
     * exactly this set", which matters when new detectors are added in future
     * releases.
     *
     * @return the detectors this preset turns on, as an unmodifiable set
     */
    @SuppressFBWarnings(value = "EI_EXPOSE_REP", justification = "enabled is already an unmodifiable Set.copyOf snapshot stored in a final field")
    public @Nullable Set<DetectorType> enabled() {
        return enabled;
    }

    /**
     * True when the preset runs every detector ({@link #ALL} or {@link #STRICT}).
     *
     * @return {@code true} when this preset enables every {@link DetectorType}
     */
    public boolean isAll() {
        return this == ALL || this == STRICT;
    }
}
