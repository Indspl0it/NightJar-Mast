package dev.nightjar.mast.app.wiring.towers

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.feature.PresetValue
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.policy.triggers.place.Place
import dev.nightjar.mast.policy.triggers.place.PlaceSource
import dev.nightjar.mast.policy.triggers.place.PlaceTarget
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertThrows
import org.junit.Test

class StorePlaceReaderTest {

    private class Source(initial: List<Place>) : PlaceSource {
        val state = MutableStateFlow(initial)
        override val places: Flow<List<Place>> = state
    }

    private fun place(
        id: String,
        lat: Double = 52.52,
        lon: Double = 13.405,
        radiusM: Double = 250.0,
        target: PlaceTarget = PlaceTarget.ToLevel(Level.LOCKDOWN),
    ) = Place(id = id, lat = lat, lon = lon, radiusM = radiusM, target = target)

    // The same rule as the app wiring: the typed name, else "Place <n>", else "Place". Never the ID.
    private fun reader(source: Source) = StorePlaceReader(source) { place ->
        place.name ?: StorePlaceReader.numberOf(place.id)?.let { "Place $it" } ?: "Place"
    }

    @Test
    fun `places come in name order and 2 comes before 10`() = runTest {
        val source = Source(listOf(place("place-10"), place("place-2"), place("place-1")))

        reader(source).places().test {
            assertThat(awaitItem().map { it.name }).containsExactly("Place 1", "Place 2", "Place 10").inOrder()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `a place keeps its centre radius and level`() = runTest {
        val source = Source(listOf(place("place-1", lat = 48.1, lon = 11.5, radiusM = 249.6)))

        reader(source).places().test {
            val summary = awaitItem().single()
            assertThat(summary.placeId).isEqualTo("place-1")
            assertThat(summary.lat).isEqualTo(48.1)
            assertThat(summary.lon).isEqualTo(11.5)
            assertThat(summary.radiusM).isEqualTo(250)
            assertThat(summary.level).isEqualTo(Level.LOCKDOWN)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `a place with a set of feature values has no level`() = runTest {
        val shieldSet = PlaceTarget.ToValues(mapOf("block_2g" to PresetValue.On))
        val source = Source(listOf(place("place-1", target = shieldSet)))

        reader(source).places().test {
            assertThat(awaitItem().single().level).isNull()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `a typed name shows as it is and a place without one never shows its ID`() = runTest {
        val named = place("place-1").copy(name = "Café Zoë")
        val source = Source(listOf(named, place("place-2"), place("home")))

        reader(source).places().test {
            assertThat(awaitItem().associate { it.placeId to it.name })
                .containsExactly("place-1", "Café Zoë", "place-2", "Place 2", "home", "Place")
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `places emit again when the store changes and not when it holds the same places`() = runTest {
        val source = Source(emptyList())

        reader(source).places().test {
            assertThat(awaitItem()).isEmpty()
            source.state.value = listOf(place("place-1"))
            assertThat(awaitItem().map { it.placeId }).containsExactly("place-1")
            source.state.value = listOf(place("place-1"))
            expectNoEvents()
            source.state.value = emptyList()
            assertThat(awaitItem()).isEmpty()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `the place at a point is the smallest place that holds it`() = runTest {
        val source = Source(
            listOf(
                place("place-1", radiusM = 5_000.0),
                place("place-2", radiusM = 300.0),
                place("place-3", lat = 40.0, lon = 10.0, radiusM = 300.0),
            ),
        )

        reader(source).placeAt(52.5201, 13.4051).test {
            assertThat(awaitItem()?.placeId).isEqualTo("place-2")
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `the place at a point with no place around it is null`() = runTest {
        val source = Source(listOf(place("place-1", radiusM = 300.0)))

        reader(source).placeAt(52.60, 13.405).test {
            assertThat(awaitItem()).isNull()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `a point just inside the radius is in the place and a point just outside is not`() = runTest {
        val centre = place("place-1", radiusM = 1_000.0)
        val source = Source(listOf(centre))
        // One degree of latitude is about 111 195 m.
        val inside = centre.lat + 900.0 / 111_195.0
        val outside = centre.lat + 1_100.0 / 111_195.0

        reader(source).placeAt(inside, centre.lon).test {
            assertThat(awaitItem()?.placeId).isEqualTo("place-1")
            cancelAndIgnoreRemainingEvents()
        }
        reader(source).placeAt(outside, centre.lon).test {
            assertThat(awaitItem()).isNull()
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `two places of the same radius give the one with the lower id`() = runTest {
        val source = Source(listOf(place("place-9"), place("place-3")))

        reader(source).placeAt(52.52, 13.405).test {
            assertThat(awaitItem()?.placeId).isEqualTo("place-3")
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `a point that is not on the earth is refused when the call is made`() {
        val subject = reader(Source(emptyList()))

        assertThrows(IllegalArgumentException::class.java) { subject.placeAt(Double.NaN, 13.0) }
        assertThrows(IllegalArgumentException::class.java) { subject.placeAt(91.0, 13.0) }
        assertThrows(IllegalArgumentException::class.java) { subject.placeAt(52.0, -181.0) }
        assertThrows(IllegalArgumentException::class.java) { subject.placeAt(52.0, Double.POSITIVE_INFINITY) }
    }

    @Test
    fun `the number at the end of an id`() {
        assertThat(StorePlaceReader.numberOf("place-12")).isEqualTo(12)
        assertThat(StorePlaceReader.numberOf("home")).isNull()
        assertThat(StorePlaceReader.numberOf("place-99999999999")).isNull()
    }
}
