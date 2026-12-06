package dev.nightjar.mast.app.wiring.towers

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.app.wiring.baseline.AreaLearningTracker
import dev.nightjar.mast.app.wiring.baseline.AreaPosition
import dev.nightjar.mast.app.wiring.baseline.ServingTower
import dev.nightjar.mast.core.api.model.AreaKey
import org.junit.Test

// Synthetic test data only: test PLMN 001-01, a position that is not a real person's place.

class AutoBlockAreasTest {
    private val now = 1_700_000_000_000L
    private val fix = AreaPosition(tsMs = now - 1_000L, lat = 12.97, lon = 77.59)
    private val tower = ServingTower("001-01", 7L)

    @Test
    fun `a fresh fix and a serving tower give the GPS area first and the tower area second`() {
        val areas = AutoBlockAreas.compute(now, fix, listOf(tower))

        assertThat(areas.map { it.kind }).containsExactly(AreaKey.Kind.GPS, AreaKey.Kind.TOWER).inOrder()
    }

    @Test
    fun `no fix gives the tower area alone`() {
        val areas = AutoBlockAreas.compute(now, null, listOf(tower))

        assertThat(areas.map { it.kind }).containsExactly(AreaKey.Kind.TOWER)
    }

    @Test
    fun `an old fix gives no GPS area`() {
        val old = fix.copy(tsMs = now - AreaLearningTracker.MAX_FIX_AGE_MS - 1)

        assertThat(AutoBlockAreas.compute(now, old, emptyList())).isEmpty()
    }

    @Test
    fun `a fix far in the future gives no GPS area`() {
        val future = fix.copy(tsMs = now + AreaLearningTracker.MAX_FUTURE_SKEW_MS + 1)

        assertThat(AutoBlockAreas.compute(now, future, emptyList())).isEmpty()
    }

    @Test
    fun `no fix and no tower means the place is not known`() {
        assertThat(AutoBlockAreas.compute(now, null, emptyList())).isEmpty()
    }

    @Test
    fun `a tower area that is not valid is left out and the same tower on two SIMs counts once`() {
        val bad = ServingTower("not a plmn", 7L)
        val reserved = ServingTower("001-01", 0xFFFFL)

        val areas = AutoBlockAreas.compute(now, null, listOf(bad, reserved, tower, tower))

        assertThat(areas).hasSize(1)
    }
}
