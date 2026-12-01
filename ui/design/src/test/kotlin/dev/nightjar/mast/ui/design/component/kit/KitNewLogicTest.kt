package dev.nightjar.mast.ui.design.component.kit

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.ui.design.budget.SeverityHue
import dev.nightjar.mast.ui.design.theme.BADGE_TINT_ALPHA
import dev.nightjar.mast.ui.design.theme.njColorsFor
import dev.nightjar.mast.ui.design.theme.njShapes
import org.junit.Test

class KitNewLogicTest {

    @Test
    fun tilesAreOrderedFlaggedThenClearThenDimmedKeepingGroupOrder() {
        val tiles = listOf(
            NjTile("a", "lock", NjTileState.Dimmed),
            NjTile("b", "lock", NjTileState.Clear),
            NjTile("c", "lock", NjTileState.Flagged),
            NjTile("d", "lock", NjTileState.Clear),
            NjTile("e", "lock", NjTileState.Flagged),
            NjTile("f", "lock", NjTileState.Dimmed),
        )
        assertThat(orderedTiles(tiles).map { it.name }).containsExactly("c", "e", "b", "d", "a", "f").inOrder()
    }

    @Test
    fun onlyMidAndHiBadgesAreSeverityMarks() {
        assertThat(NjBadgeTone.Mid.severityHue()).isEqualTo(SeverityHue.Warn)
        assertThat(NjBadgeTone.Hi.severityHue()).isEqualTo(SeverityHue.Bad)
        assertThat(NjBadgeTone.Ok.severityHue()).isNull()
        assertThat(NjBadgeTone.Neutral.severityHue()).isNull()
    }

    @Test
    fun badgeIsATintOfItsHueWithTheHueAsIconColour() {
        listOf(true, false).forEach { dark ->
            val colors = njColorsFor(dark)
            val ok = colors.badgeColors(NjBadgeTone.Ok)
            assertThat(ok.icon).isEqualTo(colors.verdictOk)
            assertThat(ok.fill).isEqualTo(colors.verdictOk.copy(alpha = BADGE_TINT_ALPHA))
            assertThat(colors.badgeColors(NjBadgeTone.Neutral)).isEqualTo(NjBadgeColors(colors.surface3, colors.text2))
        }
    }

    @Test
    fun selectedSegmentIsFullyRoundAndOthersKeepSmallInnerCorners() {
        assertThat(segmentShape(1, 3, selected = true, shapes = njShapes)).isEqualTo(njShapes.segmentSingle)
        assertThat(segmentShape(0, 3, selected = false, shapes = njShapes)).isEqualTo(njShapes.segmentFirst)
        assertThat(segmentShape(1, 3, selected = false, shapes = njShapes)).isEqualTo(njShapes.segmentMiddle)
        assertThat(segmentShape(2, 3, selected = false, shapes = njShapes)).isEqualTo(njShapes.segmentLast)
        assertThat(segmentShape(0, 1, selected = false, shapes = njShapes)).isEqualTo(njShapes.segmentSingle)
    }
}
