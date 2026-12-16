package se.deversity.asynctest.fixture

import com.example.kotlincoroutines.FlowsAndChannels
import kotlinx.coroutines.cancel
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInfo
import se.deversity.asynctest.AsyncFindings
import se.deversity.asynctest.AsyncTest
import se.deversity.asynctest.DetectorType
import se.deversity.asynctest.FailOn

/**
 * Overlapping emits on one FlowCollector, and a producer left suspended in send on a channel nobody
 * closed, are reported with nothing recorded (#2194), from real kotlinc call sites. The same
 * collector emitted into one at a time, merge, a MutableSharedFlow, a cancelled or closed channel,
 * and produce { } with a consumer that reads everything stay silent. Runs in the coroutine-fields
 * execution, since the woven coroutine step is what ends a suspended call.
 */
class KotlinFlowAndChannelConcurrencyTest {

    companion object {
        private lateinit var findings: AsyncFindings
        private val fixture = FlowsAndChannels()

        /** Each test's findings, by the test that ran: a finding names a collector or channel, not a test. */
        private val byTest = LinkedHashMap<String, List<String>>()
        private var seen = 0

        @JvmStatic
        @BeforeAll
        fun collect() {
            findings = AsyncFindings.collect()
        }

        @JvmStatic
        @AfterAll
        fun judge() {
            try {
                val emits = byTest["twoProducersIntoOneCollector"].orEmpty()
                assertTrue(emits.isNotEmpty() && emits.all { it.contains("Concurrent emit on FlowCollector") },
                    "the two producers sharing one collector overlap inside emit: $byTest")
                val stuck = byTest["abandonedSender"].orEmpty()
                assertTrue(stuck.isNotEmpty() && stuck.all { it.contains("Stuck channel waiter") && it.contains("still in send") },
                    "the abandoned producer is left suspended in send: $byTest")
                val silent = byTest.filterKeys { it != "twoProducersIntoOneCollector" && it != "abandonedSender" }
                assertEquals(6, silent.size, "every silent case ran: $byTest")
                assertTrue(silent.values.all { it.isEmpty() }, "one emit at a time, merge, a SharedFlow, a "
                    + "cancelled or closed channel and a consumed produce are not findings: $silent")
            } finally {
                findings.close()
                fixture.abandoned.forEach { it.cancel() }
            }
        }
    }

    /** Runs after the test's whole run has been analysed: what arrived since the last one is its own. */
    @AfterEach
    fun attribute(info: TestInfo) {
        val all = findings.violationsFrom("KotlinFlowAndChannelConcurrency")
        byTest[info.testMethod.get().name] = all.drop(seen).map { it.message() + " " + it.attributes() }
        seen = all.size
    }

    @AsyncTest(threads = 2, invocations = 3, failOn = FailOn.NONE, licenseMockMode = true,
        timeoutMs = 60_000, includes = [DetectorType.KOTLIN_FLOW_AND_CHANNEL_CONCURRENCY])
    fun twoProducersIntoOneCollector() {
        assertEquals(2, fixture.twoProducersIntoOneCollector())
    }

    @AsyncTest(threads = 2, invocations = 3, failOn = FailOn.NONE, licenseMockMode = true,
        timeoutMs = 60_000, includes = [DetectorType.KOTLIN_FLOW_AND_CHANNEL_CONCURRENCY])
    fun oneEmitAtATime() {
        assertEquals(2, fixture.oneEmitAtATime())
    }

    @AsyncTest(threads = 2, invocations = 3, failOn = FailOn.NONE, licenseMockMode = true,
        timeoutMs = 60_000, includes = [DetectorType.KOTLIN_FLOW_AND_CHANNEL_CONCURRENCY])
    fun mergedProducers() {
        assertEquals(2, fixture.mergedProducers())
    }

    @AsyncTest(threads = 2, invocations = 3, failOn = FailOn.NONE, licenseMockMode = true,
        timeoutMs = 60_000, includes = [DetectorType.KOTLIN_FLOW_AND_CHANNEL_CONCURRENCY])
    fun sharedFlowProducers() {
        fixture.sharedFlowProducers()
    }

    @AsyncTest(threads = 2, invocations = 3, failOn = FailOn.NONE, licenseMockMode = true,
        timeoutMs = 60_000, includes = [DetectorType.KOTLIN_FLOW_AND_CHANNEL_CONCURRENCY])
    fun abandonedSender() {
        fixture.abandonedSender()
    }

    @AsyncTest(threads = 2, invocations = 3, failOn = FailOn.NONE, licenseMockMode = true,
        timeoutMs = 60_000, includes = [DetectorType.KOTLIN_FLOW_AND_CHANNEL_CONCURRENCY])
    fun cancelledChannel() {
        fixture.cancelledChannel()
    }

    @AsyncTest(threads = 2, invocations = 3, failOn = FailOn.NONE, licenseMockMode = true,
        timeoutMs = 60_000, includes = [DetectorType.KOTLIN_FLOW_AND_CHANNEL_CONCURRENCY])
    fun closedChannel() {
        assertEquals(1, fixture.closedChannel())
    }

    @AsyncTest(threads = 2, invocations = 3, failOn = FailOn.NONE, licenseMockMode = true,
        timeoutMs = 60_000, includes = [DetectorType.KOTLIN_FLOW_AND_CHANNEL_CONCURRENCY])
    fun producedAndConsumed() {
        assertEquals(3, fixture.producedAndConsumed())
    }
}
