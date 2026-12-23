package se.deversity.asynctest.fixture

import com.example.kotlincoroutines.CancellationLoops
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import se.deversity.asynctest.AsyncFindings
import se.deversity.asynctest.AsyncTest
import se.deversity.asynctest.DetectorType
import se.deversity.asynctest.FailOn

/**
 * A coroutine that catches its own cancellation and goes on is reported with nothing recorded
 * (#2192), from real kotlinc state machines: a `catch (e: Exception)` around `delay` and a
 * `runCatching` both fire, and the same catch rethrowing, or catching a cancelled child's
 * cancellation under an active parent, stay silent. Runs in the coroutine-fields execution, since
 * the woven coroutine step is what settles a catch.
 */
class KotlinCancellationSwallowingTest {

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
                val swallowed = findings.violationsFrom("CoroutineCancellationSwallowing")
                    .joinToString("\n") { it.message() + " " + it.attributes() }
                assertTrue(swallowed.contains("swallowingPoller"),
                    "catch (e: Exception) around delay swallowed the loop's own cancellation: $swallowed")
                assertTrue(swallowed.contains("runCatchingPoller"),
                    "runCatching around delay swallowed it too: $swallowed")
                assertFalse(swallowed.contains("rethrowingPoller"),
                    "the catch that rethrows a CancellationException let it leave: $swallowed")
                assertFalse(swallowed.contains("recoveringFromACancelledChild"),
                    "a cancelled child's cancellation caught under an active parent is recovery: $swallowed")
            } finally {
                findings.close()
            }
        }
    }

    private val loops = CancellationLoops()

    @AsyncTest(threads = 2, invocations = 3, failOn = FailOn.NONE, licenseMockMode = true,
        timeoutMs = 60_000, includes = [DetectorType.COROUTINE_CANCELLATION_SWALLOWING])
    fun swallowingPoller() {
        assertEquals(CancellationLoops.TURNS, loops.swallowingPoller(),
            "the cancelled loop ran every turn, so the cancellation was swallowed")
    }

    @AsyncTest(threads = 2, invocations = 3, failOn = FailOn.NONE, licenseMockMode = true,
        timeoutMs = 60_000, includes = [DetectorType.COROUTINE_CANCELLATION_SWALLOWING])
    fun runCatchingPoller() {
        assertEquals(CancellationLoops.TURNS, loops.runCatchingPoller())
    }

    @AsyncTest(threads = 2, invocations = 3, failOn = FailOn.NONE, licenseMockMode = true,
        timeoutMs = 60_000, includes = [DetectorType.COROUTINE_CANCELLATION_SWALLOWING])
    fun rethrowingPoller() {
        assertEquals(0, loops.rethrowingPoller(), "the cancelled loop stopped in its first turn")
    }

    @AsyncTest(threads = 2, invocations = 3, failOn = FailOn.NONE, licenseMockMode = true,
        timeoutMs = 60_000, includes = [DetectorType.COROUTINE_CANCELLATION_SWALLOWING])
    fun recoveringFromACancelledChild() {
        assertEquals(-1, loops.recoveringFromACancelledChild())
    }
}
