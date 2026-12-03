package dev.nightjar.mast.ui.design.component.protect

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.nightjar.mast.ui.design.R
import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import dev.nightjar.mast.ui.design.chart.core.networkRampColor
import dev.nightjar.mast.ui.design.component.kit.netTypeLabelRes
import dev.nightjar.mast.ui.design.icon.NjSymbol
import dev.nightjar.mast.ui.design.theme.NjMastTheme

/** Whether a network type may be used on a SIM. */
enum class RadioAllowance {
    /** The type is allowed: a filled cell in its network colour. */
    Allowed,

    /** The type is blocked: an empty cell, struck through. */
    Blocked,

    /** The phone does not report it: drawn as a dash. Never read as allowed. */
    Unknown,
}

/**
 * One SIM row of the [AllowedRadioMatrix].
 *
 * @property label the SIM name, for example "SIM 1".
 * @property allowance what is allowed for each network type. A type missing from the map is [RadioAllowance.Unknown].
 * @property connected the network type in use now, marked with a dot, or null.
 * @property locked true when encryption is required on this SIM: the Encryption column shows a lock.
 * @property wifiCalling true or false when the phone reports Wi-Fi calling for this SIM, null when it does not.
 * @property wifiCallingText a word that replaces On and Off in the Wi-Fi calling column, for example
 *   "Familiar" when a rule allows it only on familiar networks. Blank counts as null.
 * @property encryptionText a word after the lock in the Encryption column, for example "Required" in a
 *   preview. Blank counts as null.
 * @property modemLogsEncrypted true when the encryption state of this SIM is out of sight because the
 *   modem logs of the phone are encrypted. With no lock and no word, the Encryption column shows the
 *   hidden-logs icon, and the legend names it. A neutral fact, never a fault.
 * @property changedTypes network types whose allowance this row changes ([MatrixMode.Changes] only).
 * @property wifiCallingChanged true when this row changes Wi-Fi calling ([MatrixMode.Changes] only).
 */
@Immutable
data class RadioMatrixRow(
    val label: String,
    val allowance: Map<ChartNetworkType, RadioAllowance>,
    val connected: ChartNetworkType? = null,
    val locked: Boolean = false,
    val wifiCalling: Boolean? = null,
    val wifiCallingText: String? = null,
    val encryptionText: String? = null,
    val changedTypes: Set<ChartNetworkType> = emptySet(),
    val wifiCallingChanged: Boolean = false,
    val modemLogsEncrypted: Boolean = false,
)

/** The two looks of the matrix in the mockups. */
sealed interface MatrixMode {
    /**
     * Allowed now (protect screen, shield and restore sheets): a filled `surface1` card, 22 dp cells
     * that share the width, a dot on the connected type, and the Allowed, Blocked, Connected legend.
     */
    data object Status : MatrixMode

    /**
     * A preview of what a change does (lockdown sheet): no card, 40 dp rows split by hairlines, small
     * 26 x 16 dp cells, a `primary` bar under each changed cell, and a legend with [changeLabel] (for
     * example "Changes from Prevent") when a row changes something.
     */
    data class Changes(val changeLabel: String) : MatrixMode
}

/** The columns of the matrix, from the newest network type to the oldest. */
internal val MATRIX_TYPES: List<ChartNetworkType> = listOf(
    ChartNetworkType.FiveG,
    ChartNetworkType.FourG,
    ChartNetworkType.ThreeG,
    ChartNetworkType.TwoG,
)

/* Kit `.mx` geometry. Status: 36 dp label, 56 dp and 60 dp end columns, 6 dp column gap, 10 dp row gap,
 * 22 dp cells with 6 dp corners. Changes: 46 dp label, 34 dp type columns, 40 dp rows, 26 x 16 dp cells
 * with 2 dp corners, a 14 x 2 dp change bar 4 dp above the row bottom. */
private val STATUS_LABEL = 36.dp
private val STATUS_ENC = 56.dp
private val STATUS_WIFI = 60.dp
private val STATUS_GAP = 6.dp
private val STATUS_ROW_GAP = 10.dp
private val STATUS_CELL_HEIGHT = 22.dp
private val STATUS_CELL_SHAPE = RoundedCornerShape(6.dp)
private val CARD_PADDING_TOP = 14.dp
private val CARD_PADDING_BOTTOM = 12.dp
private val CHANGE_LABEL = 46.dp
private val CHANGE_TYPE = 34.dp
private val CHANGE_ROW = 40.dp
private val CHANGE_CELL_W = 26.dp
private val CHANGE_CELL_H = 16.dp
private val CHANGE_CELL_SHAPE = RoundedCornerShape(2.dp)
private val CHANGE_BAR_W = 14.dp
private val CHANGE_BAR_H = 2.dp
private val CHANGE_BAR_BOTTOM = 4.dp
private val CONNECTED_DOT = 6.dp
private val LEGEND_GAP = 14.dp
private val HEADER_SIZE = 10.sp
private val CELL_TEXT_SIZE = 11.sp
private val LABEL_SIZE = 12.sp
private val CHANGE_LABEL_SIZE = 13.sp

/**
 * The allowed-radio matrix (kit `.mx`): a header row (5G, 4G, 3G, 2G, Encryption, Wi-Fi calling) and one
 * row per SIM. An allowed type is a cell filled with its network colour. A blocked type is an empty cell
 * struck through. An unknown type is a dash. It is a preview and a status: it has no controls. No row
 * draws nothing. The colours are the network ramp and neutral tokens only: the matrix adds no severity
 * mark to the screen.
 */
@Composable
fun AllowedRadioMatrix(
    rows: List<RadioMatrixRow>,
    modifier: Modifier = Modifier,
    mode: MatrixMode = MatrixMode.Status,
) {
    if (rows.isEmpty()) return
    when (mode) {
        MatrixMode.Status -> StatusMatrix(rows, modifier)
        is MatrixMode.Changes -> ChangesMatrix(rows, mode.changeLabel, modifier)
    }
}

@Composable
private fun StatusMatrix(rows: List<RadioMatrixRow>, modifier: Modifier) {
    val colors = NjMastTheme.colors
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(NjMastTheme.shapes.card)
            .background(colors.surface1)
            .padding(start = CARD_PADDING_TOP, end = CARD_PADDING_TOP, top = CARD_PADDING_TOP, bottom = CARD_PADDING_BOTTOM),
        verticalArrangement = Arrangement.spacedBy(STATUS_ROW_GAP),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(STATUS_GAP), verticalAlignment = Alignment.Bottom) {
            Box(Modifier.width(STATUS_LABEL))
            MATRIX_TYPES.forEach { HeaderText(stringResource(netTypeLabelRes(it)), Modifier.weight(1f), mono = true) }
            HeaderText(stringResource(R.string.design_protect_matrix_encryption), Modifier.width(STATUS_ENC))
            HeaderText(stringResource(R.string.design_protect_matrix_wifi_calling), Modifier.width(STATUS_WIFI))
        }
        rows.forEach { row ->
            Row(
                modifier = Modifier.semantics(mergeDescendants = true) {},
                horizontalArrangement = Arrangement.spacedBy(STATUS_GAP),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = row.label,
                    style = NjMastTheme.type.sub.copy(fontSize = LABEL_SIZE, fontWeight = FontWeight.SemiBold),
                    color = colors.text1,
                    maxLines = 1,
                    modifier = Modifier.width(STATUS_LABEL),
                )
                MATRIX_TYPES.forEach { type ->
                    StatusCell(type, row.allowance[type] ?: RadioAllowance.Unknown, row.connected == type, Modifier.weight(1f))
                }
                EncryptionCell(row, Modifier.width(STATUS_ENC))
                WifiCell(row, Modifier.width(STATUS_WIFI))
            }
        }
        StatusLegend(logsEncrypted = rows.any { !it.locked && it.encryptionText.isNullOrBlank() && it.modemLogsEncrypted })
    }
}

@Composable
private fun ChangesMatrix(rows: List<RadioMatrixRow>, changeLabel: String, modifier: Modifier) {
    val colors = NjMastTheme.colors
    Column(modifier = modifier.fillMaxWidth()) {
        Row(modifier = Modifier.padding(bottom = 6.dp), verticalAlignment = Alignment.Bottom) {
            HeaderText(stringResource(R.string.design_protect_matrix_sim), Modifier.width(CHANGE_LABEL), start = true)
            MATRIX_TYPES.forEach { HeaderText(stringResource(netTypeLabelRes(it)), Modifier.width(CHANGE_TYPE), mono = true) }
            HeaderText(stringResource(R.string.design_protect_matrix_encryption), Modifier.weight(1f))
            HeaderText(stringResource(R.string.design_protect_matrix_wifi_calling), Modifier.weight(1f))
        }
        rows.forEach { row ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(CHANGE_ROW)
                    .drawBehind { drawLine(colors.line, Offset.Zero, Offset(size.width, 0f), strokeWidth = 1.dp.toPx()) }
                    .semantics(mergeDescendants = true) {},
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = row.label,
                    style = NjMastTheme.type.sub.copy(fontSize = CHANGE_LABEL_SIZE, fontWeight = FontWeight.SemiBold),
                    color = colors.text1,
                    maxLines = 1,
                    modifier = Modifier.width(CHANGE_LABEL),
                )
                MATRIX_TYPES.forEach { type ->
                    ChangeCell(
                        type = type,
                        allowance = row.allowance[type] ?: RadioAllowance.Unknown,
                        connected = row.connected == type,
                        changed = type in row.changedTypes,
                        modifier = Modifier.width(CHANGE_TYPE),
                    )
                }
                EncryptionCell(row, Modifier.weight(1f))
                WifiCell(row, Modifier.weight(1f).changeBar(row.wifiCallingChanged, colors.primary))
            }
        }
        if (changeLabel.isNotBlank() && rows.any { it.changedTypes.isNotEmpty() || it.wifiCallingChanged }) {
            Row(
                modifier = Modifier.padding(top = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(LEGEND_GAP),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(CHANGE_BAR_W, CHANGE_BAR_H).background(colors.primary, NjMastTheme.shapes.pill))
                    LegendText(changeLabel)
                }
                LegendText(stringResource(R.string.design_protect_matrix_struck))
            }
        }
    }
}

@Composable
private fun HeaderText(text: String, modifier: Modifier, mono: Boolean = false, start: Boolean = false) {
    val base = if (mono) NjMastTheme.type.mono else NjMastTheme.type.sub
    Text(
        text = text,
        style = base.copy(
            fontSize = HEADER_SIZE,
            lineHeight = 12.sp,
            fontWeight = if (mono) FontWeight.Medium else FontWeight.SemiBold,
        ),
        color = NjMastTheme.colors.text3,
        textAlign = if (start) TextAlign.Start else TextAlign.Center,
        modifier = modifier,
    )
}

@Composable
private fun LegendText(text: String) {
    Text(text = text, style = NjMastTheme.type.sub.copy(fontSize = CELL_TEXT_SIZE), color = NjMastTheme.colors.text3)
}

@Composable
private fun StatusCell(type: ChartNetworkType, allowance: RadioAllowance, connected: Boolean, modifier: Modifier) {
    val colors = NjMastTheme.colors
    val hue = colors.networkRampColor(type)
    val struck = colors.networkRampColor(ChartNetworkType.TwoG)
    Box(
        modifier = modifier
            .height(STATUS_CELL_HEIGHT)
            .then(
                when (allowance) {
                    RadioAllowance.Allowed -> Modifier.background(hue, STATUS_CELL_SHAPE)
                    RadioAllowance.Blocked -> Modifier.drawBehind { drawStruckCell(struck, 6.dp, 1.dp, dashed = false, slash = struck) }
                    RadioAllowance.Unknown -> Modifier
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        CellContent(allowance, connected)
    }
}

@Composable
private fun ChangeCell(
    type: ChartNetworkType,
    allowance: RadioAllowance,
    connected: Boolean,
    changed: Boolean,
    modifier: Modifier,
) {
    val colors = NjMastTheme.colors
    val hue = colors.networkRampColor(type)
    Box(
        modifier = modifier.height(CHANGE_ROW).changeBar(changed, colors.primary),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(CHANGE_CELL_W, CHANGE_CELL_H)
                .then(
                    when (allowance) {
                        RadioAllowance.Allowed -> Modifier.background(hue, CHANGE_CELL_SHAPE)
                        RadioAllowance.Blocked ->
                            Modifier.drawBehind { drawStruckCell(colors.text4, 2.dp, 1.5.dp, dashed = true, slash = colors.text3) }
                        RadioAllowance.Unknown -> Modifier
                    },
                ),
            contentAlignment = Alignment.Center,
        ) {
            CellContent(allowance, connected)
        }
    }
}

@Composable
private fun CellContent(allowance: RadioAllowance, connected: Boolean) {
    val colors = NjMastTheme.colors
    when {
        allowance == RadioAllowance.Unknown -> Text(
            text = stringResource(R.string.design_kit_no_value),
            style = NjMastTheme.type.sub.copy(fontSize = CELL_TEXT_SIZE),
            color = colors.text3,
        )
        connected && allowance == RadioAllowance.Allowed ->
            Box(Modifier.size(CONNECTED_DOT).background(colors.bg, NjMastTheme.shapes.pill))
    }
}

@Composable
private fun EncryptionCell(row: RadioMatrixRow, modifier: Modifier) {
    val colors = NjMastTheme.colors
    val word = row.encryptionText?.takeIf { it.isNotBlank() }
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (row.locked) NjSymbol("lock", null, color = colors.text2, size = if (word != null) 15.dp else 17.dp)
        if (word != null) CellWord(word)
        if (!row.locked && word == null) {
            if (row.modemLogsEncrypted) {
                NjSymbol(LOGS_ENCRYPTED_ICON, null, color = colors.text3, size = 17.dp)
            } else {
                CellWord(stringResource(R.string.design_kit_no_value), colors.text3)
            }
        }
    }
}

@Composable
private fun WifiCell(row: RadioMatrixRow, modifier: Modifier) {
    val word = row.wifiCallingText?.takeIf { it.isNotBlank() } ?: when (row.wifiCalling) {
        true -> stringResource(R.string.design_protect_shield_value_on)
        false -> stringResource(R.string.design_protect_shield_value_off)
        null -> null
    }
    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        if (word != null) {
            CellWord(word)
        } else {
            CellWord(stringResource(R.string.design_kit_no_value), NjMastTheme.colors.text3)
        }
    }
}

@Composable
private fun CellWord(text: String, color: Color = NjMastTheme.colors.text2) {
    Text(text = text, style = NjMastTheme.type.sub.copy(fontSize = CELL_TEXT_SIZE), color = color, maxLines = 1, textAlign = TextAlign.Center)
}

@Composable
private fun StatusLegend(logsEncrypted: Boolean) {
    val colors = NjMastTheme.colors
    val struck = colors.networkRampColor(ChartNetworkType.TwoG)
    Row(
        modifier = Modifier.padding(top = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(LEGEND_GAP),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        LegendEntry(stringResource(R.string.design_protect_matrix_allowed)) {
            Box(Modifier.size(12.dp, 9.dp).background(colors.text2, RoundedCornerShape(3.dp)))
        }
        LegendEntry(stringResource(R.string.design_protect_matrix_blocked)) {
            Box(Modifier.size(12.dp, 9.dp).drawBehind { drawStruckCell(struck, 3.dp, 1.dp, dashed = false, slash = struck) })
        }
        LegendEntry(stringResource(R.string.design_protect_matrix_connected)) {
            Box(Modifier.size(12.dp, 9.dp).background(colors.text2, RoundedCornerShape(3.dp)), contentAlignment = Alignment.Center) {
                Box(Modifier.size(4.dp).background(colors.bg, NjMastTheme.shapes.pill))
            }
        }
    }
    // On its own line: the words are longer than the other entries.
    if (logsEncrypted) {
        LegendEntry(stringResource(R.string.design_protect_matrix_logs_encrypted)) {
            NjSymbol(LOGS_ENCRYPTED_ICON, null, color = colors.text3, size = 12.dp)
        }
    }
}

/** The icon of an encryption state that encrypted modem logs hide. */
private const val LOGS_ENCRYPTED_ICON = "visibility_off"

@Composable
private fun LegendEntry(text: String, swatch: @Composable () -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
        swatch()
        LegendText(text)
    }
}

/** A `primary` bar centred 4 dp above the bottom: this cell changes. */
private fun Modifier.changeBar(changed: Boolean, color: Color): Modifier = if (!changed) {
    this
} else {
    drawBehind {
        val w = CHANGE_BAR_W.toPx()
        val h = CHANGE_BAR_H.toPx()
        drawRoundRect(
            color = color,
            topLeft = Offset((size.width - w) / 2f, size.height - CHANGE_BAR_BOTTOM.toPx() - h),
            size = Size(w, h),
            cornerRadius = CornerRadius(h / 2f),
        )
    }
}

/** A blocked cell: an outline (solid or dashed) and one diagonal from bottom-start to top-end. */
private fun DrawScope.drawStruckCell(edge: Color, corner: Dp, stroke: Dp, dashed: Boolean, slash: Color) {
    val px = stroke.toPx()
    val dash = if (dashed) PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 2.dp.toPx())) else null
    drawRoundRect(
        color = edge,
        topLeft = Offset(px / 2f, px / 2f),
        size = Size(size.width - px, size.height - px),
        cornerRadius = CornerRadius(corner.toPx()),
        style = Stroke(width = px, pathEffect = dash),
    )
    drawLine(slash, Offset(0f, size.height), Offset(size.width, 0f), strokeWidth = px * 1.2f)
}
