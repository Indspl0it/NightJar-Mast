package dev.nightjar.mast.app.wiring.monitoring

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.read.SourceState
import dev.nightjar.mast.core.api.service.detection.HealthRegistry
import dev.nightjar.mast.core.api.service.detection.PipelineHealth
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MonitoringServiceControllerTest {

    private class FakePort(var outcome: StartOutcome = StartOutcome.STARTED) : MonitoringForegroundPort {
        var starts = 0
        var stops = 0
        var throwOnStart = false

        override fun start(): StartOutcome {
            starts++
            if (throwOnStart) error("boom")
            return outcome
        }

        override fun stop() {
            stops++
        }
    }

    private class Rig(
        scope: TestScope,
        setting: Flow<Boolean>,
        val port: FakePort = FakePort(),
    ) {
        val wakes = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        val failures = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        val stops = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        val controller = MonitoringServiceController(setting, wakes, failures, port, stops)

        init {
            controller.start(scope.backgroundScope)
            scope.runCurrent()
        }
    }

    @Test
    fun `monitoring on starts the service once`() = runTest {
        val rig = Rig(this, MutableStateFlow(true))
        assertThat(rig.port.starts).isEqualTo(1)
        assertThat(rig.controller.state.value).isEqualTo(MonitoringServiceState.RUNNING)
    }

    @Test
    fun `monitoring off stops the service at once and shows off`() = runTest {
        val setting = MutableStateFlow(true)
        val rig = Rig(this, setting)
        setting.value = false
        runCurrent()
        assertThat(rig.port.stops).isEqualTo(1)
        assertThat(rig.controller.state.value).isEqualTo(MonitoringServiceState.OFF)
    }

    @Test
    fun `switching on again starts the service again`() = runTest {
        val setting = MutableStateFlow(false)
        val rig = Rig(this, setting)
        assertThat(rig.port.starts).isEqualTo(0)
        setting.value = true
        runCurrent()
        assertThat(rig.port.starts).isEqualTo(1)
        assertThat(rig.controller.state.value).isEqualTo(MonitoringServiceState.RUNNING)
    }

    @Test
    fun `a refused start shows refused and does not try again by itself`() = runTest {
        val rig = Rig(this, MutableStateFlow(true), FakePort(StartOutcome.REFUSED))
        runCurrent()
        assertThat(rig.controller.state.value).isEqualTo(MonitoringServiceState.REFUSED)
        assertThat(rig.port.starts).isEqualTo(1)
    }

    @Test
    fun `the next wake starts a service that was refused`() = runTest {
        val port = FakePort(StartOutcome.REFUSED)
        val rig = Rig(this, MutableStateFlow(true), port)
        port.outcome = StartOutcome.STARTED
        rig.wakes.emit(Unit)
        runCurrent()
        assertThat(port.starts).isEqualTo(2)
        assertThat(rig.controller.state.value).isEqualTo(MonitoringServiceState.RUNNING)
    }

    @Test
    fun `a service that the system stopped shows stopped and the next wake starts it again`() = runTest {
        val rig = Rig(this, MutableStateFlow(true))
        assertThat(rig.controller.state.value).isEqualTo(MonitoringServiceState.RUNNING)

        // The system stops the service; the process lives on.
        rig.stops.emit(Unit)
        runCurrent()
        assertThat(rig.controller.state.value).isEqualTo(MonitoringServiceState.STOPPED)
        assertThat(rig.port.starts).isEqualTo(1)

        rig.wakes.emit(Unit)
        runCurrent()
        assertThat(rig.port.starts).isEqualTo(2)
        assertThat(rig.controller.state.value).isEqualTo(MonitoringServiceState.RUNNING)
    }

    @Test
    fun `the end of a switched off or refused service changes nothing`() = runTest {
        val setting = MutableStateFlow(true)
        val rig = Rig(this, setting)
        setting.value = false
        runCurrent()
        rig.stops.emit(Unit)
        runCurrent()
        assertThat(rig.controller.state.value).isEqualTo(MonitoringServiceState.OFF)

        val refused = Rig(this, MutableStateFlow(true), FakePort(StartOutcome.REFUSED))
        refused.stops.emit(Unit)
        runCurrent()
        assertThat(refused.controller.state.value).isEqualTo(MonitoringServiceState.REFUSED)

        val failed = Rig(this, MutableStateFlow(true))
        failed.failures.emit(Unit)
        runCurrent()
        failed.stops.emit(Unit)
        runCurrent()
        assertThat(failed.controller.state.value).isEqualTo(MonitoringServiceState.REFUSED)
    }

    @Test
    fun `a stopped service reports its own reason to health`() {
        val registry = FakeRegistry()
        MonitoringServiceWiringModule.report(registry, MonitoringServiceState.STOPPED)
        val health = registry.reports.single().second
        assertThat(health.state).isEqualTo(SourceState.OFF)
        assertThat(health.reasonKey).isEqualTo(MonitoringServiceWiringModule.REASON_STOPPED)
    }

    @Test
    fun `a wake that is refused again keeps refused and tries once per wake`() = runTest {
        val port = FakePort(StartOutcome.REFUSED)
        val rig = Rig(this, MutableStateFlow(true), port)
        rig.wakes.emit(Unit)
        runCurrent()
        rig.wakes.emit(Unit)
        runCurrent()
        assertThat(port.starts).isEqualTo(3)
        assertThat(rig.controller.state.value).isEqualTo(MonitoringServiceState.REFUSED)
    }

    @Test
    fun `a wake while the service runs does nothing`() = runTest {
        val rig = Rig(this, MutableStateFlow(true))
        rig.wakes.emit(Unit)
        runCurrent()
        assertThat(rig.port.starts).isEqualTo(1)
    }

    @Test
    fun `a wake while monitoring is off does nothing`() = runTest {
        val rig = Rig(this, MutableStateFlow(false))
        rig.wakes.emit(Unit)
        runCurrent()
        assertThat(rig.port.starts).isEqualTo(0)
        assertThat(rig.controller.state.value).isEqualTo(MonitoringServiceState.OFF)
    }

    @Test
    fun `switching off while refused stops and a later wake starts nothing`() = runTest {
        val setting = MutableStateFlow(true)
        val rig = Rig(this, setting, FakePort(StartOutcome.REFUSED))
        setting.value = false
        runCurrent()
        rig.wakes.emit(Unit)
        runCurrent()
        assertThat(rig.port.stops).isEqualTo(1)
        assertThat(rig.port.starts).isEqualTo(1)
        assertThat(rig.controller.state.value).isEqualTo(MonitoringServiceState.OFF)
    }

    @Test
    fun `a service that cannot enter the foreground shows refused and the next wake starts it`() = runTest {
        val rig = Rig(this, MutableStateFlow(true))
        rig.failures.emit(Unit)
        runCurrent()
        assertThat(rig.controller.state.value).isEqualTo(MonitoringServiceState.REFUSED)
        rig.wakes.emit(Unit)
        runCurrent()
        assertThat(rig.port.starts).isEqualTo(2)
        assertThat(rig.controller.state.value).isEqualTo(MonitoringServiceState.RUNNING)
    }

    @Test
    fun `a service failure while monitoring is off changes nothing`() = runTest {
        val rig = Rig(this, MutableStateFlow(false))
        rig.failures.emit(Unit)
        runCurrent()
        assertThat(rig.controller.state.value).isEqualTo(MonitoringServiceState.OFF)
    }

    @Test
    fun `a port that throws is a refused start`() = runTest {
        val port = FakePort().apply { throwOnStart = true }
        val rig = Rig(this, MutableStateFlow(true), port)
        assertThat(rig.controller.state.value).isEqualTo(MonitoringServiceState.REFUSED)
    }

    @Test
    fun `an error in the setting flow before any value counts as on`() = runTest {
        val rig = Rig(this, flow { throw IllegalStateException("read failed") })
        assertThat(rig.port.starts).isEqualTo(1)
        assertThat(rig.controller.state.value).isEqualTo(MonitoringServiceState.RUNNING)
    }

    @Test
    fun `an error in the setting flow after a value keeps that value`() = runTest {
        val rig = Rig(
            this,
            flow {
                emit(false)
                throw IllegalStateException("read failed")
            },
        )
        assertThat(rig.port.starts).isEqualTo(0)
        assertThat(rig.controller.state.value).isEqualTo(MonitoringServiceState.OFF)
    }

    @Test
    fun `an equal setting value twice starts once`() = runTest {
        val setting = MutableSharedFlow<Boolean>(extraBufferCapacity = 4)
        val rig = Rig(this, setting)
        setting.emit(true)
        setting.emit(true)
        runCurrent()
        assertThat(rig.port.starts).isEqualTo(1)
    }

    @Test
    fun `the controller starts once`() = runTest {
        val rig = Rig(this, MutableStateFlow(true))
        assertThat(rig.controller.start(backgroundScope)).isNull()
    }

    @Test
    fun `state changes are seen in order`() = runTest {
        val setting = MutableStateFlow(true)
        val port = FakePort(StartOutcome.REFUSED)
        val rig = Rig(this, setting, port)
        rig.controller.state.test {
            assertThat(awaitItem()).isEqualTo(MonitoringServiceState.REFUSED)
            port.outcome = StartOutcome.STARTED
            rig.wakes.emit(Unit)
            assertThat(awaitItem()).isEqualTo(MonitoringServiceState.RUNNING)
            setting.value = false
            assertThat(awaitItem()).isEqualTo(MonitoringServiceState.OFF)
        }
    }

    private class FakeRegistry : HealthRegistry {
        val reports = mutableListOf<Pair<String, PipelineHealth>>()
        override fun report(component: String, health: PipelineHealth) {
            reports += component to health
        }

        override val statuses: StateFlow<Map<String, PipelineHealth>> = MutableStateFlow(emptyMap())
        override val blindSpots: StateFlow<List<dev.nightjar.mast.core.api.service.detection.BlindSpot>> =
            MutableStateFlow(emptyList())
    }

    @Test
    fun `the health report follows the state`() {
        val registry = FakeRegistry()
        MonitoringServiceWiringModule.report(registry, MonitoringServiceState.NOT_DECIDED)
        assertThat(registry.reports).isEmpty()

        MonitoringServiceWiringModule.report(registry, MonitoringServiceState.RUNNING)
        MonitoringServiceWiringModule.report(registry, MonitoringServiceState.REFUSED)
        MonitoringServiceWiringModule.report(registry, MonitoringServiceState.OFF)
        val (components, healths) = registry.reports.unzip()
        assertThat(components.toSet()).containsExactly(MonitoringServiceWiringModule.HEALTH_COMPONENT)
        assertThat(healths.map { it.state }).containsExactly(SourceState.LIVE, SourceState.OFF, SourceState.OFF).inOrder()
        assertThat(healths[1].reasonKey).isEqualTo(MonitoringServiceWiringModule.REASON_REFUSED)
        assertThat(healths[2].reasonKey).isEqualTo(MonitoringServiceWiringModule.REASON_OFF)
    }
}
