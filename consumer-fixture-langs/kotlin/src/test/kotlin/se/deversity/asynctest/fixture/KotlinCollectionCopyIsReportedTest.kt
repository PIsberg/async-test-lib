package se.deversity.asynctest.fixture

import com.example.kotlinfixture.SharedListSnapshots
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import se.deversity.asynctest.AsyncFindings
import se.deversity.asynctest.AsyncTest
import se.deversity.asynctest.DetectorType
import se.deversity.asynctest.FailOn

/**
 * A snapshot taken with Kotlin's `toList()` or `toMap()`, without the lock the writers hold, is reported, and the same
 * snapshot under that lock is not (#2375). The copy is made in `kotlin.collections`, which is not woven, so the agent
 * matches the call by name: this is what notices when kotlinc compiles it to another one.
 */
class KotlinCollectionCopyIsReportedTest {

    companion object {
        private lateinit var findings: AsyncFindings

        @JvmStatic
        @BeforeAll
        fun collect() {
            findings = AsyncFindings.collect()
        }

        @JvmStatic
        @AfterAll
        fun judge() {
            try {
                val reports = findings.violationsFrom("SharedCollection").joinToString("\n") { it.attributes()["report"].toString() }
                assertTrue(reports.contains("java.util.ArrayList"), "toList() without the lock: $reports")
                assertTrue(reports.contains("java.util.HashMap"), "toMap() without the lock: $reports")
                assertFalse(reports.contains("java.util.LinkedList"), "toList() under the lock: $reports")
            } finally {
                findings.close()
            }
        }
    }

    private val snapshots = SharedListSnapshots()

    @AsyncTest(threads = 4, invocations = 4, failOn = FailOn.NONE, licenseMockMode = true,
        timeoutMs = 60_000, includes = [DetectorType.SHARED_COLLECTIONS])
    fun aListIsCopiedWithoutTheLock() {
        assertTrue(snapshots.addThenSnapshot() > 0)
    }

    @AsyncTest(threads = 4, invocations = 4, failOn = FailOn.NONE, licenseMockMode = true,
        timeoutMs = 60_000, includes = [DetectorType.SHARED_COLLECTIONS])
    fun aMapIsCopiedWithoutTheLock() {
        assertTrue(snapshots.putThenSnapshot() > 0)
    }

    @AsyncTest(threads = 4, invocations = 4, failOn = FailOn.NONE, licenseMockMode = true,
        timeoutMs = 60_000, includes = [DetectorType.SHARED_COLLECTIONS])
    fun aListIsCopiedUnderTheLock() {
        assertTrue(snapshots.addThenSnapshotUnderTheLock() > 0)
    }
}
