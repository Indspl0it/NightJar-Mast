package dev.nightjar.mast.ui.design.theme

import androidx.compose.runtime.Immutable
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp

/**
 * The NightJar Mast component sizes, from the frozen design language.
 *
 * Every touch target is 48 dp or larger. A chip draws 32 dp high but takes touches in 48 dp.
 */
@Immutable
class NjSizes internal constructor(
    /** Top app bar height: 56 dp. */
    val topBar: Dp,
    /** Navigation bar height: 80 dp. */
    val navBar: Dp,
    /** Navigation pill behind the active icon: 60 x 32 dp. */
    val navPill: DpSize,
    /** Minimum list row height: 64 dp. */
    val listRowMin: Dp,
    /** Lead icon container of a list row: 40 dp. */
    val leadIcon: Dp,
    /** Icon button touch target: 48 dp. */
    val iconButton: Dp,
    /** Segmented control height: 40 dp. */
    val segmented: Dp,
    /** Chip visual height: 32 dp. */
    val chip: Dp,
    /** Chip touch target height: 48 dp. */
    val chipHit: Dp,
    /** Button height: 48 dp. */
    val button: Dp,
    /** Switch track: 52 x 32 dp. */
    val switchTrack: DpSize,
    /** Switch thumb when off: 16 dp. */
    val switchThumbOff: Dp,
    /** Switch thumb when on: 24 dp. */
    val switchThumbOn: Dp,
    /** One meter segment: 14 x 6 dp. */
    val meterSegment: DpSize,
    /** Sheet drag handle: 36 x 4 dp. */
    val sheetHandle: DpSize,
    /** Allowed verdict glyph sizes, smallest first: 14, 16, 18, 22, 24, 28, 32, 40 and 64 dp. */
    val verdictGlyphSizes: List<Dp>,
    /** Verdict hero: 128 dp. */
    val hero: Dp,
    /** Tonal circle badge of the header card: 48 dp. */
    val heroBadge: Dp,
    /** Filled icon inside the header badge: 26 dp. */
    val heroBadgeIcon: Dp,
    /** Width of the big value column of a SIM row: 92 dp. */
    val simValueColumn: Dp,
    /** Minimum height of a check tile: 48 dp. */
    val checkTileMin: Dp,
)

/** The component sizes. The light and dark themes share them. */
internal val njSizes: NjSizes = NjSizes(
    topBar = 56.dp,
    navBar = 80.dp,
    navPill = DpSize(60.dp, 32.dp),
    listRowMin = 64.dp,
    leadIcon = 40.dp,
    iconButton = 48.dp,
    segmented = 40.dp,
    chip = 32.dp,
    chipHit = 48.dp,
    button = 48.dp,
    switchTrack = DpSize(52.dp, 32.dp),
    switchThumbOff = 16.dp,
    switchThumbOn = 24.dp,
    meterSegment = DpSize(14.dp, 6.dp),
    sheetHandle = DpSize(36.dp, 4.dp),
    verdictGlyphSizes = listOf(14.dp, 16.dp, 18.dp, 22.dp, 24.dp, 28.dp, 32.dp, 40.dp, 64.dp),
    hero = 128.dp,
    heroBadge = 48.dp,
    heroBadgeIcon = 26.dp,
    simValueColumn = 92.dp,
    checkTileMin = 48.dp,
)
