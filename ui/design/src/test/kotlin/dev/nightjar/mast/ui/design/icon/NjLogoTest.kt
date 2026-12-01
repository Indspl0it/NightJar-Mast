package dev.nightjar.mast.ui.design.icon

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.google.common.truth.Truth.assertThat
import org.junit.Test

/** The logo keeps the design kit geometry and name. */
class NjLogoTest {

    @Test
    fun descriptionIsTheBrandName() {
        assertThat(NJ_LOGO_DESCRIPTION).isEqualTo("NightJar")
    }

    @Test
    fun heightKeepsTheEightyBySixtySixShape() {
        assertThat(njLogoHeight(80.dp).value).isWithin(0.001f).of(66f)
        assertThat(njLogoHeight(28.dp).value).isWithin(0.001f).of(23.1f)
    }

    @Test
    fun threeArcsGrowFromFaintToFull() {
        assertThat(NjLogoGeometry.arcs).hasSize(3)
        assertThat(NjLogoGeometry.arcAlphas).containsExactly(0.35f, 0.65f, 1f).inOrder()
    }

    @Test
    fun badWidthsGiveASafeHeight() {
        assertThat(njLogoHeight((-10).dp).value).isEqualTo(0f)
        assertThat(njLogoHeight(Dp.Unspecified).value).isWithin(0.001f).of(23.1f)
    }
}
