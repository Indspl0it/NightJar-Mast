package dev.nightjar.mast.ui.surface.widget

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.ColorFilter
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.LocalContext
import androidx.glance.LocalSize
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.provideContent
import androidx.glance.background
import androidx.glance.layout.Alignment
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxHeight
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.layout.size
import androidx.glance.layout.width
import androidx.glance.semantics.contentDescription
import androidx.glance.semantics.semantics
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import dev.nightjar.mast.core.api.nav.Route
import dev.nightjar.mast.ui.surface.router.SurfaceRouteIntents
import dev.nightjar.mast.ui.surface.tile.SurfaceProtection
import dev.nightjar.mast.ui.surface.tile.TileText
import dev.nightjar.mast.ui.surface.tile.surfaceSeen
import dev.nightjar.mast.ui.surface.tile.surfaceStates
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The receiver of the home screen widget.
 *
 * The manifest requires the app widget permission, so only the system can send to it.
 */
class NightJarWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = NightJarWidget()
}

/**
 * The home screen widget, in two sizes:
 * - 2×2: the verdict shape and the verdict word.
 * - 4×2: the same, the monitoring chip, a footer with the level and the time of the last check,
 *   and one row for each SIM with its network type, its band and its verdict shape.
 *
 * A tap on the widget opens Status. A tap on a SIM row opens the radio screen of that SIM. The
 * widget shows no identifier and no cell ID. It never polls: [WidgetUpdateTrigger] redraws it.
 * When the app gives no state, it shows the "not known" form, which never reads as safe.
 */
internal class NightJarWidget : GlanceAppWidget() {

    override val sizeMode: SizeMode = SizeMode.Responsive(setOf(SMALL, WIDE))

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        // The widget updates, so a person can see it: the state is worked out again from the clock.
        surfaceSeen(context)
        val initial = WidgetModels.latest.value ?: firstModel(surfaceStates(context))
        // The flow is built once here, not again on each composition.
        val updates = WidgetModels.latest.filterNotNull()
        provideContent {
            val model by updates.collectAsState(initial)
            WidgetContent(model)
        }
    }

    /** The model of the first state, or the "not known" model when none comes in time. */
    private suspend fun firstModel(states: Flow<SurfaceProtection>?): WidgetModel {
        if (states == null) return WidgetModel.UNKNOWN
        val first = try {
            withTimeoutOrNull(FIRST_STATE_TIMEOUT_MS) { states.firstOrNull() }
        } catch (e: CancellationException) {
            if (e is TimeoutCancellationException) null else throw e
        } catch (e: RuntimeException) {
            null
        }
        return WidgetModel.from(first)
    }

    companion object {
        /** The 2×2 size. */
        val SMALL: DpSize = DpSize(110.dp, 110.dp)

        /** The 4×2 size, with the SIM rows. */
        val WIDE: DpSize = DpSize(250.dp, 110.dp)

        /** The longest wait for the first state when the widget draws before the trigger ran. */
        const val FIRST_STATE_TIMEOUT_MS: Long = 2_000L

        /** The most SIM rows that the 4×2 size shows. */
        const val MAX_SIM_ROWS: Int = 2
    }
}

/** The base size of the verdict word. */
private const val WORD_FONT_SP: Float = 16f

/** The base size of the health chip text. */
private const val CHIP_FONT_SP: Float = 12f

/** The base size of the footer text. */
private const val FOOTER_FONT_SP: Float = 10f

/** The base size of the SIM row texts. */
private const val SIM_FONT_SP: Float = 12f

/** The size of the verdict mark. */
private val MARK_SIZE = 24.dp

/**
 * The width of the verdict column of the 4x2 size. The SIM rows take the rest. The SIM text column must
 * stay wide enough for the longest network word ("Satellite") on one line, so no word breaks inside.
 */
private val VERDICT_COLUMN_WIDTH = 120.dp

/** The height of one SIM row: the smallest touch target. */
private val SIM_ROW_HEIGHT = 48.dp

/**
 * The largest text scale of the widget texts. A launcher gives the widget a fixed cell size (about
 * 110 dp high), so at a larger scale the texts cannot fit. Above this scale the texts stay at this
 * size; the app screens keep the full scale.
 */
private const val MAX_TEXT_SCALE: Float = 1.2f

/**
 * The size in sp that shows [baseSp] at the user font scale [fontScale], but never larger than
 * [MAX_TEXT_SCALE] times [baseSp] on the screen.
 */
internal fun cappedFontSize(baseSp: Float, fontScale: Float): Float =
    if (fontScale <= MAX_TEXT_SCALE || fontScale <= 0f) baseSp else baseSp * MAX_TEXT_SCALE / fontScale

/**
 * The widget content of [model]. Internal so the screenshot tests render the same function.
 *
 * - 2x2: the mark, and the verdict word under it, so the word has the full width.
 * - 4x2: a verdict column (mark and health chip, word under them) and, next to it, one 48 dp row
 *   for each SIM.
 *   Two rows and the verdict do not fit above each other in the 110 dp height of the widget.
 */
@Composable
internal fun WidgetContent(model: WidgetModel) {
    val context = LocalContext.current
    val resources = context.resources
    val wide = LocalSize.current.width >= NightJarWidget.WIDE.width
    val openStatus = SurfaceRouteIntents.openRoute(context.packageName, Route.Status)
    val root = GlanceModifier
        .fillMaxSize()
        .background(WidgetPalette.background)
        .cornerRadius(24.dp)
        .clickable(actionStartActivity(openStatus))
        .semantics { contentDescription = WidgetText.contentDescription(resources, model) }
    if (wide) {
        Row(modifier = root.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(
                modifier = GlanceModifier.width(VERDICT_COLUMN_WIDTH).fillMaxHeight().padding(vertical = 8.dp),
                verticalAlignment = Alignment.Top,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    VerdictMark(model)
                    Spacer(GlanceModifier.width(6.dp))
                    HealthChip(model)
                }
                Spacer(GlanceModifier.height(4.dp))
                VerdictWord(model, GlanceModifier.fillMaxWidth())
                Footer(model)
            }
            Spacer(GlanceModifier.width(4.dp))
            Column(modifier = GlanceModifier.defaultWeight(), verticalAlignment = Alignment.CenterVertically) {
                model.sims.take(NightJarWidget.MAX_SIM_ROWS).forEach { sim -> SimRow(sim) }
            }
        }
    } else {
        Column(modifier = root.padding(12.dp), verticalAlignment = Alignment.Top) {
            VerdictMark(model)
            Spacer(GlanceModifier.height(2.dp))
            VerdictWord(model, GlanceModifier.fillMaxWidth())
        }
    }
}

/** The footer line of the 4x2 size: level and time of the last check. Nothing when neither is known. */
@Composable
private fun Footer(model: WidgetModel) {
    val context = LocalContext.current
    val resources = context.resources
    val text = WidgetText.footer(resources, model) { millis ->
        android.text.format.DateFormat.getTimeFormat(context).format(java.util.Date(millis))
    } ?: return
    Text(
        text = text,
        style = TextStyle(
            color = WidgetPalette.textSecondary,
            fontSize = cappedFontSize(FOOTER_FONT_SP, resources.configuration.fontScale).sp,
        ),
        maxLines = 2,
        modifier = GlanceModifier.fillMaxWidth().padding(top = 2.dp),
    )
}

@Composable
private fun VerdictMark(model: WidgetModel) {
    Image(
        provider = ImageProvider(TileText.iconRes(model.icon)),
        contentDescription = null,
        colorFilter = ColorFilter.tint(WidgetPalette.mark(model.icon, model.word)),
        modifier = GlanceModifier.size(MARK_SIZE),
    )
}

@Composable
private fun VerdictWord(model: WidgetModel, modifier: GlanceModifier) {
    val resources = LocalContext.current.resources
    Text(
        text = WidgetText.word(resources, model.word),
        style = TextStyle(
            color = WidgetPalette.text,
            fontSize = cappedFontSize(WORD_FONT_SP, resources.configuration.fontScale).sp,
            fontWeight = FontWeight.Medium,
        ),
        maxLines = 2,
        modifier = modifier,
    )
}

@Composable
private fun HealthChip(model: WidgetModel) {
    val resources = LocalContext.current.resources
    Text(
        text = resources.getString(WidgetText.healthRes(model.health)),
        style = TextStyle(
            color = WidgetPalette.textSecondary,
            fontSize = cappedFontSize(CHIP_FONT_SP, resources.configuration.fontScale).sp,
        ),
        maxLines = 1,
        modifier = GlanceModifier
            .background(WidgetPalette.chip)
            .cornerRadius(8.dp)
            .padding(horizontal = 6.dp, vertical = 2.dp),
    )
}

/** One SIM row: the SIM number chip, the network type (at most two lines) and the verdict glyph. */
@Composable
private fun SimRow(sim: WidgetSim) {
    val context = LocalContext.current
    val resources = context.resources
    val size = cappedFontSize(SIM_FONT_SP, resources.configuration.fontScale).sp
    val openSim = SurfaceRouteIntents.openRoute(context.packageName, Route.Sim(sim.slot.coerceAtLeast(0)))
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = GlanceModifier
            .fillMaxWidth()
            .height(SIM_ROW_HEIGHT)
            .clickable(actionStartActivity(openSim))
            .semantics { contentDescription = WidgetText.simContentDescription(resources, sim) },
    ) {
        Text(
            text = WidgetText.simNumber(resources, sim.slot),
            style = TextStyle(color = WidgetPalette.text, fontSize = size, fontWeight = FontWeight.Medium),
            maxLines = 1,
            modifier = GlanceModifier
                .background(WidgetPalette.chip)
                .cornerRadius(8.dp)
                .padding(horizontal = 4.dp, vertical = 2.dp),
        )
        Spacer(GlanceModifier.width(4.dp))
        Text(
            text = WidgetText.wideNetLabel(resources, sim),
            style = TextStyle(color = WidgetPalette.net(sim.net), fontSize = size, fontWeight = FontWeight.Medium),
            maxLines = 2,
            modifier = GlanceModifier.defaultWeight(),
        )
        Spacer(GlanceModifier.width(4.dp))
        Image(
            provider = ImageProvider(TileText.iconRes(sim.icon)),
            contentDescription = null,
            colorFilter = ColorFilter.tint(WidgetPalette.textSecondary),
            modifier = GlanceModifier.size(16.dp),
        )
    }
}
