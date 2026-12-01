package dev.nightjar.mast.ui.protect.rules.places

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.policy.Level
import org.junit.Test

class PlacesMapLayoutTest {
    private fun item(lat: Double, lon: Double, radiusM: Int) =
        PlacesMapItem(lat, lon, radiusM, "Place", "$radiusM m", Level.GUARD, enabled = true)

    @Test
    fun `no places or no room gives no circles`() {
        assertThat(layoutPlaces(emptyList(), 300f, 200f, 10f, 40f, 4f).circles).isEmpty()
        assertThat(layoutPlaces(listOf(item(10.0, 20.0, 500)), 20f, 20f, 10f, 40f, 4f).circles).isEmpty()
    }

    @Test
    fun `every circle fits inside the padded view`() {
        val items = listOf(item(10.0700, 69.9900, 500), item(10.0800, 70.0100, 250), item(10.0600, 69.9700, 5_000))
        val layout = layoutPlaces(items, 360f, 230f, 14f, 50f, 5f)
        layout.circles.forEach { c ->
            assertThat(c.cx - c.radius).isAtLeast(14f - 0.01f)
            assertThat(c.cx + c.radius).isAtMost(360f - 14f + 0.01f)
            assertThat(c.cy - c.radius).isAtLeast(14f - 0.01f)
            assertThat(c.cy + c.radius).isAtMost(230f - 14f - 50f + 0.01f)
        }
    }

    @Test
    fun `radii are to scale and north is up`() {
        val items = listOf(item(10.001, 20.0, 1_000), item(10.0, 20.0, 500))
        val layout = layoutPlaces(items, 400f, 400f, 10f, 20f, 1f)
        val (north, south) = layout.circles
        assertThat(north.radius / south.radius).isWithin(0.001f).of(2f)
        assertThat(north.cy).isLessThan(south.cy)
        assertThat(layout.pxPerMetre).isGreaterThan(0f)
    }

    @Test
    fun `a tiny circle next to a big one keeps the minimum radius`() {
        val items = listOf(item(10.0, 20.0, 50_000), item(10.001, 20.001, 100))
        val layout = layoutPlaces(items, 300f, 300f, 10f, 20f, 6f)
        assertThat(layout.circles[1].radius).isEqualTo(6f)
    }

    @Test
    fun `one place is centred`() {
        val layout = layoutPlaces(listOf(item(10.0, 20.0, 500)), 300f, 300f, 10f, 20f, 4f)
        assertThat(layout.circles.single().cx).isWithin(0.01f).of(150f)
    }

    @Test
    fun `the scale bar length is a round number at most the limit`() {
        assertThat(niceScaleMetres(730.0)).isEqualTo(500)
        assertThat(niceScaleMetres(1_000.0)).isEqualTo(1_000)
        assertThat(niceScaleMetres(2_400.0)).isEqualTo(2_000)
        assertThat(niceScaleMetres(9_999.0)).isEqualTo(5_000)
        assertThat(niceScaleMetres(1.0)).isEqualTo(1)
        assertThat(niceScaleMetres(0.4)).isEqualTo(0)
        assertThat(niceScaleMetres(Double.NaN)).isEqualTo(0)
    }
}
