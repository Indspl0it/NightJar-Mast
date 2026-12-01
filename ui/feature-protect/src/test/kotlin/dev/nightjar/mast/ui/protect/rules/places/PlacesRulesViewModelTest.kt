package dev.nightjar.mast.ui.protect.rules.places

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.model.policy.PolicyState
import dev.nightjar.mast.core.api.read.PlaceReader
import dev.nightjar.mast.core.api.read.PlaceSummary
import dev.nightjar.mast.core.api.read.ProtectionState
import dev.nightjar.mast.core.api.read.ProtectionStateReader
import dev.nightjar.mast.core.api.trigger.Trigger
import dev.nightjar.mast.core.api.trigger.TriggerKind
import dev.nightjar.mast.core.api.trigger.TriggerState
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PlacesRulesViewModelTest {
    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private class FakeTrigger(
        override val kind: TriggerKind,
        private val source: Flow<TriggerState>,
    ) : Trigger {
        override val meta = PluginMeta(
            id = "test.${kind.name.lowercase()}",
            version = 1,
            apiLevels = 1..1,
            requires = emptySet(),
            provides = emptySet(),
        )

        override fun states(): Flow<TriggerState> = source
    }

    private fun TestScope.model(
        triggers: Set<Trigger>,
        port: PlaceRulesPort? = null,
        reader: PlaceReader? = null,
        protection: ProtectionStateReader? = null,
    ) = PlacesRulesViewModel(triggers, port, reader, protection).also { vm ->
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
    }

    /** A place reader in memory. */
    private class FakeReader(places: List<PlaceSummary>) : PlaceReader {
        val list = MutableStateFlow(places)

        override fun places(): Flow<List<PlaceSummary>> = list

        override fun placeAt(lat: Double, lon: Double): Flow<PlaceSummary?> = flowOf(null)
    }

    /** A protection state in memory: one device policy with [level], or none. [failure] makes the read throw. */
    private class FakeProtection(level: Level?, private val failure: Boolean = false) : ProtectionStateReader {
        private val current = ProtectionState(
            policies = listOfNotNull(level?.let { PolicyState(SimSlot.DEVICE, it, updatedMs = 1) }),
            shields = emptyList(),
            updatedMs = 1,
        )

        override fun state(): Flow<ProtectionState> =
            if (failure) flow { throw IllegalStateException("broken") } else flowOf(current)
    }

    /** A place store in memory. [addResult] is what "add here" gives; [failure] makes every write throw. */
    private class FakePlaces : PlaceRulesPort {
        val list = MutableStateFlow<List<PlaceRule>>(emptyList())
        var addResult: PlaceAddResult? = null
        var failure: Exception? = null
        var updates = 0

        override val places: Flow<List<PlaceRule>> = list

        override suspend fun addHere(level: Level, radiusM: Int): PlaceAddResult {
            failure?.let { throw it }
            addResult?.let { return it }
            val id = "place-${list.value.size + 1}"
            list.value = list.value + PlaceRule(id, level, radiusM, enabled = true)
            return PlaceAddResult.Saved(id)
        }

        override suspend fun update(rule: PlaceRule): Boolean {
            failure?.let { throw it }
            updates++
            val old = list.value.firstOrNull { it.id == rule.id } ?: return false
            list.value = list.value.map { if (it.id == rule.id) rule.copy(level = rule.level ?: old.level) else it }
            return true
        }

        override suspend fun remove(id: String): Boolean {
            failure?.let { throw it }
            val before = list.value
            list.value = before.filterNot { it.id == id }
            return list.value.size != before.size
        }
    }

    @Test
    fun `no place trigger and no store reads as not available`() = runTest {
        val vm = model(emptySet())
        assertThat(vm.uiState.value.placeState).isEqualTo(TriggerRowState.NotAvailable)
    }

    @Test
    fun `the place trigger reports inside and outside`() = runTest {
        val inside = MutableStateFlow(TriggerState(true, null, "place", untilWallMs = null))
        val places = FakePlaces()
        places.list.value = listOf(PlaceRule("home", Level.GUARD, 500, enabled = true))
        val vm = model(setOf(FakeTrigger(TriggerKind.PLACE, inside)), places)
        assertThat(vm.uiState.value.placeState).isEqualTo(TriggerRowState.Active)
        assertThat(vm.uiState.value.hereLevel).isEqualTo(Level.GUARD)
        inside.value = TriggerState(false, null, "place", untilWallMs = null)
        assertThat(vm.uiState.value.placeState).isEqualTo(TriggerRowState.Waiting)
    }

    @Test
    fun `a trigger that fails reads as unknown and other trigger kinds are ignored`() = runTest {
        val places = FakePlaces()
        places.list.value = listOf(PlaceRule("home", Level.GUARD, 500, enabled = true))
        val vm = model(
            setOf(
                FakeTrigger(TriggerKind.PLACE, flow { throw IllegalStateException("broken") }),
                FakeTrigger(TriggerKind.WIFI, flowOf(TriggerState(true, null, "wifi", untilWallMs = null))),
            ),
            places,
        )
        assertThat(vm.uiState.value.placeState).isEqualTo(TriggerRowState.Unknown)
    }

    @Test
    fun `the level here is known only for exactly one place that is on`() {
        val rules = listOf(
            PlaceRule("a", Level.GUARD, 500, enabled = true),
            PlaceRule("b", Level.LOCKDOWN, 500, enabled = true),
            PlaceRule("c", Level.WATCH, 500, enabled = false),
        )
        assertThat(hereLevel(rules)).isNull()
        assertThat(hereLevel(rules.take(1))).isEqualTo(Level.GUARD)
        assertThat(hereLevel(rules.drop(2))).isNull()
        assertThat(hereLevel(listOf(PlaceRule("d", null, 500, enabled = true)))).isNull()
        assertThat(hereLevel(null)).isNull()
    }

    @Test
    fun `places that are all off never read as active`() {
        val reported = TriggerState(true, null, "place", untilWallMs = null)
        val off = listOf(PlaceRule("a", Level.GUARD, 500, enabled = false))
        assertThat(placeState(installed = true, reported = reported, places = off)).isEqualTo(TriggerRowState.NotSetUp)
        assertThat(placeState(installed = true, reported = reported, places = emptyList()))
            .isEqualTo(TriggerRowState.NotSetUp)
    }

    @Test
    fun `a place that is on without a trigger reads as on, and unreadable places keep the trigger state`() {
        val on = listOf(PlaceRule("a", Level.GUARD, 500, enabled = true))
        assertThat(placeState(installed = false, reported = null, places = on)).isEqualTo(TriggerRowState.On)
        assertThat(placeState(installed = false, reported = null, places = null)).isEqualTo(TriggerRowState.NotAvailable)
        assertThat(placeState(installed = true, reported = null, places = null)).isEqualTo(TriggerRowState.Unknown)
    }

    @Test
    fun `the default level is the device policy and unknown when it cannot be read`() = runTest {
        assertThat(model(emptySet(), protection = FakeProtection(Level.GUARD)).uiState.value.defaultLevel)
            .isEqualTo(Level.GUARD)
        assertThat(model(emptySet(), protection = FakeProtection(null)).uiState.value.defaultLevel).isNull()
        assertThat(model(emptySet(), protection = FakeProtection(Level.GUARD, failure = true)).uiState.value.defaultLevel)
            .isNull()
        assertThat(model(emptySet()).uiState.value.defaultLevel).isNull()
    }

    @Test
    fun `names and centres from the place reader join the rows by ID`() = runTest {
        val places = FakePlaces()
        places.list.value = listOf(
            PlaceRule("home", Level.GUARD, 500, enabled = true),
            PlaceRule("gone", Level.WATCH, 250, enabled = true),
        )
        val reader = FakeReader(listOf(PlaceSummary("home", "Place A", 10.0, 70.0, 500, Level.GUARD)))
        val rows = model(emptySet(), places, reader).uiState.value.places.orEmpty()
        assertThat(rows[0]).isEqualTo(PlaceRow("home", 1, Level.GUARD, 500, true, "Place A", 10.0, 70.0))
        assertThat(rows[1]).isEqualTo(PlaceRow("gone", 2, Level.WATCH, 250, true))
    }

    @Test
    fun `the editor shows the typed place name and never the store ID`() = runTest {
        val places = FakePlaces()
        places.list.value = listOf(PlaceRule("place-3", Level.GUARD, 500, enabled = true))
        val reader = FakeReader(listOf(PlaceSummary("place-3", "Place B", 10.0, 70.0, 500, Level.GUARD)))
        val vm = model(emptySet(), places, reader)
        vm.onEditPlace("place-3")
        assertThat(vm.uiState.value.editor?.name).isEqualTo("Place B")
        assertThat(vm.uiState.value.places.orEmpty().single().name).isEqualTo("Place B")
    }

    @Test
    fun `a place reader that fails leaves the rows without names`() = runTest {
        val places = FakePlaces()
        places.list.value = listOf(PlaceRule("home", Level.GUARD, 500, enabled = true))
        val reader = object : PlaceReader {
            override fun places(): Flow<List<PlaceSummary>> = flow { throw IllegalStateException("broken") }

            override fun placeAt(lat: Double, lon: Double): Flow<PlaceSummary?> = flowOf(null)
        }
        val row = model(emptySet(), places, reader).uiState.value.places.orEmpty().single()
        assertThat(row.name).isNull()
        assertThat(row.lat).isNull()
    }

    @Test
    fun `rule change writes nothing and says why`() = runTest {
        val vm = model(emptySet())
        vm.onChangeRule()
        assertThat(vm.uiState.value.notice).isEqualTo(PlacesNotice.NOT_AVAILABLE_YET)
        vm.onNoticeShown()
        assertThat(vm.uiState.value.notice).isNull()
    }

    @Test
    fun `without a place store the list is hidden and add says not available`() = runTest {
        val vm = model(emptySet())
        assertThat(vm.uiState.value.places).isNull()
        vm.onAddPlace()
        assertThat(vm.uiState.value.editor).isNull()
        assertThat(vm.uiState.value.notice).isEqualTo(PlacesNotice.NOT_AVAILABLE_YET)
    }

    @Test
    fun `add saves the current location with the chosen level and radius`() = runTest {
        val places = FakePlaces()
        val vm = model(emptySet(), places)
        assertThat(vm.uiState.value.places).isEmpty()
        vm.onAddPlace()
        assertThat(vm.uiState.value.editor?.level).isEqualTo(NEW_PLACE_LEVEL)
        vm.onEditorLevel(Level.GUARD)
        vm.onEditorRadius(1_000)
        vm.onEditorRadius(42)
        vm.onSaveEditor()
        val ui = vm.uiState.value
        assertThat(ui.editor).isNull()
        assertThat(ui.notice).isEqualTo(PlacesNotice.SAVED)
        assertThat(ui.places).containsExactly(PlaceRow("place-1", 1, Level.GUARD, 1_000, enabled = true))
    }

    @Test
    fun `add opens a new place editor with no ID`() = runTest {
        val vm = model(emptySet(), FakePlaces())
        vm.onAddPlace()
        assertThat(vm.uiState.value.editor).isNotNull()
        assertThat(vm.uiState.value.editor?.id).isNull()
    }

    @Test
    fun `the switch of a row writes at once and keeps level and radius`() = runTest {
        val places = FakePlaces()
        places.list.value = listOf(PlaceRule("home", Level.GUARD, 1_000, enabled = true))
        val vm = model(emptySet(), places)
        vm.onToggleEnabled("home", false)
        assertThat(places.list.value.single()).isEqualTo(PlaceRule("home", Level.GUARD, 1_000, enabled = false))
        assertThat(vm.uiState.value.notice).isEqualTo(PlacesNotice.SAVED)
        assertThat(vm.uiState.value.saving).isFalse()
        assertThat(vm.uiState.value.editor).isNull()
    }

    @Test
    fun `a switch write that throws says failed and is not retried`() = runTest {
        val places = FakePlaces()
        places.list.value = listOf(PlaceRule("home", Level.GUARD, 500, enabled = true))
        val vm = model(emptySet(), places)
        places.failure = java.io.IOException("disk full")
        vm.onToggleEnabled("home", false)
        assertThat(vm.uiState.value.notice).isEqualTo(PlacesNotice.FAILED)
        assertThat(vm.uiState.value.saving).isFalse()
        assertThat(places.list.value.single().enabled).isTrue()
        assertThat(places.updates).isEqualTo(0)
    }

    @Test
    fun `the switch without a store says not available`() = runTest {
        val vm = model(emptySet())
        vm.onToggleEnabled("home", false)
        assertThat(vm.uiState.value.notice).isEqualTo(PlacesNotice.NOT_AVAILABLE_YET)
    }

    @Test
    fun `a tap on the open place closes its editor`() = runTest {
        val places = FakePlaces()
        places.list.value = listOf(PlaceRule("home", Level.GUARD, 500, enabled = true))
        val vm = model(emptySet(), places)
        vm.onEditPlace("home")
        assertThat(vm.uiState.value.editor?.id).isEqualTo("home")
        vm.onEditPlace("home")
        assertThat(vm.uiState.value.editor).isNull()
    }

    @Test
    fun `add without permission or location keeps the editor open and says why`() = runTest {
        val places = FakePlaces()
        val vm = model(emptySet(), places)
        vm.onAddPlace()
        places.addResult = PlaceAddResult.NoPermission
        vm.onSaveEditor()
        assertThat(vm.uiState.value.notice).isEqualTo(PlacesNotice.NO_PERMISSION)
        assertThat(vm.uiState.value.editor).isNotNull()
        places.addResult = PlaceAddResult.NoLocation
        vm.onSaveEditor()
        assertThat(vm.uiState.value.notice).isEqualTo(PlacesNotice.NO_LOCATION)
        places.addResult = PlaceAddResult.Full
        vm.onSaveEditor()
        assertThat(vm.uiState.value.notice).isEqualTo(PlacesNotice.FULL)
        assertThat(places.list.value).isEmpty()
    }

    @Test
    fun `edit changes the switch and radius, keeps a shield set, and delete removes the place`() = runTest {
        val places = FakePlaces()
        places.list.value = listOf(PlaceRule("home", level = null, radiusM = 250, enabled = true))
        val vm = model(emptySet(), places)
        vm.onEditPlace("home")
        assertThat(vm.uiState.value.editor).isEqualTo(PlaceEditor("home", 1, null, 250, enabled = true))
        vm.onEditorEnabled(false)
        vm.onEditorRadius(500)
        vm.onSaveEditor()
        assertThat(places.list.value.single()).isEqualTo(PlaceRule("home", null, 500, enabled = false))
        assertThat(vm.uiState.value.places?.single()?.enabled).isFalse()
        vm.onEditPlace("home")
        vm.onDeletePlace()
        assertThat(places.list.value).isEmpty()
        assertThat(vm.uiState.value.notice).isEqualTo(PlacesNotice.DELETED)
        assertThat(vm.uiState.value.editor).isNull()
    }

    @Test
    fun `a write that throws says it failed and keeps the editor`() = runTest {
        val places = FakePlaces()
        places.list.value = listOf(PlaceRule("home", Level.LOCKDOWN, 250, enabled = true))
        val vm = model(emptySet(), places)
        vm.onEditPlace("home")
        places.failure = java.io.IOException("disk full")
        vm.onSaveEditor()
        assertThat(vm.uiState.value.notice).isEqualTo(PlacesNotice.FAILED)
        assertThat(vm.uiState.value.editor).isNotNull()
        assertThat(vm.uiState.value.saving).isFalse()
        vm.onCancelEditor()
        assertThat(vm.uiState.value.editor).isNull()
    }
}
