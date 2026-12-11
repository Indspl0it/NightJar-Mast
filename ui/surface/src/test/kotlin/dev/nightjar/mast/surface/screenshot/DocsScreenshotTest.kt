package dev.nightjar.mast.ui.surface.screenshot

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.widget.FrameLayout
import androidx.compose.ui.unit.DpSize
import androidx.glance.appwidget.ExperimentalGlanceRemoteViewsApi
import androidx.glance.appwidget.GlanceRemoteViews
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.ui.surface.tile.SurfaceShape
import dev.nightjar.mast.ui.surface.tile.SurfaceSim
import dev.nightjar.mast.ui.surface.tile.surfaceState
import dev.nightjar.mast.ui.surface.widget.NightJarWidget
import dev.nightjar.mast.ui.surface.widget.WidgetContent
import dev.nightjar.mast.ui.surface.widget.WidgetModel
import java.util.TimeZone
import kotlinx.coroutines.runBlocking
import nightjar.contract.v1.NetType
import org.junit.After
import org.junit.Assume
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The images of the documentation website for the home screen widget: both sizes in the dark theme, for
 * the clear state and an alert. The widget content is rendered the way the launcher gets it: Glance turns it
 * into remote views, and the test inflates them at the widget size. The state is synthetic: no identifier,
 * no cell ID.
 *
 * The images are not goldens, so plain test and verify runs skip this class. The record task with a filter
 * on this class writes them to `build/outputs/docs-screens/`. The quick settings tile is drawn by the system
 * and has no JVM render.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "en-rGB-night-xxhdpi")
@OptIn(ExperimentalGlanceRemoteViewsApi::class)
class DocsScreenshotTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private val zoneBefore: TimeZone = TimeZone.getDefault()

    @Before
    fun onlyWhenRecording() {
        Assume.assumeTrue(
            "Documentation images record only under recordRoborazziDebug",
            System.getProperty("roborazzi.test.record") == "true",
        )
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
    }

    @After
    fun restoreZone() {
        TimeZone.setDefault(zoneBefore)
    }

    private val clear = WidgetModel.from(
        surfaceState(
            sims = listOf(
                SurfaceSim(SimSlot(0), NetType.NET_TYPE_NR_SA, verdict = null, band = "n78"),
                SurfaceSim(SimSlot(1), NetType.NET_TYPE_LTE, verdict = null, band = "B3"),
            ),
            checkedAtMillis = CHECKED_AT_MILLIS,
        ),
    )

    private val alert = WidgetModel.from(
        surfaceState(
            shape = SurfaceShape.BURST,
            verdict = Verdict.LIKELY_ATTACK,
            sims = listOf(
                SurfaceSim(SimSlot(0), NetType.NET_TYPE_GSM, Verdict.LIKELY_ATTACK),
                SurfaceSim(SimSlot(1), NetType.NET_TYPE_LTE, verdict = null),
            ),
            checkedAtMillis = CHECKED_AT_MILLIS,
        ),
    )

    @Test
    fun clearWide() = shot("widget-wide", clear, NightJarWidget.WIDE)

    @Test
    fun clearSmall() = shot("widget-small", clear, NightJarWidget.SMALL)

    @Test
    fun alertWide() = shot("widget-wide-alert", alert, NightJarWidget.WIDE)

    private fun shot(name: String, model: WidgetModel, size: DpSize) {
        val root = render(model, size)
        val bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(bitmap))
        bitmap.captureRoboImage(filePath = "$DOCS_DIR/$name.png")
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

    private companion object {
        const val DOCS_DIR = "build/outputs/docs-screens"

        /** 14:02 UTC on a fixed day: the footer reads the same on every machine. */
        const val CHECKED_AT_MILLIS = 1_700_000_000_000L - 1_700_000_000_000L % 86_400_000L + (14 * 60 + 2) * 60_000L
    }
}
