package se.deversity.asynctest.fixture

import com.example.kotlinfixture.Launches
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import se.deversity.asynctest.AsyncTestConfig
import se.deversity.asynctest.AsyncTestRunner
import se.deversity.asynctest.DetectorType

/**
 * A woven `launch` still active when the run ends is a leak (#2193), and the one a Kotlin `object`'s
 * initializer makes is not: it lives as long as its class, and the run only touched the class first
 * (#2205 review). This module's default agent options weave no static initializer (no `fields=true`),
 * so the launch hook has to see for itself that one is running, and to ask a later launch's `Job` whose
 * child it is (#2214).
 */
class KotlinCoroutineLeakTest {

    private val launches = Launches()

    @Test
    fun aCoroutineLeftRunningIsReported() {
        val found = leaks { launches.leave() }
        launches.stop()
        assertTrue(found.size == 1 && found[0].contains("Launches.leave"), "the abandoned launch: $found")
    }

    @Test
    fun aSingletonsConsumerIsNotReported() {
        val found = leaks { launches.useSingleton() }
        assertTrue(found.isEmpty(), "it runs for as long as its class does: $found")
    }

    @Test
    fun whatASingletonsCoroutineLaunchesOnARunsThreadIsNotReported() {
        val found = leaks { launches.wakeRelay() }
        assertTrue(found.isEmpty(), "a child of the singleton's coroutine, launched later (#2214): $found")
    }

    private fun leaks(body: () -> Unit): List<String> {
        val config = AsyncTestConfig.builder().threads(2).invocations(1)
            .includes(arrayOf(DetectorType.UNSTRUCTURED_COROUTINE_LEAK))
            .timeoutMs(60_000).licenseMockMode(true).build()
        return AsyncTestRunner.run(config, AsyncTestRunner.Body { body() })
            .violationsFrom("UnstructuredCoroutineLeak").map { it.message() + " " + it.attributes() }
    }
}
