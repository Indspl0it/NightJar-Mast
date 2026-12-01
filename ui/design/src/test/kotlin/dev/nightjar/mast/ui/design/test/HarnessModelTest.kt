package dev.nightjar.mast.ui.design.test

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.read.fakes.DesignSeed
import java.time.ZoneOffset
import java.time.ZonedDateTime
import org.junit.Test

/** The plain parts of the harness: the fixed clock and the fakes. */
class HarnessModelTest {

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
}
