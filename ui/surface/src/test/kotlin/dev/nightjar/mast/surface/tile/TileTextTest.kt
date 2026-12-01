package dev.nightjar.mast.ui.surface.tile

import android.content.Context
import android.content.res.Resources
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.policy.Level
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class TileTextTest {

    private val resources: Resources = ApplicationProvider.getApplicationContext<Context>().resources

    @Test
    fun theLabelIsTheAppName() {
        assertThat(TileText.label(resources)).isEqualTo("NightJar")
    }

    @Test
    fun subtitlesReadAsTheStoryStates() {
        assertThat(TileText.subtitle(resources, TileSubtitle.LevelAndVerdict(Level.GUARD, TileWord.ALL_CLEAR)))
            .isEqualTo("Prevent · Secure")
        assertThat(TileText.subtitle(resources, TileSubtitle.LevelAndVerdict(Level.WATCH, TileWord.WORTH_A_LOOK)))
            .isEqualTo("Detect · Suspicious")
        assertThat(TileText.subtitle(resources, TileSubtitle.LevelAndVerdict(Level.LOCKDOWN, TileWord.LIKELY_ATTACK)))
            .isEqualTo("Lockdown · Threat")
        assertThat(TileText.subtitle(resources, TileSubtitle.MonitoringOff)).isEqualTo("Not monitored")
        assertThat(TileText.subtitle(resources, TileSubtitle.NotKnown)).isEqualTo("Status not known")
    }

    @Test
    fun aLevelThatIsNotKnownSaysSo() {
        assertThat(TileText.subtitle(resources, TileSubtitle.LevelAndVerdict(null, TileWord.NOT_KNOWN)))
            .isEqualTo("Level not known · Not known")
    }

    @Test
    fun theContentDescriptionHasTheNameTheWordAndTheSubtitle() {
        val model = TileModel.from(surfaceState(shape = SurfaceShape.BURST, verdict = Verdict.LIKELY_ATTACK))

        assertThat(TileText.contentDescription(resources, model)).isEqualTo("NightJar. Threat. Prevent · Threat.")
        assertThat(TileText.word(resources, TileModel.UNKNOWN)).isEqualTo("Not known")
    }

    @Test
    fun eachIconHasItsOwnDrawable() {
        val drawables = TileIcon.entries.map { TileText.iconRes(it) }

        assertThat(drawables.toSet()).hasSize(TileIcon.entries.size)
        drawables.forEach { assertThat(resources.getResourceEntryName(it)).startsWith("ic_tile_") }
    }

    @Test
    fun eachWordHasItsOwnText() {
        val words = TileWord.entries.map { resources.getString(TileText.wordRes(it)) }

        assertThat(words.toSet()).hasSize(TileWord.entries.size)
    }
}
