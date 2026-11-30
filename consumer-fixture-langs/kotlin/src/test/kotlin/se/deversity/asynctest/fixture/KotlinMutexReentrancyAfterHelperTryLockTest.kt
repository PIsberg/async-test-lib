package se.deversity.asynctest.fixture

import com.example.kotlincoroutines.HelperTryLocks
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import se.deversity.asynctest.AsyncFindings
import se.deversity.asynctest.AsyncTest
import se.deversity.asynctest.DetectorType
import se.deversity.asynctest.FailOn

/**
 * A `tryLock` in a non-suspend helper, then a relock by the same coroutine, is reported (#1236);
 * releasing first is not. Runs in the `coroutine-fields` execution: the coroutine is named from
 * the step running on the thread, which only `fields=true` marks.
 */
class KotlinMutexReentrancyAfterHelperTryLockTest {

    companion object {
        private lateinit var findings: AsyncFindings

        @JvmStatic
        @BeforeAll
        fun collect() {
            findings = AsyncFindings.collect()
        }

        @JvmStatic
        @AfterAll
        fun bothDirections() {
            try {
                val reports = findings.violationsFrom("KotlinMutexReentrancy")
                    .map { it.attributes()["report"].toString() }
                assertTrue(
                    reports.any { it.contains("ScopeCoroutine") && !it.contains("SupervisorCoroutine") },
                    "a lock inside coroutineScope, under a tryLock in a non-suspend helper, was not " +
                        "reported. Findings were: " + findings.violations()
                )
                assertFalse(
                    reports.any { it.contains("SupervisorCoroutine") },
                    "a withLock after the helper's tryLock was released was reported. Findings were: " +
                        findings.violations()
                )
            } finally {
                findings.close()
            }
        }
    }

    private val helpers = HelperTryLocks()

    @AsyncTest(
        threads = 4,
        invocations = 4,
        failOn = FailOn.NONE,
        licenseMockMode = true,
        timeoutMs = 60_000,
        includes = [DetectorType.KOTLIN_MUTEX_REENTRANCY]
    )
    fun lockAfterHelperTryLock() {
        assertFalse(helpers.reenterAfterHelperTryLock(), "the inner lock was taken: kotlinx Mutex was reentrant?")
    }

    @AsyncTest(
        threads = 4,
        invocations = 4,
        failOn = FailOn.NONE,
        licenseMockMode = true,
        timeoutMs = 60_000,
        includes = [DetectorType.KOTLIN_MUTEX_REENTRANCY]
    )
    fun lockAfterReleasingHelperTryLock() {
        assertTrue(helpers.lockAfterReleasingAHelperTryLock(), "the released mutex could not be locked again")
    }
}
