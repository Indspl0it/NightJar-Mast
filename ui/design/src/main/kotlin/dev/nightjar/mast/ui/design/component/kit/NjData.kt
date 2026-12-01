package dev.nightjar.mast.ui.design.component.kit

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.R
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/** Direction of a week-on-week change. The arrow is always neutral, never a severity hue. */
enum class NjDeltaDirection { Up, Down, Same }

/**
 * Change against last week. [amount] is the formatted size of the change without a sign, for
 * example "3" or "12 %". It is not shown when [direction] is [NjDeltaDirection.Same].
 */
@Immutable
data class NjDelta(val direction: NjDeltaDirection, val amount: String)

/** Material Symbols name of the neutral glyph for [direction]. */
internal fun deltaIcon(direction: NjDeltaDirection): String = when (direction) {
    NjDeltaDirection.Up -> "arrow_upward"
    NjDeltaDirection.Down -> "arrow_downward"
    NjDeltaDirection.Same -> "remove"
}

/** True when [delta] has something to say: no change, or a change with a non-blank amount. */
internal fun isShowable(delta: NjDelta): Boolean =
    delta.direction == NjDeltaDirection.Same || delta.amount.isNotBlank()

/** One label and value pair of [NjMonoGrid]. */
@Immutable
data class NjMonoEntry(val label: String, val value: String)

private const val MONO_LABEL_WEIGHT = 0.4f
private const val MONO_VALUE_WEIGHT = 0.6f

/**
 * Kit label and value grid: labels in `rowSub` and `text2`, values in `mono` and `text1`.
 * At large font scales each value moves under its label. TalkBack reads each pair as one item.
 * An empty list draws nothing. A blank value shows a dash, so the label never stands alone.
 */
@Composable
fun NjMonoGrid(
    entries: List<NjMonoEntry>,
    modifier: Modifier = Modifier,
) {
    if (entries.isEmpty()) return
    val colors = NjMastTheme.colors
    val type = NjMastTheme.type
    val stacked = isLargeFont(LocalDensity.current.fontScale)
    val noValue = stringResource(R.string.design_kit_no_value)
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.s),
    ) {
        entries.forEach { entry ->
            val value = entry.value.ifBlank { noValue }
            val pair = Modifier
                .fillMaxWidth()
                .semantics(mergeDescendants = true) {}
            if (stacked) {
                Column(modifier = pair, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(text = entry.label, style = type.rowSub, color = colors.text2)
                    Text(text = value, style = type.mono, color = colors.text1)
                }
            } else {
                Row(
                    modifier = pair,
                    horizontalArrangement = Arrangement.spacedBy(NjMastTheme.spacing.m),
                ) {
                    Text(
                        text = entry.label,
                        style = type.rowSub,
                        color = colors.text2,
                        modifier = Modifier.weight(MONO_LABEL_WEIGHT),
                    )
                    Text(
                        text = value,
                        style = type.mono,
                        color = colors.text1,
                        modifier = Modifier.weight(MONO_VALUE_WEIGHT),
                    )
                }
            }
        }
    }
}
