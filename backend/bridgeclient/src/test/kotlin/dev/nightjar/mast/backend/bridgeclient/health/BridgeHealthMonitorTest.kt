package dev.nightjar.mast.backend.bridgeclient.health

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeHealth
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeReasons
import dev.nightjar.mast.backend.bridgeclient.ipc.BridgeState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.ProbeReport
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class BridgeHealthMonitorTest {

    /** A fake `su` runner: it answers from a script, one result per check. */
    private class FakeSuRunner(vararg results: RootCheck) : RootAccess {
        private val script = ArrayDeque(results.toList())
        var calls = 0
        var throwOnCheck: Exception? = null
        var hang = false

        override suspend fun check(): RootCheck {
            calls++
            throwOnCheck?.let { throw it }
            if (hang) awaitCancellation()
            return script.removeFirstOrNull() ?: RootCheck.UNKNOWN
        }
    }

    /** A fake bridge connection whose status the test sets. */
    private class FakeConnection : BridgeConnection {
        val flow = MutableStateFlow(BridgeHealth.INITIAL)
        var starts = 0
        var stops = 0
        override val health: StateFlow<BridgeHealth> get() = flow

        override fun start() {
            starts++
        }

        override suspend fun stop() {
            stops++
            flow.value = BridgeHealth(BridgeState.STOPPED, BridgeReasons.STOPPED)
        }
    }

    /**
     * A fake bridge probe. Each call takes the next answer when it starts, then waits for [gate]
     * when one is set. An exception answer is thrown.
     */
    private class FakeProbe : DiagProbe {
        val answers = ArrayDeque<Any?>()
        var calls = 0
        var gate: CompletableDeferred<Unit>? = null

        override suspend fun probe(): ProbeReport? {
            calls++
            val next = answers.removeFirstOrNull()
            gate?.await()
            return when (next) {
                is Exception -> throw next
                is ProbeReport -> next
                else -> null
            }
        }
    }

    private val withDiag = ProbeReport(
        chipset = "test",
        qrtr_services = listOf(ProbeReport.QrtrService(service = DiagDetection.DIAG_QRTR_SERVICE, version = 1)),
    )

    // Only QMI services on the modem router (for example network access and device management).
    private val withoutDiag = ProbeReport(
        chipset = "test",
        qrtr_services = listOf(
            ProbeReport.QrtrService(service = 3, version = 1),
            ProbeReport.QrtrService(service = 2, version = 1),
        ),
        diag_reachable = false,
        efs_readable = true,
    )

    private fun up(session: Long) = BridgeHealth(BridgeState.UP, sessionId = session, capabilities = listOf("bridge.running"))

    private fun TestScope.monitor(
        su: FakeSuRunner,
        connection: FakeConnection = FakeConnection(),
        probe: FakeProbe = FakeProbe(),
    ) = BridgeHealthMonitor(
        rootAccess = su,
        connection = connection,
        diagProbe = probe,
        scope = backgroundScope,
        rootCheckTimeoutMs = 1_000L,
        probeTimeoutMs = 1_000L,
    )

    @Test
    fun startsUnknown() = runTest {
        val m = monitor(FakeSuRunner(RootCheck.GRANTED))

        assertThat(m.availability.value).isEqualTo(BridgeAvailability.INITIAL)
        assertThat(m.availability.value.degraded).isFalse()
        assertThat(m.availability.value.bridgeUp).isFalse()
    }

    @Test
    fun deniedSuPublishesNoRootAndDoesNotStartTheBridge() = runTest {
        val connection = FakeConnection()
        val probe = FakeProbe()
        val m = monitor(FakeSuRunner(RootCheck.DENIED), connection, probe)

        m.start()
        runCurrent()

        val a = m.availability.value
        assertThat(a.state).isEqualTo(BridgeAvailabilityState.NO_ROOT)
        assertThat(a.reason).isEqualTo(BridgeAvailabilityReasons.NO_ROOT)
        assertThat(a.rootCheck).isEqualTo(RootCheck.DENIED)
        assertThat(a.degraded).isTrue()
        assertThat(connection.starts).isEqualTo(0)
        assertThat(probe.calls).isEqualTo(0)
    }

    @Test
    fun absentSuPublishesNoRoot() = runTest {
        val connection = FakeConnection()
        val m = monitor(FakeSuRunner(RootCheck.ABSENT), connection)

        m.start()
        runCurrent()

        assertThat(m.availability.value.state).isEqualTo(BridgeAvailabilityState.NO_ROOT)
        assertThat(m.availability.value.rootCheck).isEqualTo(RootCheck.ABSENT)
        assertThat(connection.starts).isEqualTo(0)
    }

    @Test
    fun aRootCheckThatThrowsCountsAsNoRoot() = runTest {
        val su = FakeSuRunner().apply { throwOnCheck = IOException("su crashed") }
        val connection = FakeConnection()
        val m = monitor(su, connection)

        m.start()
        runCurrent()

        assertThat(m.availability.value.state).isEqualTo(BridgeAvailabilityState.NO_ROOT)
        assertThat(m.availability.value.rootCheck).isEqualTo(RootCheck.UNKNOWN)
        assertThat(connection.starts).isEqualTo(0)
    }

    @Test
    fun aRootCheckThatHangsTimesOutAsNoRoot() = runTest {
        val su = FakeSuRunner().apply { hang = true }
        val connection = FakeConnection()
        val m = monitor(su, connection)

        m.start()
        advanceTimeBy(999L)
        assertThat(m.availability.value.state).isEqualTo(BridgeAvailabilityState.UNKNOWN)
        advanceTimeBy(2L)
        runCurrent()

        assertThat(m.availability.value.state).isEqualTo(BridgeAvailabilityState.NO_ROOT)
        assertThat(m.availability.value.rootCheck).isEqualTo(RootCheck.UNKNOWN)
        assertThat(connection.starts).isEqualTo(0)
    }

    @Test
    fun grantedRootStartsTheBridgeAndAConfirmedDiagGivesUp() = runTest {
        val connection = FakeConnection()
        val probe = FakeProbe().apply { answers.add(withDiag) }
        val m = monitor(FakeSuRunner(RootCheck.GRANTED), connection, probe)

        m.start()
        runCurrent()
        assertThat(connection.starts).isEqualTo(1)
        assertThat(m.availability.value.state).isEqualTo(BridgeAvailabilityState.CONNECTING)

        connection.flow.value = up(1L)
        runCurrent()

        val a = m.availability.value
        assertThat(a.state).isEqualTo(BridgeAvailabilityState.UP)
        assertThat(a.diag).isEqualTo(DiagPresence.PRESENT)
        assertThat(a.rootCheck).isEqualTo(RootCheck.GRANTED)
        assertThat(a.bridgeUp).isTrue()
        assertThat(a.degraded).isFalse()
        assertThat(probe.calls).isEqualTo(1)
    }

    @Test
    fun aBridgeWithoutTheDiagServicePublishesNoDiag() = runTest {
        val connection = FakeConnection()
        val probe = FakeProbe().apply { answers.add(withoutDiag) }
        val m = monitor(FakeSuRunner(RootCheck.GRANTED), connection, probe)

        m.start()
        runCurrent()
        connection.flow.value = up(1L)
        runCurrent()

        val a = m.availability.value
        assertThat(a.state).isEqualTo(BridgeAvailabilityState.NO_DIAG)
        assertThat(a.reason).isEqualTo(BridgeAvailabilityReasons.NO_DIAG)
        assertThat(a.diag).isEqualTo(DiagPresence.ABSENT)
        assertThat(a.bridgeUp).isTrue()
        assertThat(a.degraded).isTrue()
    }

    @Test
    fun theDiagStateIsUnknownUntilTheProbeAnswers() = runTest {
        val connection = FakeConnection()
        val gate = CompletableDeferred<Unit>()
        val probe = FakeProbe().apply {
            answers.add(withoutDiag)
            this.gate = gate
        }
        val m = monitor(FakeSuRunner(RootCheck.GRANTED), connection, probe)

        m.start()
        runCurrent()
        connection.flow.value = up(1L)
        advanceTimeBy(10L)

        assertThat(m.availability.value.state).isEqualTo(BridgeAvailabilityState.UP)
        assertThat(m.availability.value.diag).isEqualTo(DiagPresence.UNKNOWN)

        gate.complete(Unit)
        runCurrent()
        assertThat(m.availability.value.state).isEqualTo(BridgeAvailabilityState.NO_DIAG)
    }

    @Test
    fun aFailedProbeGivesNoAnswerAndTheStateStaysUp() = runTest {
        val connection = FakeConnection()
        val probe = FakeProbe().apply { answers.add(null) }
        val m = monitor(FakeSuRunner(RootCheck.GRANTED), connection, probe)

        m.start()
        runCurrent()
        connection.flow.value = up(1L)
        runCurrent()

        assertThat(m.availability.value.state).isEqualTo(BridgeAvailabilityState.UP)
        assertThat(m.availability.value.diag).isEqualTo(DiagPresence.NO_ANSWER)
    }

    @Test
    fun aProbeThatThrowsGivesNoAnswer() = runTest {
        val connection = FakeConnection()
        val probe = FakeProbe().apply { answers.add(IOException("socket closed")) }
        val m = monitor(FakeSuRunner(RootCheck.GRANTED), connection, probe)

        m.start()
        runCurrent()
        connection.flow.value = up(1L)
        runCurrent()

        assertThat(m.availability.value.state).isEqualTo(BridgeAvailabilityState.UP)
        assertThat(m.availability.value.diag).isEqualTo(DiagPresence.NO_ANSWER)
    }

    @Test
    fun aProbeThatHangsTimesOutAsNoAnswer() = runTest {
        val connection = FakeConnection()
        val probe = FakeProbe().apply { gate = CompletableDeferred() }
        val m = monitor(FakeSuRunner(RootCheck.GRANTED), connection, probe)

        m.start()
        runCurrent()
        connection.flow.value = up(1L)
        advanceTimeBy(1_001L)
        runCurrent()

        assertThat(m.availability.value.state).isEqualTo(BridgeAvailabilityState.UP)
        assertThat(m.availability.value.diag).isEqualTo(DiagPresence.NO_ANSWER)
    }

    @Test
    fun aNewSessionProbesAgainAndTheOldAnswerIsDropped() = runTest {
        val connection = FakeConnection()
        val gate = CompletableDeferred<Unit>()
        val probe = FakeProbe().apply {
            answers.add(withoutDiag)
            answers.add(withDiag)
            this.gate = gate
        }
        val m = monitor(FakeSuRunner(RootCheck.GRANTED), connection, probe)

        m.start()
        runCurrent()
        connection.flow.value = up(1L)
        advanceTimeBy(10L)
        // The first session ends before its probe answers; the second session starts.
        connection.flow.value = BridgeHealth(BridgeState.DOWN, BridgeReasons.SOCKET_CLOSED)
        advanceTimeBy(10L)
        connection.flow.value = up(2L)
        advanceTimeBy(10L)
        gate.complete(Unit)
        runCurrent()

        assertThat(probe.calls).isEqualTo(2)
        assertThat(m.availability.value.state).isEqualTo(BridgeAvailabilityState.UP)
        assertThat(m.availability.value.diag).isEqualTo(DiagPresence.PRESENT)
    }

    @Test
    fun theSameSessionIsProbedOnce() = runTest {
        val connection = FakeConnection()
        val probe = FakeProbe().apply { answers.add(withDiag) }
        val m = monitor(FakeSuRunner(RootCheck.GRANTED), connection, probe)

        m.start()
        runCurrent()
        connection.flow.value = up(1L)
        runCurrent()
        // A health frame changes the status but not the session.
        connection.flow.value = up(1L).copy(bridgeVersion = "1.0")
        runCurrent()

        assertThat(probe.calls).isEqualTo(1)
        assertThat(m.availability.value.diag).isEqualTo(DiagPresence.PRESENT)
    }

    @Test
    fun aLostConnectionShowsDownWithTheClientReason() = runTest {
        val connection = FakeConnection()
        val probe = FakeProbe().apply { answers.add(withoutDiag) }
        val m = monitor(FakeSuRunner(RootCheck.GRANTED), connection, probe)

        m.start()
        runCurrent()
        connection.flow.value = up(1L)
        runCurrent()
        connection.flow.value = BridgeHealth(BridgeState.DOWN, BridgeReasons.PEER_DOWN)
        runCurrent()

        val a = m.availability.value
        assertThat(a.state).isEqualTo(BridgeAvailabilityState.DOWN)
        assertThat(a.reason).isEqualTo(BridgeReasons.PEER_DOWN)
        // DIAG presence is a property of the device: the last answer stays until the next probe.
        assertThat(a.diag).isEqualTo(DiagPresence.ABSENT)
        assertThat(a.bridgeUp).isFalse()
    }

    @Test
    fun aRefusedBridgeShowsRefused() = runTest {
        val connection = FakeConnection()
        val m = monitor(FakeSuRunner(RootCheck.GRANTED), connection)

        m.start()
        runCurrent()
        connection.flow.value = BridgeHealth(BridgeState.REFUSED, BridgeReasons.API_MISMATCH)
        runCurrent()

        assertThat(m.availability.value.state).isEqualTo(BridgeAvailabilityState.REFUSED)
        assertThat(m.availability.value.reason).isEqualTo(BridgeReasons.API_MISMATCH)
    }

    @Test
    fun rootGrantedLaterStartsTheBridgeWithoutARestart() = runTest {
        val su = FakeSuRunner(RootCheck.DENIED, RootCheck.GRANTED)
        val connection = FakeConnection()
        val probe = FakeProbe().apply { answers.add(withDiag) }
        val m = monitor(su, connection, probe)

        m.start()
        runCurrent()
        assertThat(m.availability.value.state).isEqualTo(BridgeAvailabilityState.NO_ROOT)

        val after = m.recheckRoot()
        assertThat(after.state).isEqualTo(BridgeAvailabilityState.CONNECTING)
        assertThat(connection.starts).isEqualTo(1)

        connection.flow.value = up(1L)
        runCurrent()
        assertThat(m.availability.value.state).isEqualTo(BridgeAvailabilityState.UP)
        assertThat(su.calls).isEqualTo(2)
    }

    @Test
    fun recheckWhileTheBridgeRunsDoesNothing() = runTest {
        val su = FakeSuRunner(RootCheck.GRANTED, RootCheck.GRANTED)
        val connection = FakeConnection()
        val m = monitor(su, connection)

        m.start()
        runCurrent()
        m.recheckRoot()

        assertThat(su.calls).isEqualTo(1)
        assertThat(connection.starts).isEqualTo(1)
    }

    @Test
    fun aSecondStartDoesNotCheckRootAgain() = runTest {
        val su = FakeSuRunner(RootCheck.DENIED, RootCheck.GRANTED)
        val m = monitor(su)

        m.start()
        m.start()
        runCurrent()

        assertThat(su.calls).isEqualTo(1)
        assertThat(m.availability.value.state).isEqualTo(BridgeAvailabilityState.NO_ROOT)
    }

    @Test
    fun stopStopsTheBridgeAndLaterUpdatesAreIgnored() = runTest {
        val connection = FakeConnection()
        val su = FakeSuRunner(RootCheck.GRANTED, RootCheck.GRANTED)
        val m = monitor(su, connection, FakeProbe().apply { answers.add(withDiag) })

        m.start()
        runCurrent()
        connection.flow.value = up(1L)
        runCurrent()
        m.stop()
        connection.flow.value = up(2L)
        runCurrent()

        assertThat(connection.stops).isEqualTo(1)
        assertThat(m.availability.value.state).isEqualTo(BridgeAvailabilityState.STOPPED)
        assertThat(m.recheckRoot().state).isEqualTo(BridgeAvailabilityState.STOPPED)
        assertThat(su.calls).isEqualTo(1)
    }

    @Test
    fun stopWithoutRootDoesNotTouchTheBridge() = runTest {
        val connection = FakeConnection()
        val m = monitor(FakeSuRunner(RootCheck.DENIED), connection)

        m.start()
        runCurrent()
        m.stop()

        assertThat(connection.stops).isEqualTo(0)
        assertThat(m.availability.value.state).isEqualTo(BridgeAvailabilityState.STOPPED)
        assertThat(m.availability.value.rootCheck).isEqualTo(RootCheck.DENIED)
    }

    private fun upWith(session: Long, f3: Int = 0, meta: Int = 0, modem: String? = "running") = BridgeHealth(
        BridgeState.UP,
        sessionId = session,
        capabilities = listOf("bridge.running"),
        status = nightjar.contract.v1.Health(
            decoder = nightjar.contract.v1.DecoderStats(f3_total = f3, meta_total = meta),
            remoteproc_state = modem.orEmpty(),
        ),
    )

    @Test
    fun decoderFramesProveDiagAfterAProbeGaveNoAnswer() = runTest {
        val connection = FakeConnection()
        val probe = FakeProbe().apply { answers.add(IOException("modem restarting")) }
        val m = monitor(FakeSuRunner(RootCheck.GRANTED), connection, probe)
        m.start()
        runCurrent()
        connection.flow.value = up(1L)
        runCurrent()
        assertThat(m.availability.value.diag).isEqualTo(DiagPresence.NO_ANSWER)

        connection.flow.value = upWith(1L, f3 = 40, meta = 8)
        runCurrent()

        assertThat(m.availability.value.diag).isEqualTo(DiagPresence.PRESENT)
        assertThat(m.availability.value.state).isEqualTo(BridgeAvailabilityState.UP)
    }

    @Test
    fun aLateProbeFailureDoesNotUndoFrameEvidence() = runTest {
        val connection = FakeConnection()
        val gate = CompletableDeferred<Unit>()
        val probe = FakeProbe().apply {
            answers.add(withoutDiag)
            this.gate = gate
        }
        val m = monitor(FakeSuRunner(RootCheck.GRANTED), connection, probe)
        m.start()
        runCurrent()
        connection.flow.value = up(1L)
        runCurrent()
        connection.flow.value = upWith(1L, f3 = 5)
        runCurrent()
        gate.complete(Unit)
        runCurrent()

        assertThat(m.availability.value.diag).isEqualTo(DiagPresence.PRESENT)
    }

    @Test
    fun aModemThatComesBackProbesAgainAfterNoAnswer() = runTest {
        val connection = FakeConnection()
        val probe = FakeProbe().apply {
            answers.add(null)
            answers.add(withDiag)
        }
        val m = monitor(FakeSuRunner(RootCheck.GRANTED), connection, probe)
        m.start()
        runCurrent()
        connection.flow.value = upWith(1L, modem = "running")
        runCurrent()
        assertThat(m.availability.value.diag).isEqualTo(DiagPresence.NO_ANSWER)
        connection.flow.value = upWith(1L, modem = "offline")
        runCurrent()
        assertThat(probe.calls).isEqualTo(1)

        connection.flow.value = upWith(1L, modem = "running")
        runCurrent()

        assertThat(probe.calls).isEqualTo(2)
        assertThat(m.availability.value.diag).isEqualTo(DiagPresence.PRESENT)
    }

    @Test
    fun aKeptNoAnswerStaysWhenNothingNewHappens() = runTest {
        val connection = FakeConnection()
        val probe = FakeProbe().apply { answers.add(null) }
        val m = monitor(FakeSuRunner(RootCheck.GRANTED), connection, probe)
        m.start()
        runCurrent()
        connection.flow.value = upWith(1L, modem = "running")
        runCurrent()
        connection.flow.value = upWith(1L, modem = "running")
        runCurrent()

        assertThat(probe.calls).isEqualTo(1)
        assertThat(m.availability.value.diag).isEqualTo(DiagPresence.NO_ANSWER)
    }
}
