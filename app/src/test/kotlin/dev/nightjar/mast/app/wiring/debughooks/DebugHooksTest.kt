package dev.nightjar.mast.app.wiring.debughooks

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.event.BusStats
import dev.nightjar.mast.core.api.event.EventBus
import dev.nightjar.mast.core.api.event.EventFilter
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.service.control.AlertRequest
import dev.nightjar.mast.core.api.service.control.Notifier
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.ModemBuildInfo
import nightjar.contract.v1.NormalizedEvent
import org.junit.Test

class DebugHooksTest {

    private class TestNotifier : Notifier {
        override suspend fun post(alert: AlertRequest) = Unit

        override suspend fun resolve(incidentId: IncidentId) = Unit

        override suspend fun cancel(incidentId: IncidentId) = Unit
    }

    private class FixedBus(private val events: List<NormalizedEvent>) : EventBus {
        val published = mutableListOf<NormalizedEvent>()

        override suspend fun publish(events: List<NormalizedEvent>) {
            published += events
        }

        override fun tryPublish(event: NormalizedEvent): Boolean = published.add(event)

        override fun events(filter: EventFilter): Flow<NormalizedEvent> = flowOf(*events.toTypedArray())

        override val stats: StateFlow<BusStats> = MutableStateFlow(BusStats(0, 0, 0, 0))
    }

    private class FakeOverride(private val ext: String?) : BuildValueOverride {
        override fun fingerprint(real: String?): String? = real

        override fun extBuildId(real: String?): String? = ext ?: real
    }

    private val build = NormalizedEvent(seq = 1L, modem_build_info = ModemBuildInfo(ext_build_id = "REAL.1"))
    private val other = NormalizedEvent(seq = 2L)

    @Test
    fun `no decorator keeps the notifier, a decorator wraps it, a failing one keeps it`() {
        val notifier = TestNotifier()
        val wrapped = TestNotifier()
        assertThat(DebugHooks.decorate(notifier, null)).isSameInstanceAs(notifier)
        assertThat(DebugHooks.decorate(notifier) { wrapped }).isSameInstanceAs(wrapped)
        assertThat(DebugHooks.decorate(notifier) { throw IllegalStateException("synthetic") }).isSameInstanceAs(notifier)
    }

    @Test
    fun `no override keeps the bus as it is`() {
        val bus = FixedBus(listOf(build))
        assertThat(DebugHooks.buildOverrideBus(bus, null)).isSameInstanceAs(bus)
    }

    @Test
    fun `an override replaces the modem build ID of read events only`() = runTest {
        val bus = FixedBus(listOf(build, other))
        val wrapped = DebugHooks.buildOverrideBus(bus, FakeOverride("FAKE.2"))

        val read = wrapped.events(EventFilter.ALL).toList()
        assertThat(read[0].modem_build_info!!.ext_build_id).isEqualTo("FAKE.2")
        assertThat(read[1]).isEqualTo(other)

        wrapped.publish(listOf(build))
        assertThat(bus.published.single().modem_build_info!!.ext_build_id).isEqualTo("REAL.1")
    }

    @Test
    fun `an override without a value, or one that throws, keeps the real event`() {
        assertThat(DebugHooks.overrideBuild(build, FakeOverride(null))).isEqualTo(build)
        val failing = object : BuildValueOverride {
            override fun fingerprint(real: String?): String? = real

            override fun extBuildId(real: String?): String? = throw IllegalStateException("synthetic")
        }
        assertThat(DebugHooks.overrideBuild(build, failing)).isEqualTo(build)
    }
}
