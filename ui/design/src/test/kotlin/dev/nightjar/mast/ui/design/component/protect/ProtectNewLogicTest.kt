package dev.nightjar.mast.ui.design.component.protect

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.ui.design.component.map.MAP_SHEET_PEEK
import dev.nightjar.mast.ui.design.component.map.MapSheetHeight
import dev.nightjar.mast.ui.design.component.map.mapSheetDp
import dev.nightjar.mast.ui.design.component.map.snapAfterDrag
import dev.nightjar.mast.ui.design.component.verdict.legacyLevels
import org.junit.Test

class ProtectNewLogicTest {

    @Test
    fun matrixShowsFiveGFirstAndTwoGLast() {
        assertThat(MATRIX_TYPES.map { it.name }).containsExactly("FiveG", "FourG", "ThreeG", "TwoG").inOrder()
    }

    @Test
    fun aShortDragKeepsTheSheetHeight() {
        assertThat(snapAfterDrag(MapSheetHeight.Half, -10f)).isEqualTo(MapSheetHeight.Half)
        assertThat(snapAfterDrag(MapSheetHeight.Half, 10f)).isEqualTo(MapSheetHeight.Half)
    }

    @Test
    fun aLongDragUpMovesOneStepAndTwiceTheDistanceMovesTwo() {
        assertThat(snapAfterDrag(MapSheetHeight.Peek, -60f)).isEqualTo(MapSheetHeight.Half)
        assertThat(snapAfterDrag(MapSheetHeight.Peek, -120f)).isEqualTo(MapSheetHeight.Full)
        assertThat(snapAfterDrag(MapSheetHeight.Full, -500f)).isEqualTo(MapSheetHeight.Full)
    }

    @Test
    fun aLongDragDownNeverGoesBelowPeek() {
        assertThat(snapAfterDrag(MapSheetHeight.Full, 60f)).isEqualTo(MapSheetHeight.Half)
        assertThat(snapAfterDrag(MapSheetHeight.Half, 500f)).isEqualTo(MapSheetHeight.Peek)
    }

    @Test
    fun sheetHeightsStayInsideTheAvailableSpace() {
        assertThat(mapSheetDp(MapSheetHeight.Peek, 800f)).isEqualTo(MAP_SHEET_PEEK.value)
        assertThat(mapSheetDp(MapSheetHeight.Half, 800f)).isEqualTo(400f)
        assertThat(mapSheetDp(MapSheetHeight.Full, 800f)).isEqualTo(800f)
        assertThat(mapSheetDp(MapSheetHeight.Peek, 60f)).isEqualTo(60f)
    }

    @Test
    fun oldSparklineValuesBecomeBarsOnTheFixedScale() {
        assertThat(legacyLevels(listOf(-90f, -100f))).containsExactly(-90, -100).inOrder()
        val scaled = legacyLevels(listOf(3f, 4f))
        assertThat(scaled.first()).isEqualTo(-140)
        assertThat(scaled.last()).isEqualTo(-44)
        assertThat(legacyLevels(listOf(Float.NaN))).isEmpty()
    }
}
