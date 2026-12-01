package dev.nightjar.mast.policy.triggers.place

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.feature.PresetValue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class PlaceStoresTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `places survive a restart and put replaces by ID`() = runTest {
        val file = File(folder.root, "policy/places.json")
        val io = StandardTestDispatcher(testScheduler)
        val store = FilePlaceStore(file, io)
        val work = place(id = "work").copy(target = PlaceTarget.ToValues(mapOf("block_2g" to PresetValue.On)))
        assertThat(store.put(place())).isTrue()
        assertThat(store.put(work)).isTrue()
        assertThat(store.put(place(radiusM = 400.0))).isTrue()
        assertThat(FilePlaceStore(file, io).places.first()).containsExactly(place(radiusM = 400.0), work).inOrder()
        assertThat(store.remove("work")).isTrue()
        assertThat(store.remove("work")).isFalse()
    }

    @Test
    fun `records that are not valid are skipped`() = runTest {
        val file = folder.newFile("places.json")
        file.writeText(
            """
            [
              {"id": "park", "lat": 10.0, "lon": 20.0, "level": "lockdown"},
              {"id": "small", "lat": 10.0, "lon": 20.0, "radius_m": 50.0, "level": "lockdown"},
              {"id": "far", "lat": 95.0, "lon": 20.0, "level": "lockdown"},
              {"id": "none", "lat": 10.0, "lon": 20.0}
            ]
            """.trimIndent(),
        )
        val places = FilePlaceStore(file, StandardTestDispatcher(testScheduler)).places.first()
        assertThat(places).containsExactly(place())
    }

    @Test
    fun `a typed name survives a restart and an old file without names still reads`() = runTest {
        val file = File(folder.root, "policy/places.json")
        val io = StandardTestDispatcher(testScheduler)
        val store = FilePlaceStore(file, io)
        assertThat(store.put(place().copy(name = "Café Zoë"))).isTrue()
        assertThat(FilePlaceStore(file, io).places.first().single().name).isEqualTo("Café Zoë")

        val old = folder.newFile("old.json")
        old.writeText("""[{"id": "park", "lat": 10.0, "lon": 20.0, "level": "lockdown"}]""")
        assertThat(FilePlaceStore(old, io).places.first().single().name).isNull()
    }

    @Test
    fun `a blank or too long stored name is cleaned and the place is kept`() = runTest {
        val file = folder.newFile("names.json")
        val long = "y".repeat(Place.MAX_NAME + 5)
        file.writeText(
            """
            [
              {"id": "a", "lat": 10.0, "lon": 20.0, "level": "lockdown", "name": "   "},
              {"id": "b", "lat": 10.0, "lon": 20.0, "level": "lockdown", "name": "$long"}
            ]
            """.trimIndent(),
        )
        val names = FilePlaceStore(file, StandardTestDispatcher(testScheduler)).places.first().map { it.name }
        assertThat(names).containsExactly(null, "y".repeat(Place.MAX_NAME)).inOrder()
    }

    @Test
    fun `a new place takes the first free store ID and a full store adds nothing`() = runTest {
        val store = FilePlaceStore(File(folder.root, "free.json"), StandardTestDispatcher(testScheduler))
        assertThat(store.put(place(id = "place-1"))).isTrue()
        assertThat(store.put(place(id = "place-3"))).isTrue()

        assertThat(store.addWithFreeId { id -> place(id = id) }).isEqualTo("place-2")
        assertThat(store.addWithFreeId { id -> place(id = id) }).isEqualTo("place-4")

        repeat(Place.MAX_PLACES - 4) { store.addWithFreeId { id -> place(id = id) } }
        assertThat(store.places.first()).hasSize(Place.MAX_PLACES)
        assertThat(store.addWithFreeId { id -> place(id = id) }).isNull()
        assertThat(store.places.first()).hasSize(Place.MAX_PLACES)
    }

    @Test
    fun `a name keeps characters that take two units whole when it is cut`() {
        val emoji = "🏠"
        val raw = "x".repeat(Place.MAX_NAME - 1) + emoji
        assertThat(Place.cleanName(raw)).isEqualTo("x".repeat(Place.MAX_NAME - 1))
        assertThat(Place.cleanName(" \t ")).isNull()
        assertThat(Place.cleanName(null)).isNull()
    }
}
