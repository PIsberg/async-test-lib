package se.deversity.asynctest.fixture

import com.example.kotlincoroutines.FlowsAndChannels
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.cancel
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInfo
import org.junit.jupiter.api.function.Executable
import se.deversity.asynctest.AsyncFindings
import se.deversity.asynctest.AsyncTest
import se.deversity.asynctest.DetectorType
import se.deversity.asynctest.FailOn

/**
 * Overlapping emits on one FlowCollector, and a producer left suspended in send on a channel nobody
 * closed, are reported with nothing recorded (#2194), from real kotlinc call sites. The same
 * collector emitted into one at a time, merge, a MutableSharedFlow, a cancelled or closed channel,
 * and produce { } with a consumer that reads everything stay silent. The same two shapes on kotlinx's
 * shared Default workers are reported too, since the coroutines were started from the run's thread
 * (#2202), and so are a `produce` nobody receives from and a flowOn's upstream, whose coroutines
 * kotlinx starts itself (#2205); their twins stay silent, and so does a consumer a singleton starts
 * for the life of the process. Runs in the coroutine-fields execution, since the woven coroutine step
 * is what ends a suspended call, and again in coroutine-starts, where only the test's own package is
 * in includes= and kotlinx's start is woven regardless.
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
            // Every Default worker started here, outside any run: a worker a run's woven Thread.start
            // starts works for that run, which would hear the OnDefault cases without #2202.
            runBlocking {
                repeat(4 * Runtime.getRuntime().availableProcessors()) {
                    launch(Dispatchers.Default) { Thread.sleep(20) }
                }
            }
            val core = maxOf(2, Runtime.getRuntime().availableProcessors())
            val started = Thread.getAllStackTraces().keys.count { it.name.startsWith("DefaultDispatcher-worker") }
            assertTrue(started >= core, "the warm-up started $started of the $core core Default workers; "
                + "one a run starts works for that run, so the OnDefault cases would pass without #2202")
        }

        @JvmStatic
        @AfterAll
        fun judge() {
            try {
                val overlapping = listOf("twoProducersIntoOneCollector", "twoProducersOnDefault",
                    "twoProducersUpstreamOfFlowOn").map { test -> Executable {
                        val emits = byTest[test].orEmpty()
                        assertTrue(emits.isNotEmpty() && emits.all { it.contains("Concurrent emit on FlowCollector") },
                            "$test: the two producers sharing one collector overlap inside emit: $emits")
                    } }
                val left = listOf("abandonedSender", "abandonedSenderOnDefault", "abandonedProduceOnDefault").map { test ->
                    Executable {
                        val stuck = byTest[test].orEmpty()
                        assertTrue(stuck.isNotEmpty() && stuck.all { it.contains("Stuck channel waiter") && it.contains("still in send") },
                            "$test: the abandoned producer is left suspended in send: $stuck")
                    }
                }
                val firing = setOf("twoProducersIntoOneCollector", "abandonedSender", "twoProducersOnDefault",
                    "abandonedSenderOnDefault", "twoProducersUpstreamOfFlowOn", "abandonedProduceOnDefault")
                val silent = byTest.filterKeys { it !in firing }
                val quiet = silent.map { (test, found) -> Executable { assertTrue(found.isEmpty(), "$test is correct: $found") } }
                assertAll(overlapping + left + quiet
                    + Executable { assertEquals(14, silent.size, "every silent case ran: ${silent.keys}") })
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
    fun abandonedSenderOnDefault() {
        fixture.abandonedSenderOnDefault()
    }

    @AsyncTest(threads = 2, invocations = 3, failOn = FailOn.NONE, licenseMockMode = true,
        timeoutMs = 60_000, includes = [DetectorType.KOTLIN_FLOW_AND_CHANNEL_CONCURRENCY])
    fun cancelledChannelOnDefault() {
        fixture.cancelledChannelOnDefault()
    }

    @AsyncTest(threads = 2, invocations = 3, failOn = FailOn.NONE, licenseMockMode = true,
        timeoutMs = 60_000, includes = [DetectorType.KOTLIN_FLOW_AND_CHANNEL_CONCURRENCY])
    fun closedInBlockingOnDefault() {
        fixture.closedInBlockingOnDefault()
    }

    @AsyncTest(threads = 2, invocations = 3, failOn = FailOn.NONE, licenseMockMode = true,
        timeoutMs = 60_000, includes = [DetectorType.KOTLIN_FLOW_AND_CHANNEL_CONCURRENCY])
    fun twoProducersOnDefault() {
        assertEquals(2, fixture.twoProducersOnDefault())
    }

    @AsyncTest(threads = 2, invocations = 3, failOn = FailOn.NONE, licenseMockMode = true,
        timeoutMs = 60_000, includes = [DetectorType.KOTLIN_FLOW_AND_CHANNEL_CONCURRENCY])
    fun oneEmitAtATimeOnDefault() {
        assertEquals(2, fixture.oneEmitAtATimeOnDefault())
    }

    @AsyncTest(threads = 2, invocations = 3, failOn = FailOn.NONE, licenseMockMode = true,
        timeoutMs = 60_000, includes = [DetectorType.KOTLIN_FLOW_AND_CHANNEL_CONCURRENCY])
    fun abandonedProduceOnDefault() {
        fixture.abandonedProduceOnDefault()
    }

    @AsyncTest(threads = 2, invocations = 3, failOn = FailOn.NONE, licenseMockMode = true,
        timeoutMs = 60_000, includes = [DetectorType.KOTLIN_FLOW_AND_CHANNEL_CONCURRENCY])
    fun cancelledProduceOnDefault() {
        fixture.cancelledProduceOnDefault()
    }

    @AsyncTest(threads = 2, invocations = 3, failOn = FailOn.NONE, licenseMockMode = true,
        timeoutMs = 60_000, includes = [DetectorType.KOTLIN_FLOW_AND_CHANNEL_CONCURRENCY])
    fun twoProducersUpstreamOfFlowOn() {
        assertEquals(2, fixture.twoProducersUpstreamOfFlowOn())
    }

    @AsyncTest(threads = 2, invocations = 3, failOn = FailOn.NONE, licenseMockMode = true,
        timeoutMs = 60_000, includes = [DetectorType.KOTLIN_FLOW_AND_CHANNEL_CONCURRENCY])
    fun oneEmitAtATimeUpstreamOfFlowOn() {
        assertEquals(2, fixture.oneEmitAtATimeUpstreamOfFlowOn())
    }

    @AsyncTest(threads = 2, invocations = 3, failOn = FailOn.NONE, licenseMockMode = true,
        timeoutMs = 60_000, includes = [DetectorType.KOTLIN_FLOW_AND_CHANNEL_CONCURRENCY])
    fun mergedHandWrittenFlows() {
        assertEquals(3, fixture.mergedHandWrittenFlows())
    }

    @AsyncTest(threads = 2, invocations = 3, failOn = FailOn.NONE, licenseMockMode = true,
        timeoutMs = 60_000, includes = [DetectorType.KOTLIN_FLOW_AND_CHANNEL_CONCURRENCY])
    fun singletonsConsumer() {
        fixture.singletonsConsumer()
    }

    @AsyncTest(threads = 2, invocations = 3, failOn = FailOn.NONE, licenseMockMode = true,
        timeoutMs = 60_000, includes = [DetectorType.KOTLIN_FLOW_AND_CHANNEL_CONCURRENCY])
    fun singletonsUnconfinedConsumer() {
        fixture.singletonsUnconfinedConsumer()
    }

    @AsyncTest(threads = 2, invocations = 3, failOn = FailOn.NONE, licenseMockMode = true,
        timeoutMs = 60_000, includes = [DetectorType.KOTLIN_FLOW_AND_CHANNEL_CONCURRENCY])
    fun producedAndConsumed() {
        assertEquals(3, fixture.producedAndConsumed())
    }
}
