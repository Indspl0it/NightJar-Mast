package dev.nightjar.mast.ui.design.test

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.read.fakes.DesignSeed
import java.time.ZoneOffset
import java.time.ZonedDateTime
import org.junit.Assert.assertThrows
import org.junit.Test

/** The plain parts of the harness: the matrix and the fixed clock. */
class HarnessModelTest {

    @Test
    fun matrixHasTheDarkAndTheLightVariant() {
        val suffixes = ScreenshotVariant.MATRIX.map { it.suffix }
        assertThat(suffixes).containsExactly("dark_font100_ltr", "light_font100_ltr").inOrder()
        assertThat(ScreenshotVariant.DEFAULT.suffix).isEqualTo("dark_font100_ltr")
        assertThat(ScreenshotVariant.MATRIX.first()).isEqualTo(ScreenshotVariant.DEFAULT)
    }

    @Test
    fun badFontScalesAreRejected() {
        assertThrows(IllegalArgumentException::class.java) { ScreenshotVariant(true, 0f, false) }
        assertThrows(IllegalArgumentException::class.java) { ScreenshotVariant(true, Float.NaN, false) }
    }

    @Test
    fun clockIsFixedAtTheDesignTime() {
        val now = ZonedDateTime.ofInstant(DesignFixtures.CLOCK.instant(), DesignFixtures.ZONE)
        // The seed's 14:10, not the 14:09 of the design status bar, so relative times agree with the seed.
        assertThat(now).isEqualTo(ZonedDateTime.of(2026, 11, 21, 14, 10, 0, 0, ZoneOffset.UTC))
        assertThat(DesignFixtures.NOW_MILLIS).isEqualTo(DesignSeed.NOW_MS)
        assertThat(DesignFixtures.CLOCK.millis()).isEqualTo(DesignFixtures.NOW_MILLIS)
        assertThat(DesignFixtures.SCREEN.width.value).isEqualTo(390f)
        assertThat(DesignFixtures.SCREEN.height.value).isEqualTo(844f)
    }

    @Test
    fun fakesAreNewForEveryCall() {
        assertThat(DesignFixtures.readFakes()).isNotSameInstanceAs(DesignFixtures.readFakes())
    }

    @Test
    fun everyMockupScreenHasItsOwnReference() {
        assertThat(MockupScreen.entries).hasSize(22)
        assertThat(MockupScreen.entries.map { it.fileName }.toSet()).hasSize(22)
        assertThat(MockupScreen.Status.resourcePath).isEqualTo("mockup/Status.png")
    }
}
