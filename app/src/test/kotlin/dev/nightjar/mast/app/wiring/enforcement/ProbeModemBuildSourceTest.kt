package dev.nightjar.mast.app.wiring.enforcement

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.backend.bridgeclient.health.DiagProbe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.ProbeReport
import org.junit.Test
import java.io.IOException
import kotlin.test.assertFailsWith

class ProbeModemBuildSourceTest {

    private class CountingProbe(var next: () -> ProbeReport?) : DiagProbe {
        var calls = 0

        override suspend fun probe(): ProbeReport? {
            calls++
            return next()
        }
    }

    private fun report(build: String) = ProbeReport(chipset = "test-chip", ext_build_id = build)

    @Test
    fun givesTheTrimmedBuildFromTheProbeReport() = runTest {
        val source = ProbeModemBuildSource(CountingProbe { report("  TEST.BUILD.1\n") })
        assertThat(source.currentBuild()).isEqualTo("TEST.BUILD.1")
    }

    @Test
    fun keepsTheFirstBuildAndDoesNotProbeAgain() = runTest {
        val probe = CountingProbe { report("TEST.BUILD.1") }
        val source = ProbeModemBuildSource(probe)
        repeat(3) { assertThat(source.currentBuild()).isEqualTo("TEST.BUILD.1") }
        assertThat(probe.calls).isEqualTo(1)
    }

    @Test
    fun noReportIsNotKnownAndTheNextCallProbesAgain() = runTest {
        val probe = CountingProbe { null }
        val source = ProbeModemBuildSource(probe)
        assertThat(source.currentBuild()).isNull()
        probe.next = { report("TEST.BUILD.2") }
        assertThat(source.currentBuild()).isEqualTo("TEST.BUILD.2")
        assertThat(probe.calls).isEqualTo(2)
    }

    @Test
    fun anEmptyOrBlankBuildIsNotKnown() = runTest {
        for (build in listOf("", "   ", "\n")) {
            val probe = CountingProbe { report(build) }
            val source = ProbeModemBuildSource(probe)
            assertThat(source.currentBuild()).isNull()
            assertThat(source.currentBuild()).isNull()
            assertThat(probe.calls).isEqualTo(2)
        }
    }

    @Test
    fun aBuildThatIsTooLongIsNotKnown() = runTest {
        val longest = "B".repeat(ProbeModemBuildSource.MAX_BUILD_CHARS)
        assertThat(ProbeModemBuildSource(CountingProbe { report(longest) }).currentBuild()).isEqualTo(longest)
        assertThat(ProbeModemBuildSource(CountingProbe { report(longest + "B") }).currentBuild()).isNull()
    }

    @Test
    fun aProbeErrorIsNotKnown() = runTest {
        val probe = CountingProbe { throw IOException("bridge down") }
        val source = ProbeModemBuildSource(probe)
        assertThat(source.currentBuild()).isNull()
        probe.next = { report("TEST.BUILD.3") }
        assertThat(source.currentBuild()).isEqualTo("TEST.BUILD.3")
    }

    @Test
    fun aCancellationIsPassedOn() = runTest {
        val source = ProbeModemBuildSource(CountingProbe { throw CancellationException("stopped") })
        assertFailsWith<CancellationException> { source.currentBuild() }
    }

    @Test
    fun callsAtTheSameTimeProbeOnce() = runTest {
        var calls = 0
        val probe = DiagProbe {
            calls++
            delay(100L)
            report("TEST.BUILD.4")
        }
        val source = ProbeModemBuildSource(probe)
        val builds = List(4) { async { source.currentBuild() } }.awaitAll()
        assertThat(builds).containsExactly("TEST.BUILD.4", "TEST.BUILD.4", "TEST.BUILD.4", "TEST.BUILD.4")
        assertThat(calls).isEqualTo(1)
    }
}
