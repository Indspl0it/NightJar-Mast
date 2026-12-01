package dev.nightjar.mast.store.read.timeline

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class TimelinePartsTest {

    // ---- Network type seconds ------------------------------------------------------------------

    @Test
    fun flatObjectIsRead() {
        assertEquals(mapOf("lte" to 42L, "nr" to 18L), NetTypeSeconds.parse("""{"lte":42,"nr":18}"""))
        assertEquals(mapOf("lte" to 42L), NetTypeSeconds.parse(""" { "lte" : 42 } """))
    }

    @Test
    fun emptyOrMalformedTextAddsNothing() {
        for (text in listOf("", "{}", "{ }", "not json", "[1]", """{"lte":-5}""", """{"lte":4.5}""",
            """{"LTE":4}""", """{"lte":4,}""", """{"lte":"4"}""", """{"lte":4""")) {
            assertEquals(emptyMap(), NetTypeSeconds.parse(text), text)
        }
    }

    @Test
    fun valueAboveOneMinuteIsClampedAndLongTextIsRefused() {
        assertEquals(mapOf("lte" to 60L), NetTypeSeconds.parse("""{"lte":999999}"""))
        val many = (1..17).joinToString(",", "{", "}") { "\"k$it\":1" }
        assertEquals(emptyMap(), NetTypeSeconds.parse(many))
        assertEquals(emptyMap(), NetTypeSeconds.parse("{" + " ".repeat(600) + "}"))
    }

    @Test
    fun repeatedKeyIsAdded() {
        assertEquals(mapOf("lte" to 50L), NetTypeSeconds.parse("""{"lte":20,"lte":30}"""))
    }

    // ---- Ranges --------------------------------------------------------------------------------

    @Test
    fun rangesMergeWhenTheyOverlapOrTouch() {
        val input = listOf(TimeRange(5, 8), TimeRange(0, 2), TimeRange(2, 3), TimeRange(6, 10), TimeRange(4, 4))
        val merged = Ranges.merge(input)
        assertEquals(listOf(TimeRange(0, 3), TimeRange(5, 10)), merged)
        assertEquals(emptyList(), Ranges.merge(emptyList()))
    }

    @Test
    fun cutsAreRemoved() {
        val ranges = listOf(TimeRange(0, 10), TimeRange(20, 30))
        val cuts = listOf(TimeRange(2, 4), TimeRange(8, 22), TimeRange(25, 40))
        assertEquals(listOf(TimeRange(0, 2), TimeRange(4, 8), TimeRange(22, 25)), Ranges.subtract(ranges, cuts))
        assertEquals(ranges, Ranges.subtract(ranges, emptyList()))
        assertEquals(emptyList(), Ranges.subtract(ranges, listOf(TimeRange(-5, 50))))
    }

    @Test
    fun clipKeepsOnlyTheInsidePart() {
        assertEquals(TimeRange(5, 10), Ranges.clip(0, 20, TimeRange(5, 10)))
        assertNull(Ranges.clip(10, 20, TimeRange(5, 10)))
        assertNull(Ranges.clip(7, 7, TimeRange(5, 10)))
        assertEquals(15L, Ranges.totalMs(listOf(TimeRange(0, 5), TimeRange(10, 20))))
    }

    @Test
    fun rangeThatEndsBeforeItStartsIsRefused() {
        assertFailsWith<IllegalArgumentException> { TimeRange(10, 5) }
    }
}
