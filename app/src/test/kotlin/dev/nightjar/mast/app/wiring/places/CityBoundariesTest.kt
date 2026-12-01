package dev.nightjar.mast.app.wiring.places

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.policy.triggers.place.FilePlaceStore
import dev.nightjar.mast.policy.triggers.place.GeoPoint
import dev.nightjar.mast.policy.triggers.place.PlaceTarget
import dev.nightjar.mast.ui.protect.rules.places.City
import dev.nightjar.mast.ui.protect.rules.places.CityArea
import dev.nightjar.mast.ui.protect.rules.places.CityPlaceRequest
import dev.nightjar.mast.ui.protect.rules.places.PlaceAddResult
import java.io.File
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class CityBoundariesTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val city = City("Hyderabad", "Telangana", "India", 17.384, 78.456, 6_993_262L)

    /** A square about 4 km wide around the city centre, as GeoJSON (longitude first), closed. */
    private val square = """
        {"type":"Polygon","coordinates":[[[78.436,17.364],[78.476,17.364],[78.476,17.404],[78.436,17.404],[78.436,17.364]]]}
    """.trimIndent()

    @Test
    fun slugJoinsCountryRegionAndNameInAscii() {
        assertThat(FileCityBoundarySource.slug(city)).isEqualTo("india-telangana-hyderabad")
        assertThat(FileCityBoundarySource.slug(City("Zürich", "Zürich", "Switzerland", 47.0, 8.0, 1L)))
            .isEqualTo("switzerland-zurich-zurich")
        assertThat(FileCityBoundarySource.slug(City("São Paulo", "", "Brazil", -23.0, -46.0, 1L)))
            .isEqualTo("brazil-sao-paulo")
    }

    @Test
    fun parsePolygonSwapsToLatitudeFirstAndDropsTheClosingCorner() {
        val ring = FileCityBoundarySource.parse(square)!!
        assertThat(ring).hasSize(4)
        assertThat(ring.first()).isEqualTo(GeoPoint(17.364, 78.436))
    }

    @Test
    fun parseMultiPolygonTakesTheLargestOuterRing() {
        val small = "[[78.0,17.0],[78.001,17.0],[78.001,17.001],[78.0,17.001],[78.0,17.0]]"
        val big = "[[78.4,17.3],[78.5,17.3],[78.5,17.4],[78.4,17.4],[78.4,17.3]]"
        val json = """{"type":"Feature","geometry":{"type":"MultiPolygon","coordinates":[[$small],[$big]]}}"""
        val ring = FileCityBoundarySource.parse(json)!!
        assertThat(ring.first()).isEqualTo(GeoPoint(17.3, 78.4))
    }

    @Test
    fun parseRejectsBrokenOrEmptyGeoJson() {
        assertThat(FileCityBoundarySource.parse("not json")).isNull()
        assertThat(FileCityBoundarySource.parse("""{"type":"Point","coordinates":[1,2]}""")).isNull()
        assertThat(FileCityBoundarySource.parse("""{"type":"Polygon","coordinates":[[[1,2],[3,4]]]}""")).isNull()
        assertThat(FileCityBoundarySource.parse("""{"type":"Polygon","coordinates":[]}""")).isNull()
        assertThat(FileCityBoundarySource.parse("""{"type":"Polygon","coordinates":[[[1,2],["x",4],[5,6]]]}""")).isNull()
    }

    private fun boundaryFolder(withFile: Boolean): File {
        val dir = folder.newFolder("boundaries")
        if (withFile) File(dir, "india-telangana-hyderabad.geojson").writeText(square)
        return dir
    }

    @Test
    fun sourceReadsTheFileOfTheCity() = runTest {
        val io = StandardTestDispatcher(testScheduler)
        assertThat(FileCityBoundarySource(boundaryFolder(true), io).boundaryOf(city)).hasSize(4)
    }

    @Test
    fun sourceHasNoBoundaryWithoutAFile() = runTest {
        val io = StandardTestDispatcher(testScheduler)
        assertThat(FileCityBoundarySource(boundaryFolder(false), io).boundaryOf(city)).isNull()
    }

    @Test
    fun writerSavesACityCircleAsACityPlace() = runTest {
        val io = StandardTestDispatcher(testScheduler)
        val store = FilePlaceStore(File(folder.root, "places.json"), io)
        val writer = StoreCityPlaceWriter(store, FileCityBoundarySource(boundaryFolder(false), io))
        val result = writer.add(CityPlaceRequest(city, Level.GUARD, CityArea.Radius(15_000)))
        assertThat(result).isInstanceOf(PlaceAddResult.Saved::class.java)
        val place = store.places.first().single()
        assertThat(place.city).isTrue()
        assertThat(place.name).isEqualTo("Hyderabad")
        assertThat(place.radiusM).isEqualTo(15_000.0)
        assertThat(place.outline).isNull()
        assertThat(place.target).isEqualTo(PlaceTarget.ToLevel(Level.GUARD))
    }

    @Test
    fun writerSavesTheBoundaryAsAnOutlinePlace() = runTest {
        val io = StandardTestDispatcher(testScheduler)
        val store = FilePlaceStore(File(folder.root, "places.json"), io)
        val writer = StoreCityPlaceWriter(store, FileCityBoundarySource(boundaryFolder(true), io))
        assertThat(writer.hasBoundary(city)).isTrue()
        val result = writer.add(CityPlaceRequest(city, Level.LOCKDOWN, CityArea.Boundary))
        assertThat(result).isInstanceOf(PlaceAddResult.Saved::class.java)
        val place = store.places.first().single()
        assertThat(place.outline).hasSize(4)
        assertThat(place.contains(17.384, 78.456)).isTrue()
        assertThat(place.contains(17.45, 78.456)).isFalse()
    }

    @Test
    fun writerRefusesAGoneBoundaryAndSavesNothing() = runTest {
        val io = StandardTestDispatcher(testScheduler)
        val store = FilePlaceStore(File(folder.root, "places.json"), io)
        val writer = StoreCityPlaceWriter(store, FileCityBoundarySource(boundaryFolder(false), io))
        assertThat(writer.hasBoundary(city)).isFalse()
        assertThat(writer.add(CityPlaceRequest(city, Level.GUARD, CityArea.Boundary))).isEqualTo(PlaceAddResult.NoBoundary)
        assertThat(store.places.first()).isEmpty()
    }
}
