package dev.nightjar.mast.app.wiring.places

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.read.MapPosition
import dev.nightjar.mast.policy.triggers.place.FilePlaceStore
import dev.nightjar.mast.policy.triggers.place.Place
import dev.nightjar.mast.policy.triggers.place.PlaceTarget
import dev.nightjar.mast.ui.map.vm.PlaceWriteResult
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class StoreMapPlaceWriterTest {
    @get:Rule
    val folder = TemporaryFolder()

    // A synthetic point in the open sea, far from any real address.
    private val at = MapPosition(0.5, -20.25)

    private fun newFile(): File = folder.newFile("places.json").also { it.delete() }

    private fun store(file: File = newFile()) = FilePlaceStore(file, UnconfinedTestDispatcher())

    @Test
    fun `a named place keeps the typed name and gets a store ID`() = runTest {
        val store = store()
        val writer = StoreMapPlaceWriter(store)

        assertThat(writer.add("Home Office", at, Level.LOCKDOWN, 1_000)).isEqualTo(PlaceWriteResult.Saved("place-1"))

        val saved = store.places.first().single()
        assertThat(saved.id).isEqualTo("place-1")
        assertThat(saved.name).isEqualTo("Home Office")
        assertThat(saved.lat).isEqualTo(0.5)
        assertThat(saved.lon).isEqualTo(-20.25)
        assertThat(saved.radiusM).isEqualTo(1_000.0)
        assertThat(saved.target).isEqualTo(PlaceTarget.ToLevel(Level.LOCKDOWN))
        assertThat(saved.enabled).isTrue()
    }

    @Test
    fun `a name in any script is kept as typed and never turned into an ID`() = runTest {
        val store = store()
        val writer = StoreMapPlaceWriter(store)

        writer.add("Café Zoë", at, Level.GUARD, 500)
        writer.add("ジム", at, Level.GUARD, 500)

        val names = store.places.first().associate { it.id to it.name }
        assertThat(names).containsExactly("place-1", "Café Zoë", "place-2", "ジム")
    }

    @Test
    fun `the same name twice gives two places and never replaces the first`() = runTest {
        val store = store()
        val writer = StoreMapPlaceWriter(store)

        writer.add("Gym", at, Level.GUARD, 500)
        writer.add("Gym", MapPosition(0.6, -20.25), Level.LOCKDOWN, 250)

        val places = store.places.first()
        assertThat(places.map { it.id }).containsExactly("place-1", "place-2")
        assertThat(places.map { it.name }).containsExactly("Gym", "Gym")
    }

    @Test
    fun `a blank name saves the place with no name`() = runTest {
        val store = store()
        val writer = StoreMapPlaceWriter(store)

        writer.add("   ", at, Level.GUARD, 500)

        assertThat(store.places.first().single().name).isNull()
    }

    @Test
    fun `a long name is cut to the limit`() = runTest {
        val store = store()
        val writer = StoreMapPlaceWriter(store)

        writer.add("x".repeat(Place.MAX_NAME + 10), at, Level.GUARD, 500)

        assertThat(store.places.first().single().name).hasLength(Place.MAX_NAME)
    }

    @Test
    fun `the radius stays inside the limits of the store`() = runTest {
        val store = store()
        val writer = StoreMapPlaceWriter(store)

        writer.add("Small", at, Level.GUARD, 1)
        writer.add("Large", at, Level.GUARD, 10_000_000)

        val radii = store.places.first().map { it.radiusM }
        assertThat(radii).containsExactly(Place.MIN_RADIUS_M, Place.MAX_RADIUS_M)
    }

    @Test
    fun `a full store answers full and keeps every place`() = runTest {
        val store = store()
        val writer = StoreMapPlaceWriter(store)
        repeat(Place.MAX_PLACES) { writer.add("P$it", at, Level.GUARD, 500) }

        assertThat(writer.add("One more", at, Level.GUARD, 500)).isEqualTo(PlaceWriteResult.Full)
        assertThat(store.places.first()).hasSize(Place.MAX_PLACES)
    }

    @Test
    fun `the name survives a new store on the same file`() = runTest {
        val file = newFile()
        StoreMapPlaceWriter(store(file)).add("Home", at, Level.GUARD, 500)

        assertThat(store(file).places.first().single().name).isEqualTo("Home")
    }

    /**
     * The map and the places rules screen add a place at the same moment from two threads. Before the
     * store picked the ID under its own lock, each port read the free ID under its own lock, both got
     * `place-1`, and the second put replaced the first place: this test then saw one place, not two.
     */
    @Test
    fun `two screens that add at once never share an ID`() {
        val store = FilePlaceStore(newFile(), Dispatchers.IO)
        val writer = StoreMapPlaceWriter(store)
        val rounds = 20
        repeat(rounds) { round ->
            val start = CountDownLatch(1)
            val results = runBlocking(Dispatchers.Default) {
                val a = async { start.await(5, TimeUnit.SECONDS); writer.add("A$round", at, Level.GUARD, 500) }
                val b = async {
                    start.await(5, TimeUnit.SECONDS)
                    store.addWithFreeId { id ->
                        Place(id = id, lat = 0.7, lon = -20.25, target = PlaceTarget.ToLevel(Level.LOCKDOWN))
                    }
                }
                start.countDown()
                listOf(a, b).awaitAll()
            }
            assertThat(results).doesNotContain(null)
        }
        val places = runBlocking { store.places.first() }
        assertThat(places).hasSize(rounds * 2)
        assertThat(places.map { it.id }.toSet()).hasSize(rounds * 2)
    }
}
