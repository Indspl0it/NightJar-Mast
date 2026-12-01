package dev.nightjar.mast.policy.triggers.place

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.fakes.service.FakeHealthRegistry
import dev.nightjar.mast.core.api.feature.FeatureDescriptor
import dev.nightjar.mast.core.api.feature.FeatureDescriptorSource
import dev.nightjar.mast.core.api.feature.PresetValue
import dev.nightjar.mast.core.api.read.SourceState
import dev.nightjar.mast.core.api.trigger.TriggerState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class PlaceTriggerTest {

    private class Places(initial: List<Place>) : PlaceSource {
        val list = MutableStateFlow(initial)
        override val places = list
    }

    /** The permission as a state: it tells the trigger at each change, as the system does. */
    private class Permission(initial: Boolean = true) : PlacePermission {
        val state = MutableStateFlow(initial)

        override fun granted(): Boolean = state.value

        override fun changes(): Flow<Unit> = state.map { }
    }

    private val noDescriptors = object : FeatureDescriptorSource {
        override suspend fun descriptors(): List<FeatureDescriptor> = emptyList()
    }

    private val shieldSet = PlaceTarget.ToValues(mapOf("block_2g" to PresetValue.On))

    private class Run(
        val proximity: FakeProximity,
        val places: Places,
        val health: FakeHealthRegistry,
        val permission: Permission,
        val states: MutableList<TriggerState>,
    )

    private fun TestScope.start(
        places: List<Place> = listOf(place().copy(target = shieldSet)),
        permission: Permission = Permission(),
    ): Run {
        val proximity = FakeProximity()
        val source = Places(places)
        val health = FakeHealthRegistry()
        val trigger = PlaceTrigger(source, proximity, permission, noDescriptors, health)
        val states = mutableListOf<TriggerState>()
        backgroundScope.launch { trigger.states().collect { states += it } }
        runCurrent()
        return Run(proximity, source, health, permission, states)
    }

    @Test
    fun `an enter from the system applies the place and an exit ends it`() = runTest {
        val run = start()
        assertThat(run.states.last()).isEqualTo(TriggerState.inactive(PlaceTrigger.REASON_IDLE))

        run.proximity.send("park", entering = true)
        runCurrent()
        val active = run.states.last()
        assertThat(active.active).isTrue()
        assertThat(active.overlay?.values).containsExactly("block_2g", PresetValue.On)
        assertThat(active.untilWallMs).isNull()

        run.proximity.send("park", entering = false)
        runCurrent()
        assertThat(run.states.last().active).isFalse()
    }

    @Test
    fun `nothing runs between events`() = runTest {
        val run = start()
        val registrations = run.proximity.registrations.size
        val states = run.states.size

        advanceTimeBy(24L * 60 * 60_000)
        runCurrent()

        assertThat(run.proximity.registrations).hasSize(registrations)
        assertThat(run.states).hasSize(states)
        assertThat(run.proximity.active).isEqualTo(1)
    }

    @Test
    fun `one alert is registered per enabled place and none without a place`() = runTest {
        val run = start(places = listOf(place("park").copy(target = shieldSet), place("work").copy(target = shieldSet)))
        assertThat(run.proximity.registrations).containsExactly(listOf("park", "work"))

        run.places.list.value = listOf(place("park", enabled = false))
        runCurrent()

        assertThat(run.proximity.active).isEqualTo(0)
        val health = run.health.statuses.value[PlaceTrigger.HEALTH_COMPONENT]
        assertThat(health?.state).isEqualTo(SourceState.LIVE)
        assertThat(health?.reasonKey).isEqualTo(PlaceTrigger.HEALTH_NO_PLACES)
    }

    @Test
    fun `without an enabled place nothing is registered`() = runTest {
        val run = start(places = listOf(place(enabled = false)))
        advanceTimeBy(30L * 60_000)
        runCurrent()

        assertThat(run.proximity.registrations).isEmpty()
        assertThat(run.health.statuses.value[PlaceTrigger.HEALTH_COMPONENT]?.state).isEqualTo(SourceState.LIVE)
    }

    @Test
    fun `a change of the places registers the alerts again and keeps a place that did not change`() = runTest {
        val run = start()
        run.proximity.send("park", entering = true)
        runCurrent()
        assertThat(run.states.last().active).isTrue()

        run.places.list.value = listOf(place().copy(target = shieldSet), place("work").copy(target = shieldSet))
        runCurrent()

        assertThat(run.proximity.registrations).hasSize(2)
        assertThat(run.proximity.active).isEqualTo(1)
        assertThat(run.states.last().active).isTrue()
    }

    @Test
    fun `a place whose circle changed starts again as outside`() = runTest {
        val run = start()
        run.proximity.send("park", entering = true)
        runCurrent()
        assertThat(run.states.last().active).isTrue()

        run.places.list.value = listOf(place(radiusM = 500.0).copy(target = shieldSet))
        runCurrent()
        assertThat(run.states.last().active).isFalse()

        run.proximity.send("park", entering = true)
        runCurrent()
        assertThat(run.states.last().active).isTrue()
    }

    @Test
    fun `a report about a place that is not registered changes nothing`() = runTest {
        val run = start()

        run.proximity.send("other", entering = true)
        runCurrent()

        assertThat(run.states.last().active).isFalse()
    }

    @Test
    fun `a lost permission removes the alerts, keeps the last state and reads not available`() = runTest {
        val run = start()
        run.proximity.send("park", entering = true)
        runCurrent()
        assertThat(run.states.last().active).isTrue()
        assertThat(run.health.statuses.value[PlaceTrigger.HEALTH_COMPONENT]?.state).isEqualTo(SourceState.LIVE)

        run.permission.state.value = false
        runCurrent()
        advanceTimeBy(30L * 60_000)
        runCurrent()

        assertThat(run.proximity.active).isEqualTo(0)
        assertThat(run.states.last().active).isTrue()
        val warning = run.health.statuses.value[PlaceTrigger.HEALTH_COMPONENT]
        assertThat(warning?.state).isEqualTo(SourceState.NOT_AVAILABLE)
        assertThat(warning?.reasonKey).isEqualTo(PlaceTrigger.HEALTH_NO_LOCATION)

        run.permission.state.value = true
        runCurrent()
        assertThat(run.proximity.active).isEqualTo(1)
        assertThat(run.health.statuses.value[PlaceTrigger.HEALTH_COMPONENT]?.state).isEqualTo(SourceState.LIVE)
    }

    @Test
    fun `a refused registration keeps the last state and raises a health warning`() = runTest {
        val run = start()
        run.proximity.send("park", entering = true)
        runCurrent()
        assertThat(run.states.last().active).isTrue()

        run.proximity.refuse = true
        run.places.list.value = listOf(place().copy(target = shieldSet), place("work").copy(target = shieldSet))
        runCurrent()

        assertThat(run.states.last().active).isTrue()
        assertThat(run.health.statuses.value[PlaceTrigger.HEALTH_COMPONENT]?.state).isEqualTo(SourceState.DEGRADED)
    }

    @Test
    fun `a level place waits while no feature values are known`() = runTest {
        val run = start(places = listOf(place()))

        run.proximity.send("park", entering = true)
        runCurrent()

        assertThat(run.states.last()).isEqualTo(TriggerState.inactive(PlaceTrigger.REASON_NO_FEATURES))
    }

    @Test
    fun `the place code never names a network provider, a geocoder or an HTTP client`() {
        val folder = File("src/main/kotlin/dev/nightjar/mast/policy/triggers/place")
        val files = folder.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        assertThat(files).isNotEmpty()
        val banned = listOf("NETWORK_PROVIDER", "FUSED_PROVIDER", "Geocoder", "java.net", "HttpURLConnection", "okhttp")
        for (file in files) {
            val text = file.readText()
            for (word in banned) assertThat(text).doesNotContain(word)
        }
    }
}
