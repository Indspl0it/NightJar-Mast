package dev.nightjar.mast.ui.design.icon

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/** What TalkBack reads for the logo. This is the brand name, so it is not translated. */
const val NJ_LOGO_DESCRIPTION: String = "NightJar"

// Logo view box in the design kit: origin x, origin y, width, height.
private const val VIEW_X = 14f
private const val VIEW_Y = 20f
private const val VIEW_W = 80f
private const val VIEW_H = 66f

private const val LOGO_SCALE = 0.785f
private const val BIRD_SCALE = 0.44f
private const val ARC_STROKE = 4f

/** Height of the logo for a given [width]. The logo keeps the design shape of 80 by 66. */
fun njLogoHeight(width: Dp): Dp = safeIconSize(width, default = 28.dp) * (VIEW_H / VIEW_W)

/** Path data of the three radio arcs, the bird, its head and its eye, in design kit units. */
internal object NjLogoGeometry {
    /** Radio arcs, widest first. */
    val arcs: List<String> = listOf(
        "M24 82A30 30 0 0 1 84 82",
        "M34 82A20 20 0 0 1 74 82",
        "M44 82A10 10 0 0 1 64 82",
    )

    /** Opacity of each arc, in the same order as [arcs]. */
    val arcAlphas: List<Float> = listOf(0.35f, 0.65f, 1f)

    /** Wings and tail of the bird. */
    const val BIRD: String =
        "M105 70C97 64 82 58 34 54C68 66 82 71 94 76L88 94L105 85L122 94L116 76C128 71 142 66 176 54" +
            "C128 58 113 64 105 70Z"

    /** Head of the bird. */
    const val HEAD: String = "M99 68a6 6 0 1 0 12 0a6 6 0 1 0-12 0Z"

    /** Eye of the bird. */
    const val EYE: String = "M104.8 67a2.2 2.2 0 1 0 4.4 0a2.2 2.2 0 1 0 -4.4 0Z"
}

/**
 * The NightJar bird over three radio arcs, drawn from the design kit geometry.
 *
 * Arcs use the teal of the launcher icon (`net3G`), the bird uses `text1` and the eye uses the amber of
 * the kit. The logo is a brand mark, so it is the one place where this module paints teal outside the
 * network ramp and amber outside a verdict.
 *
 * @param size width of the logo. A negative or unset size is corrected. The logo is not mirrored in a
 * right-to-left layout, because it is a brand mark. The height is [njLogoHeight] of it.
 */
@Composable
fun NjLogo(modifier: Modifier = Modifier, size: Dp = 28.dp) {
    val colors = NjMastTheme.colors
    val arcPaths = remember { NjLogoGeometry.arcs.map { PathParser().parsePathString(it).toPath() } }
    val bird = remember { PathParser().parsePathString(NjLogoGeometry.BIRD).toPath() }
    val head = remember { PathParser().parsePathString(NjLogoGeometry.HEAD).toPath() }
    val eye = remember { PathParser().parsePathString(NjLogoGeometry.EYE).toPath() }
    Canvas(
        modifier = modifier
            .size(width = safeIconSize(size, default = 28.dp), height = njLogoHeight(size))
            .semantics { contentDescription = NJ_LOGO_DESCRIPTION },
    ) {
        val unit = this.size.width / VIEW_W
        scale(scaleX = unit, scaleY = unit, pivot = Offset.Zero) {
            translate(left = -VIEW_X, top = -VIEW_Y) {
                translate(left = 0f, top = -2f) {
                    scale(scale = LOGO_SCALE, pivot = Offset(54f, 54f)) {
                        arcPaths.forEachIndexed { index, path ->
                            drawPath(
                                path = path,
                                color = colors.net3G.copy(alpha = NjLogoGeometry.arcAlphas[index]),
                                style = Stroke(width = ARC_STROKE, cap = StrokeCap.Round),
                            )
                        }
                        translate(left = 8f, top = 6f) {
                            scale(scale = BIRD_SCALE, pivot = Offset.Zero) {
                                drawPath(path = bird, color = colors.text1)
                                drawPath(path = head, color = colors.text1)
                                drawPath(path = eye, color = colors.verdictWarn)
                            }
                        }
                    }
                }
            }
        }
    }
}
