package dev.nightjar.mast.backend.aosp.carrier

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

// Synthetic values only.

class CarrierConfigDiffTest {
    @Test
    fun flagsAndNumbersStayReadableAndOtherValuesAreHashed() {
        assertEquals("true", CarrierConfigDiff.textOf(true))
        assertEquals("42", CarrierConfigDiff.textOf(42))
        assertEquals("7", CarrierConfigDiff.textOf(7L))
        assertEquals("1.5", CarrierConfigDiff.textOf(1.5))
        assertEquals("", CarrierConfigDiff.textOf(null))
        val text = CarrierConfigDiff.textOf("sip:synthetic@example.invalid")
        assertTrue(text.startsWith("h:"))
        assertEquals(2 + CarrierConfigDiff.HASH_HEX_CHARS, text.length)
        assertFalse(text.contains("synthetic"))
        assertTrue(CarrierConfigDiff.textOf(arrayOf("001-01", "001-02")).startsWith("h:"))
        assertTrue(CarrierConfigDiff.textOf(intArrayOf(1, 2)).startsWith("h:"))
        assertTrue(CarrierConfigDiff.textOf(Double.NaN).startsWith("h:"))
        assertEquals(CarrierConfigDiff.textOf("a"), CarrierConfigDiff.textOf("a"))
    }

    @Test
    fun badKeysAreSkippedAndTheSnapshotIsSortedAndBounded() {
        val snapshot = CarrierConfigDiff.snapshotOf(mapOf("b_bool" to true, "a_int" to 1, "bad key" to 2, "" to 3, "x".repeat(97) to 4))
        assertEquals(listOf("a_int", "b_bool"), snapshot.keys.toList())
        val many = (1..3_000).associate { "k$it" to it }
        assertEquals(CarrierConfigDiff.MAX_KEYS, CarrierConfigDiff.snapshotOf(many).size)
    }

    @Test
    fun onlyTextThatTextOfCanMakeIsAValidStoredValue() {
        for (value in listOf("", "true", "false", "42", "-7", "1.5", "1.0E10", "h:0123456789abcdef", CarrierConfigDiff.textOf("x"))) {
            assertTrue(CarrierConfigDiff.isValidValue(value), value)
        }
        for (value in listOf("raw text", "h:short", "H:0123456789ABCDEF", "1,2", "001-01")) {
            assertFalse(CarrierConfigDiff.isValidValue(value), value)
        }
        assertEquals(null, CarrierConfigDiff.sanitized(CarrierConfigBaseline(1, mapOf("k" to "raw text", "bad key" to "true"))))
    }

    @Test
    fun theDiffListsAddedRemovedAndChangedKeysInOrder() {
        val (changes, total) = CarrierConfigDiff.diff(mapOf("a" to "1", "b" to "2", "c" to "3"), mapOf("a" to "1", "b" to "9", "d" to "4"))
        assertEquals(3, total)
        assertEquals(listOf("b", "c", "d"), changes.map { it.key })
        assertEquals("3", changes[1].before)
        assertEquals("", changes[1].after)
        assertEquals(0, CarrierConfigDiff.diff(mapOf("a" to "1"), mapOf("a" to "1")).second)
    }
}
