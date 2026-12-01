package dev.nightjar.mast.recorder.runtime

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.service.platform.Clock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.MonitoringGap
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class RecorderControllerTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val bootA = "0f1e2d3c-4b5a-6978-8796-a5b4c3d2e1f0"
    private val bootB = "11111111-2222-3333-4444-555555555555"
    private val wallBase = 1_700_000_000_000L

    /** Elapsed and wall time follow the virtual clock of the test. */
    private class TestClock(
        private val scope: TestScope,
        private val elapsedBaseMs: Long,
        private val wallBaseMs: Long,
    ) : Clock {
        override fun elapsedNs(): Long = (elapsedBaseMs + scope.testScheduler.currentTime) * 1_000_000L
        override fun wallMs(): Long = wallBaseMs + scope.testScheduler.currentTime
    }

    private class MemoryHeartbeatStore(var stored: HeartbeatRead = HeartbeatRead.Missing) : HeartbeatStore {
        val written = mutableListOf<Heartbeat>()
        var failWrites = false

        override fun read(): HeartbeatRead = stored

        override fun write(heartbeat: Heartbeat) {
            if (failWrites) throw IOException("disk full")
            written += heartbeat
            stored = HeartbeatRead.Found(heartbeat)
        }
    }

    private class RecordingSink : MonitoringGapSink {
        val gaps = mutableListOf<RecorderGap>()
        var fail = false

        override suspend fun report(gap: RecorderGap) {
            if (fail) throw IOException("store closed")
            gaps += gap
        }
    }

    /** A component that runs until it is cancelled and counts its starts. */
    private class CountingComponent(override val name: String = "counting") : RecorderComponent {
        var starts = 0
        var active = false

        override suspend fun run() {
            starts++
            active = true
            try {
                awaitCancellation()
            } finally {
                active = false
            }
        }
    }

    private class FailingComponent : RecorderComponent {
        override val name: String = "failing"
        var runs = 0

        override suspend fun run() {
            runs++
            throw IllegalStateException("sampler failed")
        }
    }

    private fun TestScope.controller(
        components: List<RecorderComponent>,
        monitoring: Flow<Boolean> = MutableStateFlow(true),
        store: HeartbeatStore = MemoryHeartbeatStore(),
        sink: MonitoringGapSink = RecordingSink(),
        boot: String? = bootA,
        elapsedBaseMs: Long = 0L,
        restartTriggers: Flow<Unit> = emptyFlow(),
        exits: ProcessExitSource = NoProcessExits,
    ) = RecorderController(
        components = components,
        monitoringOn = monitoring,
        heartbeat = store,
        bootIdSource = { boot },
        gapSink = sink,
        clock = TestClock(this, elapsedBaseMs, wallBase),
        exits = exits,
        restartTriggers = restartTriggers,
    )

    @Test
    fun componentsStartAndStopWithMonitoring() = runTest {
        val monitoring = MutableStateFlow(false)
        val component = CountingComponent()
        val store = MemoryHeartbeatStore()
        val controller = controller(listOf(component), monitoring, store)
        controller.start(backgroundScope)
        runCurrent()
        assertThat(controller.running.value).isFalse()
        assertThat(component.starts).isEqualTo(0)

        monitoring.value = true
        runCurrent()
        assertThat(controller.running.value).isTrue()
        assertThat(component.active).isTrue()

        monitoring.value = false
        runCurrent()
        assertThat(controller.running.value).isFalse()
        assertThat(component.active).isFalse()
        assertThat(store.written.last().stopped).isTrue()

        monitoring.value = true
        runCurrent()
        assertThat(component.starts).isEqualTo(2)
    }

    @Test
    fun noTimerWritesAMarkAndOneMarkIsWrittenAtStart() = runTest {
        val store = MemoryHeartbeatStore()
        controller(emptyList(), store = store).start(backgroundScope)

        advanceTimeBy(3_600_000L)

        assertThat(store.written.map { it.elapsedMs }).containsExactly(0L)
        assertThat(store.written.all { it.bootId == bootA && !it.stopped }).isTrue()
    }

    @Test
    fun aMarkIsWrittenWhenTheAppGoesToTheBackground() = runTest {
        val store = MemoryHeartbeatStore()
        val controller = controller(emptyList(), store = store)
        controller.start(backgroundScope)
        runCurrent()

        advanceTimeBy(90_000L)
        controller.markAlive()

        assertThat(store.written.map { it.elapsedMs }).containsExactly(0L, 90_000L).inOrder()
    }

    @Test
    fun noMarkIsWrittenInTheBackgroundWhileMonitoringIsOff() = runTest {
        val store = MemoryHeartbeatStore()
        val controller = controller(emptyList(), monitoring = MutableStateFlow(false), store = store)
        controller.start(backgroundScope)
        runCurrent()

        controller.markAlive()

        assertThat(store.written).isEmpty()
    }

    @Test
    fun theGapStartsAtTheExitTimeThatTheSystemRecorded() = runTest {
        val previous = Heartbeat(bootA, wallMs = wallBase - 3_600_000L, elapsedMs = 100_000L, stopped = false)
        val exitWall = wallBase - 1_800_000L
        val sink = RecordingSink()
        controller(
            emptyList(),
            store = MemoryHeartbeatStore(HeartbeatRead.Found(previous)),
            sink = sink,
            // The phone has run for the 100 s of the last mark and the hour since, as the wall
            // clock shows. The elapsed clock never runs back inside one boot.
            elapsedBaseMs = 3_700_000L,
            exits = ProcessExitSource { after ->
                if (after <= exitWall) ProcessExit(exitWall) else null
            },
        ).start(backgroundScope)
        runCurrent()

        val gap = sink.gaps.single()
        assertThat(gap.reason).isEqualTo(MonitoringGap.Reason.REASON_APP_KILLED)
        assertThat(gap.startWallMs).isEqualTo(exitWall)
        assertThat(gap.startElapsedNs).isEqualTo((100_000L + 1_800_000L) * 1_000_000L)
    }

    @Test
    fun aKilledProcessWithoutAnExitRecordStartsTheGapAtTheLastMark() = runTest {
        val previous = Heartbeat(bootA, wallMs = wallBase - 600_000L, elapsedMs = 100_000L, stopped = false)
        val sink = RecordingSink()
        controller(emptyList(), store = MemoryHeartbeatStore(HeartbeatRead.Found(previous)), sink = sink)
            .start(backgroundScope)
        runCurrent()

        assertThat(sink.gaps.single().startWallMs).isEqualTo(wallBase - 600_000L)
    }

    @Test
    fun theExitRecordIsNotAskedAfterANormalStop() = runTest {
        val previous = Heartbeat(bootA, wallMs = wallBase - 600_000L, elapsedMs = 100_000L, stopped = true)
        var asked = false
        val sink = RecordingSink()
        controller(
            emptyList(),
            store = MemoryHeartbeatStore(HeartbeatRead.Found(previous)),
            sink = sink,
            exits = ProcessExitSource {
                asked = true
                null
            },
        ).start(backgroundScope)
        runCurrent()

        assertThat(asked).isFalse()
        assertThat(sink.gaps).isEmpty()
    }

    @Test
    fun aDamagedMarkFileUsesTheExitTimeWhenThereIsOne() = runTest {
        val exitWall = wallBase - 1_000L
        val sink = RecordingSink()
        controller(
            emptyList(),
            store = MemoryHeartbeatStore(HeartbeatRead.Unreadable),
            sink = sink,
            exits = ProcessExitSource { ProcessExit(exitWall) },
        ).start(backgroundScope)
        runCurrent()

        assertThat(sink.gaps.single().startWallMs).isEqualTo(exitWall)
    }

    @Test
    fun aFailingComponentWaitsForARestartEventAndNeverStopsTheOthers() = runTest {
        val failing = FailingComponent()
        val healthy = CountingComponent()
        val controller = controller(listOf(failing, healthy))
        controller.start(backgroundScope)

        // It runs once and waits. No timer starts it again.
        advanceTimeBy(3_600_000L)
        assertThat(failing.runs).isEqualTo(1)
        assertThat(controller.componentFailures).isEqualTo(1L)
        assertThat(healthy.active).isTrue()
        assertThat(controller.running.value).isTrue()

        controller.restartFailed()
        runCurrent()
        assertThat(failing.runs).isEqualTo(2)
        assertThat(controller.componentFailures).isEqualTo(2L)
        assertThat(healthy.active).isTrue()
    }

    @Test
    fun aRestartTriggerStartsAFailedComponentAgain() = runTest {
        val failing = FailingComponent()
        val triggers = MutableSharedFlow<Unit>()
        val controller = controller(listOf(failing), restartTriggers = triggers)
        controller.start(backgroundScope)
        runCurrent()
        assertThat(failing.runs).isEqualTo(1)

        triggers.emit(Unit)
        runCurrent()

        assertThat(failing.runs).isEqualTo(2)
    }

    @Test
    fun aProcessDeathIsReportedAsAGapAtTheNextStart() = runTest {
        val store = FileHeartbeatStore(File(folder.root, "recorder"))
        val jobA = Job()
        val scopeA = CoroutineScope(coroutineContext + jobA)
        controller(listOf(CountingComponent()), store = store).start(scopeA)
        advanceTimeBy(125_000L)

        // The process dies: no stop heartbeat.
        jobA.cancel()
        runCurrent()
        advanceTimeBy(35_000L)

        val sink = RecordingSink()
        controller(listOf(CountingComponent()), store = store, sink = sink).start(backgroundScope)
        runCurrent()

        val gap = sink.gaps.single()
        assertThat(gap.reason).isEqualTo(MonitoringGap.Reason.REASON_APP_KILLED)
        assertThat(gap.startElapsedNs).isEqualTo(0L)
        assertThat(gap.endElapsedNs).isEqualTo(160_000L * 1_000_000L)
        assertThat(gap.startWallMs).isEqualTo(wallBase)
        assertThat(gap.endWallMs).isEqualTo(wallBase + 160_000L)
    }

    @Test
    fun aRebootIsReportedAsABootGap() = runTest {
        val previous = Heartbeat(bootB, wallMs = wallBase - 600_000L, elapsedMs = 900_000L, stopped = false)
        val sink = RecordingSink()
        controller(emptyList(), store = MemoryHeartbeatStore(HeartbeatRead.Found(previous)), sink = sink)
            .start(backgroundScope)
        runCurrent()

        val gap = sink.gaps.single()
        assertThat(gap.reason).isEqualTo(MonitoringGap.Reason.REASON_BOOT_GAP)
        assertThat(gap.startElapsedNs).isNull()
        assertThat(gap.startWallMs).isEqualTo(wallBase - 600_000L)
    }

    @Test
    fun withoutBootIdsAnElapsedTimeAfterNowMeansAReboot() {
        val previous = HeartbeatRead.Found(Heartbeat(null, wallMs = 5L, elapsedMs = 90_000L, stopped = false))

        val gap = RecorderController.gapFor(previous, bootId = null, nowWallMs = 10L, nowElapsedNs = 1_000L)
        assertThat(gap?.reason).isEqualTo(MonitoringGap.Reason.REASON_BOOT_GAP)

        val sameBoot = RecorderController.gapFor(previous, null, nowWallMs = 10L, nowElapsedNs = Long.MAX_VALUE)
        assertThat(sameBoot?.reason).isEqualTo(MonitoringGap.Reason.REASON_APP_KILLED)
    }

    @Test
    fun aNormalStopOrNoFileGivesNoGapButADamagedFileDoes() {
        val stopped = HeartbeatRead.Found(Heartbeat(bootA, 1L, 2L, stopped = true))

        assertThat(RecorderController.gapFor(stopped, bootA, 10L, 10L)).isNull()
        assertThat(RecorderController.gapFor(HeartbeatRead.Missing, bootA, 10L, 10L)).isNull()
        val damaged = RecorderController.gapFor(HeartbeatRead.Unreadable, bootA, 10L, 10L)
        assertThat(damaged?.startWallMs).isNull()
        assertThat(damaged?.reason).isEqualTo(MonitoringGap.Reason.REASON_APP_KILLED)
    }

    @Test
    fun aSettingErrorKeepsTheLastSetting() = runTest {
        val component = CountingComponent()
        val failingAfterOff = flow {
            emit(false)
            throw IOException("preferences failed")
        }
        val controller = controller(listOf(component), monitoring = failingAfterOff)
        controller.start(backgroundScope)
        runCurrent()

        assertThat(controller.running.value).isFalse()
        assertThat(controller.settingFailures).isEqualTo(1L)
    }

    @Test
    fun theSettingIsReadAgainAtTheNextRestartEventAfterAReadError() = runTest {
        val component = CountingComponent()
        var reads = 0
        val setting = flow {
            reads++
            if (reads == 1) {
                emit(false)
                throw IOException("preferences failed")
            }
            emit(true)
            awaitCancellation()
        }
        val controller = controller(listOf(component), monitoring = setting)
        controller.start(backgroundScope)
        runCurrent()
        assertThat(controller.running.value).isFalse()
        assertThat(reads).isEqualTo(1)

        // No timer reads it again. The next restart event does.
        controller.restartFailed()
        runCurrent()

        assertThat(reads).isEqualTo(2)
        assertThat(controller.running.value).isTrue()
        assertThat(component.active).isTrue()
    }

    @Test
    fun aSettingErrorBeforeAnyValueUsesTheDefaultOn() = runTest {
        val component = CountingComponent()
        val failing = flow<Boolean> { throw IOException("preferences failed") }
        val controller = controller(listOf(component), monitoring = failing)
        controller.start(backgroundScope)
        runCurrent()

        assertThat(controller.running.value).isTrue()
        assertThat(component.active).isTrue()
    }

    @Test
    fun heartbeatAndGapFailuresAreCountedAndRecordingGoesOn() = runTest {
        val store = MemoryHeartbeatStore(HeartbeatRead.Unreadable).apply { failWrites = true }
        val sink = RecordingSink().apply { fail = true }
        val component = CountingComponent()
        val controller = controller(listOf(component), store = store, sink = sink)
        controller.start(backgroundScope)
        runCurrent()
        controller.markAlive()

        assertThat(controller.gapFailures).isEqualTo(1L)
        assertThat(controller.heartbeatFailures).isEqualTo(2L)
        assertThat(component.active).isTrue()
    }

    @Test
    fun startRunsOnce() = runTest {
        val controller = controller(emptyList())

        assertThat(controller.start(backgroundScope)).isTrue()
        assertThat(controller.start(backgroundScope)).isFalse()
    }

    @Test
    fun backgroundWithoutServiceReportsGapAtForeground() = runTest {
        val sink = RecordingSink()
        val controller = controller(listOf(CountingComponent()), sink = sink)
        controller.start(backgroundScope)
        runCurrent()
        advanceTimeBy(1_000L)
        controller.markBackground(processHeld = false)
        advanceTimeBy(600_000L)
        controller.markForeground()
        assertThat(sink.gaps).hasSize(1)
        val gap = sink.gaps.single()
        assertThat(gap.startWallMs).isEqualTo(wallBase + 1_000L)
        assertThat(gap.endWallMs).isEqualTo(wallBase + 601_000L)
        assertThat(gap.reason).isEqualTo(MonitoringGap.Reason.REASON_APP_KILLED)
    }

    @Test
    fun backgroundWithServiceReportsNoGap() = runTest {
        val sink = RecordingSink()
        val controller = controller(listOf(CountingComponent()), sink = sink)
        controller.start(backgroundScope)
        runCurrent()
        controller.markBackground(processHeld = true)
        advanceTimeBy(600_000L)
        controller.markForeground()
        assertThat(sink.gaps).isEmpty()
    }

    @Test
    fun foregroundReportsTheGapOnlyOnce() = runTest {
        val sink = RecordingSink()
        val controller = controller(listOf(CountingComponent()), sink = sink)
        controller.start(backgroundScope)
        runCurrent()
        controller.markBackground(processHeld = false)
        advanceTimeBy(5_000L)
        controller.markForeground()
        controller.markForeground()
        assertThat(sink.gaps).hasSize(1)
    }

    @Test
    fun backgroundWhileMonitoringIsOffReportsNoGap() = runTest {
        val sink = RecordingSink()
        val controller = controller(listOf(CountingComponent()), MutableStateFlow(false), sink = sink)
        controller.start(backgroundScope)
        runCurrent()
        controller.markBackground(processHeld = false)
        advanceTimeBy(5_000L)
        controller.markForeground()
        assertThat(sink.gaps).isEmpty()
    }

    @Test
    fun failedGapReportIsCountedNotThrown() = runTest {
        val sink = RecordingSink().apply { fail = true }
        val controller = controller(listOf(CountingComponent()), sink = sink)
        controller.start(backgroundScope)
        runCurrent()
        controller.markBackground(processHeld = false)
        advanceTimeBy(5_000L)
        controller.markForeground()
        assertThat(controller.gapFailures).isEqualTo(1L)
    }
}
