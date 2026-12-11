package dev.nightjar.mast.backend.bridgeclient.health

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeHealth
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.Health
import nightjar.contract.v1.ProbeReport
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class CachingDiagProbeTest {

    private val report = ProbeReport(ext_build_id = "TEST.BUILD.1")

    private fun up(session: Long, modem: String = "running") =
        BridgeHealth(BridgeState.UP, sessionId = session, status = Health(remoteproc_state = modem))

    private class CountingProbe(var answer: () -> ProbeReport?) : DiagProbe {
        var calls = 0
        override suspend fun probe(): ProbeReport? {
            calls += 1
            return answer()
        }
    }

    @Test
    fun `one probe per session serves every caller`() = runTest {
        val health = MutableStateFlow(up(1))
        val source = CountingProbe { report }
        val probe = CachingDiagProbe(source, health, backgroundScope)
        runCurrent()

        repeat(50) { assertThat(probe.probe()).isEqualTo(report) }

        assertThat(source.calls).isEqualTo(1)
    }

    @Test
    fun `a new bridge session probes again`() = runTest {
        val health = MutableStateFlow(up(1))
        val source = CountingProbe { report }
        val probe = CachingDiagProbe(source, health, backgroundScope)
        runCurrent()
        probe.probe()

        health.value = up(2)
        runCurrent()
        probe.probe()
        probe.probe()

        assertThat(source.calls).isEqualTo(2)
    }

    @Test
    fun `a modem restart probes again`() = runTest {
        val health = MutableStateFlow(up(1))
        val source = CountingProbe { report }
        val probe = CachingDiagProbe(source, health, backgroundScope)
        runCurrent()
        probe.probe()

        health.value = up(1, modem = "offline")
        runCurrent()
        health.value = up(1, modem = "running")
        runCurrent()
        probe.probe()
        probe.probe()

        assertThat(source.calls).isEqualTo(2)
    }

    @Test
    fun `a failed probe is kept until a session, a modem run or the user changes it, with no timer`() = runTest {
        val health = MutableStateFlow(up(1))
        val source = CountingProbe { null }
        val probe = CachingDiagProbe(source, health, backgroundScope)
        runCurrent()

        repeat(20) { assertThat(probe.probe()).isNull() }
        assertThat(source.calls).isEqualTo(1)

        // A day later and still the same session: nothing probes again.
        testScheduler.advanceTimeBy(24L * 60 * 60 * 1000)
        source.answer = { report }
        assertThat(probe.probe()).isNull()
        assertThat(source.calls).isEqualTo(1)

        health.value = up(2)
        runCurrent()
        assertThat(probe.probe()).isEqualTo(report)
        assertThat(source.calls).isEqualTo(2)
    }

    @Test
    fun `a request of the user makes the next call probe once more`() = runTest {
        val health = MutableStateFlow(up(1))
        val source = CountingProbe { null }
        val probe = CachingDiagProbe(source, health, backgroundScope)
        runCurrent()
        assertThat(probe.probe()).isNull()
        assertThat(source.calls).isEqualTo(1)

        source.answer = { report }
        probe.requestFresh()

        assertThat(probe.probe()).isEqualTo(report)
        assertThat(probe.probe()).isEqualTo(report)
        assertThat(source.calls).isEqualTo(2)
    }

    @Test
    fun `a probe error is kept and passed on once`() = runTest {
        val health = MutableStateFlow(up(1))
        val source = CountingProbe { throw IOException("bridge down") }
        val probe = CachingDiagProbe(source, health, backgroundScope)
        runCurrent()

        val first = runCatching { probe.probe() }
        assertThat(first.exceptionOrNull()).isInstanceOf(IOException::class.java)
        assertThat(probe.probe()).isNull()
        assertThat(source.calls).isEqualTo(1)
    }
}
