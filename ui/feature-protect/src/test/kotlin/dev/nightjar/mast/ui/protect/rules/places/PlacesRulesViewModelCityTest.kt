package dev.nightjar.mast.ui.protect.rules.places

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.policy.Level
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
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
class PlacesRulesViewModelCityTest {
    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private val hyderabad = City("Hyderabad", "Telangana", "India", 17.384, 78.456, 6_993_262L)
    private val sindh = City("Hyderabad", "Sindh", "Pakistan", 25.397, 68.377, 1_921_275L)
    private val pune = City("Pune", "Maharashtra", "India", 18.520, 73.855, 3_124_458L)

    private val index = CityIndex.parse(
        listOf(hyderabad, sindh, pune).joinToString("\n") {
            "${it.name}\t\t\t${it.region}\t${it.country}\t${it.lat}\t${it.lon}\t${it.population}"
        },
    )

    private class FakeCatalog(private val result: () -> CityIndex) : CityCatalog {
        var reads = 0
        override suspend fun index(): CityIndex {
            reads++
            return result()
        }
    }

    private class FakeWriter(var boundary: Boolean = false, var fail: Boolean = false) : CityPlaceWriter {
        val requests = mutableListOf<CityPlaceRequest>()
        var result: PlaceAddResult = PlaceAddResult.Saved("place-1")

        override suspend fun hasBoundary(city: City): Boolean = boundary

        override suspend fun add(request: CityPlaceRequest): PlaceAddResult {
            if (fail) throw IOException("disk")
            requests += request
            return result
        }
    }

    private class FakePort : PlaceRulesPort {
        override val places = MutableStateFlow<List<PlaceRule>>(emptyList())
        override suspend fun addHere(level: Level, radiusM: Int): PlaceAddResult = PlaceAddResult.Full
        override suspend fun update(rule: PlaceRule): Boolean = true
        override suspend fun remove(id: String): Boolean = true
    }

    private fun TestScope.model(catalog: CityCatalog?, writer: CityPlaceWriter?) =
        PlacesRulesViewModel(
            triggers = emptySet(),
            port = FakePort(),
            cityWriter = writer,
            cities = catalog,
            searchDispatcher = UnconfinedTestDispatcher(testScheduler),
        ).also { vm -> backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} } }

    @Test
    fun openingTheSearchLoadsTheListOnce() = runTest {
        val catalog = FakeCatalog { index }
        val vm = model(catalog, FakeWriter())
        vm.onAddCity()
        val picker = vm.uiState.value.cityPicker!!
        assertThat(picker.loading).isFalse()
        assertThat(picker.unavailable).isFalse()
        assertThat(catalog.reads).isEqualTo(1)
    }

    @Test
    fun anUnreadableListShowsUnavailable() = runTest {
        val vm = model(FakeCatalog { throw IOException("no asset") }, FakeWriter())
        vm.onAddCity()
        assertThat(vm.uiState.value.cityPicker!!.unavailable).isTrue()
    }

    @Test
    fun typingFindsCitiesBiggestFirst() = runTest {
        val vm = model(FakeCatalog { index }, FakeWriter())
        vm.onAddCity()
        vm.onCityQuery("Hyd")
        assertThat(vm.uiState.value.cityPicker!!.results).containsExactly(hyderabad, sindh).inOrder()
        vm.onCityQuery("Pu")
        assertThat(vm.uiState.value.cityPicker!!.results).containsExactly(pune)
        vm.onCityQuery("zzz")
        assertThat(vm.uiState.value.cityPicker!!.results).isEmpty()
        assertThat(vm.uiState.value.cityPicker!!.searched).isTrue()
    }

    @Test
    fun pickingACityStartsAtTheDefaultRadiusWithoutABoundary() = runTest {
        val vm = model(FakeCatalog { index }, FakeWriter(boundary = false))
        vm.onAddCity()
        vm.onCityQuery("Pune")
        vm.onCityPick(pune)
        val picker = vm.uiState.value.cityPicker!!
        assertThat(picker.selected).isEqualTo(pune)
        assertThat(picker.boundaryAvailable).isFalse()
        assertThat(picker.area).isEqualTo(CityArea.Radius(15_000))
        assertThat(picker.radiusChoicesM).containsExactly(15_000, 25_000, 50_000).inOrder()
        assertThat(picker.canSave).isTrue()
    }

    @Test
    fun aBoundaryBecomesTheStartingAreaWhenTheMapDataHasIt() = runTest {
        val vm = model(FakeCatalog { index }, FakeWriter(boundary = true))
        vm.onAddCity()
        vm.onCityQuery("Hyd")
        vm.onCityPick(hyderabad)
        assertThat(vm.uiState.value.cityPicker!!.area).isEqualTo(CityArea.Boundary)
        vm.onCityArea(CityArea.Radius(25_000))
        assertThat(vm.uiState.value.cityPicker!!.area).isEqualTo(CityArea.Radius(25_000))
    }

    @Test
    fun anAreaOffTheChoicesIsIgnored() = runTest {
        val vm = model(FakeCatalog { index }, FakeWriter(boundary = false))
        vm.onAddCity()
        vm.onCityQuery("Hyd")
        vm.onCityPick(hyderabad)
        vm.onCityArea(CityArea.Boundary)
        assertThat(vm.uiState.value.cityPicker!!.area).isEqualTo(CityArea.Radius(15_000))
        vm.onCityArea(CityArea.Radius(1_000))
        assertThat(vm.uiState.value.cityPicker!!.area).isEqualTo(CityArea.Radius(15_000))
    }

    @Test
    fun savingSendsTheChoiceAndClosesTheSheet() = runTest {
        val writer = FakeWriter()
        val vm = model(FakeCatalog { index }, writer)
        vm.onAddCity()
        vm.onCityQuery("Hyd")
        vm.onCityPick(hyderabad)
        vm.onCityLevel(Level.LOCKDOWN)
        vm.onCityArea(CityArea.Radius(25_000))
        vm.onCitySave()
        assertThat(writer.requests).containsExactly(CityPlaceRequest(hyderabad, Level.LOCKDOWN, CityArea.Radius(25_000)))
        assertThat(vm.uiState.value.cityPicker).isNull()
        assertThat(vm.uiState.value.notice).isEqualTo(PlacesNotice.SAVED)
    }

    @Test
    fun aFullListOrAFailedWriteKeepsTheSheetOpen() = runTest {
        val writer = FakeWriter()
        val vm = model(FakeCatalog { index }, writer)
        vm.onAddCity()
        vm.onCityQuery("Pune")
        vm.onCityPick(pune)
        writer.result = PlaceAddResult.Full
        vm.onCitySave()
        assertThat(vm.uiState.value.notice).isEqualTo(PlacesNotice.FULL)
        assertThat(vm.uiState.value.cityPicker!!.saving).isFalse()
        vm.onNoticeShown()
        writer.fail = true
        vm.onCitySave()
        assertThat(vm.uiState.value.notice).isEqualTo(PlacesNotice.FAILED)
        assertThat(vm.uiState.value.cityPicker).isNotNull()
        writer.fail = false
        writer.result = PlaceAddResult.NoBoundary
        vm.onCitySave()
        assertThat(vm.uiState.value.notice).isEqualTo(PlacesNotice.NO_BOUNDARY)
    }

    @Test
    fun cancelClosesTheSheet() = runTest {
        val vm = model(FakeCatalog { index }, FakeWriter())
        vm.onAddCity()
        vm.onCityCancel()
        assertThat(vm.uiState.value.cityPicker).isNull()
    }

    @Test
    fun withoutAWriterTheSearchSaysNotAvailable() = runTest {
        val vm = model(null, null)
        vm.onAddCity()
        assertThat(vm.uiState.value.cityPicker).isNull()
        assertThat(vm.uiState.value.notice).isEqualTo(PlacesNotice.NOT_AVAILABLE_YET)
    }

    @Test
    fun activePlaceIsKnownOnlyWithOnePlaceOn() {
        val on = PlaceRule("a", Level.GUARD, 500, true)
        val off = PlaceRule("b", Level.GUARD, 500, false)
        assertThat(activePlaceId(TriggerRowState.Active, listOf(on, off))).isEqualTo("a")
        assertThat(activePlaceId(TriggerRowState.Active, listOf(on, on.copy(id = "c")))).isNull()
        assertThat(activePlaceId(TriggerRowState.Waiting, listOf(on))).isNull()
        assertThat(activePlaceId(TriggerRowState.Active, null)).isNull()
    }
}
