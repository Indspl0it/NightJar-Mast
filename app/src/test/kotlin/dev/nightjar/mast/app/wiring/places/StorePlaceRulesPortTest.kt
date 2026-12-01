package dev.nightjar.mast.app.wiring.places

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.policy.triggers.place.FilePlaceStore
import dev.nightjar.mast.policy.triggers.place.Place
import dev.nightjar.mast.policy.triggers.place.PlaceFix
import dev.nightjar.mast.policy.triggers.place.PlaceLocationSource
import dev.nightjar.mast.policy.triggers.place.PlaceTarget
import dev.nightjar.mast.ui.protect.rules.places.PlaceAddResult
import dev.nightjar.mast.ui.protect.rules.places.PlaceRule
import java.io.File
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
class StorePlaceRulesPortTest {
    @get:Rule
    val folder = TemporaryFolder()

    /** A synthetic fix in the open sea, far from any real address. */
    private val fix = PlaceFix(lat = 0.5, lon = -20.25, accuracyM = 8.0, elapsedNs = 1, wallMs = 1, provider = "gps")

    private class FakeLocation(var next: PlaceFix?) : PlaceLocationSource {
        var asked = 0
        override suspend fun currentFix(timeoutMs: Long): PlaceFix? {
            asked++
            return next
        }
    }

    private fun store(file: File = folder.newFile("places.json").also { it.delete() }) =
        FilePlaceStore(file, UnconfinedTestDispatcher())

    @Test
    fun `add here saves a satellite fix as a level place with the first free ID`() = runTest {
        val store = store()
        val location = FakeLocation(fix)
        val port = StorePlaceRulesPort(store, location, permission = { true })

        assertThat(port.addHere(Level.LOCKDOWN, 20)).isEqualTo(PlaceAddResult.Saved("place-1"))
        assertThat(port.addHere(Level.GUARD, 1_000)).isEqualTo(PlaceAddResult.Saved("place-2"))

        assertThat(location.asked).isEqualTo(2)
        val saved = store.places.first()
        assertThat(saved.map { it.id }).containsExactly("place-1", "place-2").inOrder()
        // The radius is kept inside the store limits.
        assertThat(saved.first().radiusM).isEqualTo(Place.MIN_RADIUS_M)
        assertThat(port.places.first().last()).isEqualTo(PlaceRule("place-2", Level.GUARD, 1_000, enabled = true))
    }

    @Test
    fun `no permission, no fix or a made-up fix saves nothing`() = runTest {
        val store = store()
        assertThat(StorePlaceRulesPort(store, FakeLocation(fix), permission = { false }).addHere(Level.GUARD, 250))
            .isEqualTo(PlaceAddResult.NoPermission)
        assertThat(StorePlaceRulesPort(store, FakeLocation(null), permission = { true }).addHere(Level.GUARD, 250))
            .isEqualTo(PlaceAddResult.NoLocation)
        val madeUp = StorePlaceRulesPort(store, FakeLocation(fix.copy(mock = true)), permission = { true })
        assertThat(madeUp.addHere(Level.GUARD, 250))
            .isEqualTo(PlaceAddResult.NoLocation)
        assertThat(store.places.first()).isEmpty()
    }

    @Test
    fun `update keeps the centre and a shield set, and remove deletes the place`() = runTest {
        val store = store()
        val shieldSet = PlaceTarget.ToValues(mapOf("block_2g" to dev.nightjar.mast.core.api.feature.PresetValue.On))
        store.put(Place(id = "home", lat = 0.5, lon = -20.25, radiusM = 250.0, target = shieldSet))
        val port = StorePlaceRulesPort(store, FakeLocation(null), permission = { true })

        assertThat(port.update(PlaceRule("home", level = null, radiusM = 500, enabled = false))).isTrue()
        val changed = store.places.first().single()
        assertThat(changed.target).isEqualTo(shieldSet)
        assertThat(changed.lat).isEqualTo(0.5)
        assertThat(changed.radiusM).isEqualTo(500.0)
        assertThat(changed.enabled).isFalse()

        assertThat(port.update(PlaceRule("home", Level.WATCH, 500, enabled = true))).isTrue()
        assertThat(store.places.first().single().target).isEqualTo(PlaceTarget.ToLevel(Level.WATCH))
        assertThat(port.update(PlaceRule("gone", Level.WATCH, 500, enabled = true))).isFalse()

        assertThat(port.remove("home")).isTrue()
        assertThat(port.remove("home")).isFalse()
        assertThat(store.places.first()).isEmpty()
    }
}
