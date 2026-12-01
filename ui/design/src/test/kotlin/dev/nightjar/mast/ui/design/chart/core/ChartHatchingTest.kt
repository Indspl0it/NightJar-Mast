package dev.nightjar.mast.ui.design.chart.core

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import com.google.common.collect.Range
import com.google.common.truth.Truth.assertThat
import org.junit.Assert.assertThrows
import org.junit.Test

/** Unknown spans draw as diagonal hatch lines that stay inside their span. */
class ChartHatchingTest {

    @Test
    fun hatchLinesStayInsideTheRect() {
        val rect = Rect(left = 10f, top = 4f, right = 50f, bottom = 16f)
        val segments = hatchSegments(rect, spacing = 4f)
        assertThat(segments).isNotEmpty()
        for (segment in segments) {
            for (point in listOf(segment.start, segment.end)) {
                assertThat(point.x).isIn(Range.closed(rect.left, rect.right))
                assertThat(point.y).isIn(Range.closed(rect.top, rect.bottom))
            }
        }
    }

    @Test
    fun hatchLinesRunAtFortyFiveDegreesFromLowerLeftToUpperRight() {
        val segments = hatchSegments(Rect(0f, 0f, 40f, 10f), spacing = 4f)
        for (segment in segments) {
            val dx = segment.end.x - segment.start.x
            val dy = segment.end.y - segment.start.y
            assertThat(dx).isGreaterThan(0f)
            assertThat(dy).isWithin(TOLERANCE).of(-dx)
        }
    }

    @Test
    fun hatchLinesAreEvenlySpacedAndCoverTheWholeSpan() {
        val rect = Rect(0f, 0f, 40f, 10f)
        val segments = hatchSegments(rect, spacing = 4f)
        // Lines x + y = c for c = 4, 8, ..., 48. The corner c = 0 and c = 50 touch at one point only.
        assertThat(segments).hasSize(12)
        val sums = segments.map { it.start.x + it.start.y }
        sums.zipWithNext { a, b -> assertThat(b - a).isWithin(TOLERANCE).of(4f) }
        assertThat(segments.first().start).isEqualTo(Offset(0f, 4f))
        assertThat(segments.last().end).isEqualTo(Offset(40f, 8f))
    }

    @Test
    fun neighbouringSpansShareOnePattern() {
        // The pattern is anchored to x + y = 0, so a split span gives the same lines as one span.
        val whole = hatchSegments(Rect(0f, 0f, 40f, 10f), spacing = 4f).map { it.start.x + it.start.y }.toSet()
        val left = hatchSegments(Rect(0f, 0f, 20f, 10f), spacing = 4f).map { it.start.x + it.start.y }
        val right = hatchSegments(Rect(20f, 0f, 40f, 10f), spacing = 4f).map { it.start.x + it.start.y }
        assertThat(whole).containsAtLeastElementsIn(left)
        assertThat(whole).containsAtLeastElementsIn(right)
    }

    @Test
    fun anEmptyRectHasNoHatchLines() {
        assertThat(hatchSegments(Rect(0f, 0f, 0f, 10f), spacing = 4f)).isEmpty()
    }

    @Test
    fun hatchSpacingMustBePositive() {
        assertThrows(IllegalArgumentException::class.java) { hatchSegments(Rect(0f, 0f, 10f, 10f), spacing = 0f) }
    }

    private companion object {
        const val TOLERANCE = 1e-3f
    }
}
