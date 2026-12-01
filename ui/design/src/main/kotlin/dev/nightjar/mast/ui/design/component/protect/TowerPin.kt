package dev.nightjar.mast.ui.design.component.protect

import androidx.annotation.StringRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.R
import dev.nightjar.mast.ui.design.budget.RecordChartMark
import dev.nightjar.mast.ui.design.budget.SeverityHue
import dev.nightjar.mast.ui.design.component.verdict.spokenLabel
import dev.nightjar.mast.ui.design.theme.NjColors
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/* Cell pin geometry: a 24 dp mark, 2 dp ring stroke, dashed place outline 3 dp on and 3 dp off. */
private val PIN_SIZE = 24.dp
private val PIN_STROKE = 2.dp
private val CLUSTER_SIZE = 40.dp
private val CLUSTER_BADGE = 14.dp
private const val DISC_FRACTION = 0.34f
private const val SQUARE_FRACTION = 0.58f
private const val DIAMOND_FRACTION = 0.42f
private const val CORNER_FRACTION = 0.16f

/** The shape of a cell mark. Each shape is its own form, so colour never carries the meaning. */
enum class CellPinShape(@StringRes internal val descriptionRes: Int) {
    /** A cell this phone used before: a filled disc. */
    Known(R.string.design_protect_pin_known),

    /** A cell not seen before: a ring. */
    New(R.string.design_protect_pin_new),

    /** A cell the user marked untrusted: a diamond in the mark hue. */
    Untrusted(R.string.design_protect_pin_untrusted),

    /** A cell tied to an incident: a rounded square. */
    Incident(R.string.design_protect_pin_alert),

    /** A place the user saved: a dashed circle. */
    Place(R.string.design_protect_pin_place),
}

/**
 * A tower pin of the old kinds, drawn with the new shapes (see [CellPin]).
 */
@Composable
fun TowerPin(
    kind: TowerPinKind,
    modifier: Modifier = Modifier,
    label: String? = null,
    onClick: (() -> Unit)? = null,
) = CellPin(shape = kind.shape(), modifier = modifier, label = label, onClick = onClick)

/**
 * A cell on the map and in the legend, drawn as a shape so it never relies on colour alone:
 * a filled disc for a known cell, a ring for a new cell, a diamond for an untrusted cell, a rounded
 * square for a cell tied to an incident, and a dashed circle for a place. Only the diamond uses the
 * mark hue, because only an untrusted cell is the screen's chart mark. All other shapes are neutral.
 * TalkBack reads the kind and [label]. With [onClick] the pin is one button with a 48 dp hit area.
 */
@Composable
fun CellPin(
    shape: CellPinShape,
    modifier: Modifier = Modifier,
    label: String? = null,
    onClick: (() -> Unit)? = null,
) {
    val colors = NjMastTheme.colors
    val spoken = spokenLabel(stringResource(shape.descriptionRes), label)
    val hit = NjMastTheme.sizes.iconButton
    val tap = onClick
    val hitArea = if (tap != null) Modifier.sizeIn(minWidth = hit, minHeight = hit) else Modifier
    val click = if (tap != null) Modifier.clickable(role = Role.Button, onClick = tap) else Modifier
    if (shape == CellPinShape.Untrusted) RecordChartMark(SeverityHue.Bad)
    Box(
        modifier = modifier
            .then(hitArea)
            .clearAndSetSemantics {
                contentDescription = spoken
                role = if (tap != null) Role.Button else Role.Image
                if (tap != null) {
                    this.onClick(label = null) {
                        tap()
                        true
                    }
                }
            }
            .then(click),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.size(PIN_SIZE)) { drawPin(shape, colors) }
    }
}

private fun DrawScope.drawPin(shape: CellPinShape, colors: NjColors) {
    val stroke = PIN_STROKE.toPx()
    val c = Offset(size.width / 2, size.height / 2)
    when (shape) {
        CellPinShape.Known -> drawCircle(colors.text2, radius = size.minDimension * DISC_FRACTION, center = c)
        CellPinShape.New -> drawCircle(
            colors.text1,
            radius = size.minDimension * DISC_FRACTION,
            center = c,
            style = Stroke(width = stroke),
        )
        CellPinShape.Untrusted -> drawPath(diamond(c, size.minDimension * DIAMOND_FRACTION), colors.chartMark)
        CellPinShape.Incident -> {
            val side = size.minDimension * SQUARE_FRACTION
            drawRoundRect(
                color = colors.text1,
                topLeft = Offset(c.x - side / 2, c.y - side / 2),
                size = Size(side, side),
                cornerRadius = CornerRadius(side * CORNER_FRACTION),
            )
        }
        CellPinShape.Place -> drawCircle(
            colors.text2,
            radius = size.minDimension * DISC_FRACTION + stroke / 2,
            center = c,
            style = Stroke(width = stroke, pathEffect = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 3.dp.toPx()))),
        )
    }
}

/** A diamond with half-diagonal [radius] around [center]. */
internal fun diamond(center: Offset, radius: Float): Path = Path().apply {
    moveTo(center.x, center.y - radius)
    lineTo(center.x + radius, center.y)
    lineTo(center.x, center.y + radius)
    lineTo(center.x - radius, center.y)
    close()
}

/**
 * A group of [count] cells on the map: a `surface3` disc with the count, and a small diamond badge in
 * the mark hue when [hasUntrusted] says one of the cells is untrusted. A count below 1 draws nothing.
 * With [onClick] the cluster opens its cells.
 */
@Composable
fun ClusterPin(
    count: Int,
    hasUntrusted: Boolean,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
) {
    if (count < 1) return
    val colors = NjMastTheme.colors
    val spoken = spokenLabel(
        pluralStringResource(R.plurals.design_protect_pin_cluster, count, count),
        if (hasUntrusted) stringResource(R.string.design_protect_pin_cluster_untrusted) else null,
    )
    if (hasUntrusted) RecordChartMark(SeverityHue.Bad)
    val click = if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier
    Box(
        modifier = modifier
            .size(CLUSTER_SIZE)
            .clearAndSetSemantics { contentDescription = spoken }
            .then(click),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier.size(CLUSTER_SIZE).background(colors.surface3, NjMastTheme.shapes.pill),
            contentAlignment = Alignment.Center,
        ) {
            Text(text = count.toString(), style = NjMastTheme.type.tag, color = colors.text1)
        }
        if (hasUntrusted) {
            Canvas(modifier = Modifier.size(CLUSTER_BADGE).align(Alignment.TopEnd)) {
                drawPath(diamond(Offset(size.width / 2, size.height / 2), size.minDimension / 2), colors.chartMark)
            }
        }
    }
}

/** Size of a pin mark, for callers that lay out a legend. */
val TowerPinMarkSize: Dp = PIN_SIZE
