package dev.nightjar.mast.ui.design.component.map

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.unit.dp
import dev.nightjar.mast.ui.design.theme.NjMastTheme
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-xxhdpi")
class MapSheetDragTest {

    @get:Rule
    val compose = createComposeRule()

    @Test
    fun dragOnSheetBodyRaisesSheetAndDoesNotPanMap() {
        var mapDrags = 0
        var height by mutableStateOf(MapSheetHeight.Peek)
        compose.setContent {
            NjMastTheme(dark = true) {
                MapSheetScaffold(
                    height = height,
                    onHeightChange = { height = it },
                    map = {
                        Box(
                            Modifier
                                .fillMaxSize()
                                .pointerInput(Unit) { detectDragGestures { _, _ -> mapDrags++ } },
                        )
                    },
                    sheet = {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .height(60.dp)
                                .background(NjMastTheme.colors.surface1)
                                .testTag("sheetBody"),
                        )
                    },
                )
            }
        }
        // Start on the sheet body and drag up well past the snap distance (touch slop is not counted).
        compose.onNodeWithTag("sheetBody").performTouchInput {
            swipe(Offset(centerX, bottom - 1f), Offset(centerX, bottom - 1f - 200.dp.toPx()), durationMillis = 300)
        }
        compose.waitForIdle()
        assertEquals(0, mapDrags, "the map must not pan from a drag that starts on the sheet")
        assertTrue(height != MapSheetHeight.Peek, "the sheet must rise: $height")
    }

    @Test
    fun snapStepsFollowDragDirection() {
        // Negative is up.
        assertEquals(MapSheetHeight.Half, snapAfterDrag(MapSheetHeight.Peek, -60f))
        assertEquals(MapSheetHeight.Peek, snapAfterDrag(MapSheetHeight.Half, 60f))
        assertEquals(MapSheetHeight.Peek, snapAfterDrag(MapSheetHeight.Peek, -10f))
        assertEquals(MapSheetHeight.Full, snapAfterDrag(MapSheetHeight.Peek, -100f))
    }
}
