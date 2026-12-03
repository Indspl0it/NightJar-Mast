package dev.nightjar.mast.ui.surface.screenshot

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.compose.ui.unit.DpSize
import androidx.glance.appwidget.ExperimentalGlanceRemoteViewsApi
import androidx.glance.appwidget.GlanceRemoteViews
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.read.MonitoringState
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.ui.surface.tile.SurfaceShape
import dev.nightjar.mast.ui.surface.tile.SurfaceSim
import dev.nightjar.mast.ui.surface.tile.SurfaceSubtitle
import dev.nightjar.mast.ui.surface.tile.TileModel
import dev.nightjar.mast.ui.surface.tile.TileText
import dev.nightjar.mast.ui.surface.tile.surfaceState
import dev.nightjar.mast.ui.surface.widget.NightJarWidget
import dev.nightjar.mast.ui.surface.widget.WidgetContent
import dev.nightjar.mast.ui.surface.widget.WidgetModel
import kotlinx.coroutines.runBlocking
import nightjar.contract.v1.NetType
import java.util.TimeZone
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Screenshot tests of the home screen widget: both sizes, in the light and the dark theme.
 * Each image also gets a clipping check: every text fits its view, with no ellipsis and no cut
 * line, so the check fails also where the images are not compared.
 *
 * The widget content is rendered the way the launcher gets it: Glance turns it into remote views,
 * and the test inflates them at the widget size.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "en-rUS-xxhdpi")
@OptIn(ExperimentalGlanceRemoteViewsApi::class)
class WidgetScreenshotTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    /** One widget state of the tests. Synthetic: no identifier, no cell ID. */
    private enum class Case(val model: () -> WidgetModel) {
        CLEAR({
            WidgetModel.from(
                surfaceState(
                    sims = listOf(
                        SurfaceSim(SimSlot(0), NetType.NET_TYPE_NR_SA, verdict = null, band = "n78"),
                        SurfaceSim(SimSlot(1), NetType.NET_TYPE_LTE, verdict = null, band = "B3"),
                    ),
                    checkedAtMillis = CHECKED_AT_MILLIS,
                ),
            )
        }),
        LIMITED({
            WidgetModel.from(
                surfaceState(health = MonitoringState.DEGRADED, checkedAtMillis = CHECKED_AT_MILLIS),
            )
        }),
        STARTING({
            WidgetModel.from(
                surfaceState(health = MonitoringState.STARTING, checkedAtMillis = CHECKED_AT_MILLIS),
            )
        }),
        WORTH_A_LOOK({
            WidgetModel.from(
                surfaceState(
                    shape = SurfaceShape.TRIANGLE,
                    verdict = Verdict.WORTH_A_LOOK,
                    sims = listOf(
                        SurfaceSim(SimSlot(0), NetType.NET_TYPE_LTE, Verdict.WORTH_A_LOOK),
                        SurfaceSim(SimSlot(1), NetType.NET_TYPE_NR_SA, verdict = null),
                    ),
                ),
            )
        }),
        LIKELY_ATTACK({
            WidgetModel.from(
                surfaceState(
                    shape = SurfaceShape.BURST,
                    verdict = Verdict.LIKELY_ATTACK,
                    sims = listOf(
                        SurfaceSim(SimSlot(0), NetType.NET_TYPE_GSM, Verdict.LIKELY_ATTACK),
                        SurfaceSim(SimSlot(1), NetType.NET_TYPE_LTE, verdict = null),
                    ),
                ),
            )
        }),
        LOCKDOWN({ WidgetModel.from(surfaceState(lockdown = true, subtitle = SurfaceSubtitle.LOCKDOWN_ON)) }),
        MONITORING_OFF({ WidgetModel.from(surfaceState(monitoring = false, subtitle = SurfaceSubtitle.MONITORING_OFF)) }),
        UNKNOWN_NETWORK({
            WidgetModel.from(
                surfaceState(sims = listOf(SurfaceSim(SimSlot(0), netType = null, verdict = null))),
            )
        }),
        NOT_KNOWN({ WidgetModel.UNKNOWN }),
    }

    @Before
    fun fixClockZone() {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
    }

    @After
    fun resetFontScale() {
        RuntimeEnvironment.setFontScale(1f)
    }

    @Test
    @Config(qualifiers = "+notnight")
    fun lightBothSizes() = renderAll(theme = "light")

    @Test
    @Config(qualifiers = "+night")
    fun darkBothSizes() = renderAll(theme = "dark")

    @Test
    fun everyTileSubtitleStateHasAShortText() {
        val states = listOf(
            surfaceState(),
            surfaceState(level = null, tier = null),
            surfaceState(shape = SurfaceShape.BURST, verdict = Verdict.LIKELY_ATTACK),
            surfaceState(health = MonitoringState.DEGRADED),
            surfaceState(monitoring = false, subtitle = SurfaceSubtitle.MONITORING_OFF),
            surfaceState(lockdown = true, subtitle = SurfaceSubtitle.LOCKDOWN_ON),
            null,
        )
        for (state in states) {
            val model = TileModel.from(state)
            val text = TileText.subtitle(context.resources, model.subtitle)
            assertWithMessage("subtitle of $state").that(text).isNotEmpty()
            // Quick Settings shows about one short line under the label.
            assertWithMessage("subtitle of $state").that(text.length).isAtMost(MAX_TILE_SUBTITLE_CHARS)
        }
    }

    private fun renderAll(theme: String) {
        for (case in Case.entries) {
            for ((sizeName, size) in SIZES) {
                val name = "widget_${case.name.lowercase()}_${sizeName}_$theme"
                val root = render(case.model(), size)
                assertNoClipping(root, name)
                // The host view has no activity, so it is drawn to a bitmap and the bitmap is compared.
                bitmapOf(root).captureRoboImage(filePath = "$GOLDEN_DIR/$name.png")
            }
        }
    }

    /** Renders [model] at [size] through Glance remote views and lays the views out at that size. */
    private fun render(model: WidgetModel, size: DpSize): View {
        val result = runBlocking {
            GlanceRemoteViews().compose(context = context, size = size) { WidgetContent(model) }
        }
        val density = context.resources.displayMetrics.density
        val width = (size.width.value * density).toInt()
        val height = (size.height.value * density).toInt()
        val host = FrameLayout(context)
        val content = result.remoteViews.apply(context, host)
        host.addView(content, FrameLayout.LayoutParams(width, height))
        host.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY),
        )
        host.layout(0, 0, width, height)
        return host
    }

    /** Draws the laid-out [root] into a bitmap of its size. */
    private fun bitmapOf(root: View): Bitmap {
        val bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(bitmap))
        return bitmap
    }

    /** Fails when a visible text is cut: an ellipsis, or lines taller than its view. */
    private fun assertNoClipping(root: View, name: String) {
        val texts = ArrayList<TextView>()
        collectTexts(root, texts)
        assertWithMessage("$name has no text").that(texts).isNotEmpty()
        for (text in texts) {
            val layout = text.layout ?: continue
            val label = "$name: \"${text.text}\""
            for (line in 0 until layout.lineCount) {
                assertWithMessage("$label is cut with an ellipsis").that(layout.getEllipsisCount(line)).isEqualTo(0)
            }
            val room = text.height - text.compoundPaddingTop - text.compoundPaddingBottom
            assertWithMessage("$label is taller than its view").that(layout.height).isAtMost(room)
            assertWithMessage("$label has a cut width").that(text.width).isAtLeast(1)
            // A text that the widget cell cuts off at its edge is clipped too.
            val bounds = Rect(0, 0, text.width, text.height)
            (root as ViewGroup).offsetDescendantRectToMyCoords(text, bounds)
            assertWithMessage("$label ends below the widget").that(bounds.bottom).isAtMost(root.height)
            assertWithMessage("$label ends past the widget edge").that(bounds.right).isAtMost(root.width)
        }
    }

    private fun collectTexts(view: View, out: MutableList<TextView>) {
        if (view.visibility != View.VISIBLE) return
        if (view is TextView && view.text.isNotEmpty()) out += view
        if (view is ViewGroup) for (i in 0 until view.childCount) collectTexts(view.getChildAt(i), out)
    }

    @Test
    fun theWideSizeShowsTheSimRowsAndTheSmallSizeDoesNot() {
        val model = Case.LIKELY_ATTACK.model()
        val small = ArrayList<TextView>().also { collectTexts(render(model, NightJarWidget.SMALL), it) }
        val wide = ArrayList<TextView>().also { collectTexts(render(model, NightJarWidget.WIDE), it) }

        assertThat(wide.size).isGreaterThan(small.size)
    }

    private companion object {
        const val GOLDEN_DIR = "src/test/snapshots/widget"
        const val LARGEST_FONT_SCALE = 2f
        const val MAX_TILE_SUBTITLE_CHARS = 40

        /** 14:02 UTC on a fixed day: the footer reads the same on every machine. */
        const val CHECKED_AT_MILLIS = 1_700_000_000_000L - 1_700_000_000_000L % 86_400_000L + (14 * 60 + 2) * 60_000L

        val SIZES: List<Pair<String, DpSize>> = listOf("2x2" to NightJarWidget.SMALL, "4x2" to NightJarWidget.WIDE)
    }
}
