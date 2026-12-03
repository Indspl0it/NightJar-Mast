package dev.nightjar.mast.ui.design.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Shapes
import androidx.compose.runtime.Immutable
import androidx.compose.ui.unit.dp

/**
 * The NightJar Mast corner shapes, from the frozen design language.
 *
 * A grouped list has 26 dp outer corners and 6 dp inner corners, with a 2 dp gap
 * ([NjSpacing.groupedListGap]) between items. Use [groupedSingle], [groupedFirst], [groupedMiddle]
 * and [groupedLast] by the position of the item.
 */
@Immutable
class NjShapes internal constructor(
    /** Large container: 28 dp on all corners. */
    val largeContainer: RoundedCornerShape,
    /** Bottom sheet: 28 dp on the top corners, square bottom corners. */
    val sheet: RoundedCornerShape,
    /** Card and header card: 26 dp. */
    val card: RoundedCornerShape,
    /** Grouped list with one item: 26 dp on all corners. */
    val groupedSingle: RoundedCornerShape,
    /** First item of a grouped list: 26 dp top, 6 dp bottom. */
    val groupedFirst: RoundedCornerShape,
    /** Middle item of a grouped list: 6 dp. */
    val groupedMiddle: RoundedCornerShape,
    /** Last item of a grouped list: 6 dp top, 26 dp bottom. */
    val groupedLast: RoundedCornerShape,
    /** Tile: 22 dp. */
    val tile: RoundedCornerShape,
    /** List tile, such as a check tile: 16 dp. */
    val listTile: RoundedCornerShape,
    /** Calendar cell: 16 dp. */
    val calendarCell: RoundedCornerShape,
    /** Map preview box: 22 dp. */
    val mapPreview: RoundedCornerShape,
    /** Code, log and hex box: 18 dp. */
    val codeBox: RoundedCornerShape,
    /** Text field: 14 dp. */
    val field: RoundedCornerShape,
    /** Tag: fully round. */
    val tag: RoundedCornerShape,
    /** Chip: fully round. */
    val chip: RoundedCornerShape,
    /** Network type chip: fully round. */
    val netTypeChip: RoundedCornerShape,
    /** Segment of a connected button group with one segment: 20 dp on all corners. */
    val segmentSingle: RoundedCornerShape,
    /** First segment of a connected button group: 20 dp start, 8 dp end. */
    val segmentFirst: RoundedCornerShape,
    /** Middle segment of a connected button group: 8 dp. */
    val segmentMiddle: RoundedCornerShape,
    /** Last segment of a connected button group: 8 dp start, 20 dp end. */
    val segmentLast: RoundedCornerShape,
    /** Meter segment: 3 dp. */
    val meterSegment: RoundedCornerShape,
    /** Full pill for buttons, switches, the segmented control and the navigation pill. */
    val pill: RoundedCornerShape,
)

private const val GROUP_OUTER = 26
private const val GROUP_INNER = 6
private const val SEGMENT_OUTER = 20
private const val SEGMENT_INNER = 8
private const val FULL_PILL_PERCENT = 50

/** The corner shapes. The light and dark themes share them. */
internal val njShapes: NjShapes = NjShapes(
    largeContainer = RoundedCornerShape(28.dp),
    sheet = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp, bottomEnd = 0.dp, bottomStart = 0.dp),
    card = RoundedCornerShape(26.dp),
    groupedSingle = RoundedCornerShape(GROUP_OUTER.dp),
    groupedFirst = RoundedCornerShape(
        topStart = GROUP_OUTER.dp,
        topEnd = GROUP_OUTER.dp,
        bottomEnd = GROUP_INNER.dp,
        bottomStart = GROUP_INNER.dp,
    ),
    groupedMiddle = RoundedCornerShape(GROUP_INNER.dp),
    groupedLast = RoundedCornerShape(
        topStart = GROUP_INNER.dp,
        topEnd = GROUP_INNER.dp,
        bottomEnd = GROUP_OUTER.dp,
        bottomStart = GROUP_OUTER.dp,
    ),
    tile = RoundedCornerShape(22.dp),
    listTile = RoundedCornerShape(16.dp),
    calendarCell = RoundedCornerShape(16.dp),
    mapPreview = RoundedCornerShape(22.dp),
    codeBox = RoundedCornerShape(18.dp),
    field = RoundedCornerShape(14.dp),
    tag = RoundedCornerShape(percent = FULL_PILL_PERCENT),
    chip = RoundedCornerShape(percent = FULL_PILL_PERCENT),
    netTypeChip = RoundedCornerShape(percent = FULL_PILL_PERCENT),
    segmentSingle = RoundedCornerShape(SEGMENT_OUTER.dp),
    segmentFirst = RoundedCornerShape(
        topStart = SEGMENT_OUTER.dp,
        topEnd = SEGMENT_INNER.dp,
        bottomEnd = SEGMENT_INNER.dp,
        bottomStart = SEGMENT_OUTER.dp,
    ),
    segmentMiddle = RoundedCornerShape(SEGMENT_INNER.dp),
    segmentLast = RoundedCornerShape(
        topStart = SEGMENT_INNER.dp,
        topEnd = SEGMENT_OUTER.dp,
        bottomEnd = SEGMENT_OUTER.dp,
        bottomStart = SEGMENT_INNER.dp,
    ),
    meterSegment = RoundedCornerShape(3.dp),
    pill = RoundedCornerShape(percent = FULL_PILL_PERCENT),
)

/**
 * Maps the shapes onto Material 3 [Shapes], so M3 primitives use the design language corners.
 *
 * The tag, chip and network chip shapes are fully round, so they do not map to an M3 size role: an M3
 * container that uses a small or medium role would turn into a pill. The roles climb the kit radii
 * from the field (14 dp) up to the large container (28 dp), and no role is larger than 28 dp.
 */
internal fun NjShapes.toM3Shapes(): Shapes = Shapes(
    extraSmall = field,
    small = listTile,
    medium = codeBox,
    large = tile,
    largeIncreased = card,
    extraLarge = largeContainer,
    extraLargeIncreased = largeContainer,
    extraExtraLarge = largeContainer,
)
