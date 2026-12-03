package dev.nightjar.mast.store.export.redact

import kotlin.test.Test
import kotlin.test.assertEquals

class TextScrubberTest {

    @Test
    fun runOfSixOrMoreDigitsKeepsOnlyTheLastTwo() {
        assertEquals("call •10 now", TextScrubber.scrub("call 9876543210 now"))
        assertEquals("n=•56", TextScrubber.scrub("n=123456"))
        assertEquals("imei •17", TextScrubber.scrub("imei 990000000000017"))
    }

    @Test
    fun runOfFiveDigitsStays() {
        assertEquals("code 12345", TextScrubber.scrub("code 12345"))
    }

    @Test
    fun singleSpacesAndHyphensJoinADigitRun() {
        assertEquals("+•10", TextScrubber.scrub("+91 98765 43210"))
        assertEquals("•89", TextScrubber.scrub("123-456-789"))
        // Two spaces end the run: each part is short.
        assertEquals("123  456", TextScrubber.scrub("123  456"))
    }

    @Test
    fun hexWordOfEightOrMoreCharactersIsMasked() {
        assertEquals("key •01 end", TextScrubber.scrub("key deadbeef01 end"))
        assertEquals("0x•4D", TextScrubber.scrub("0x1A2B3C4D"))
        assertEquals("abcdef1", TextScrubber.scrub("abcdef1"))
        assertEquals("development facade", TextScrubber.scrub("development facade"))
    }

    @Test
    fun coordinatesAreRoundedToTwoFractionDigits() {
        assertEquals("at 48.86,2.29", TextScrubber.scrub("at 48.858412,2.294501"))
        assertEquals("lon=-122.42", TextScrubber.scrub("lon=-122.41941"))
        // Half-even rounding.
        assertEquals("10.12 10.14", TextScrubber.scrub("10.125 10.135"))
    }

    @Test
    fun numberThatCannotBeACoordinateIsNotRounded() {
        assertEquals("300.12345", TextScrubber.scrub("300.12345"))
        assertEquals("v1.2.3456", TextScrubber.scrub("v1.2.3456"))
        assertEquals("1.5", TextScrubber.scrub("1.5"))
    }

    @Test
    fun coordinateWithManyFractionDigitsIsRoundedBeforeTheDigitRule() {
        assertEquals("28.45 77.03", TextScrubber.scrub("28.4512345 77.0256789"))
    }

    @Test
    fun emptyAndPlainTextStay() {
        assertEquals("", TextScrubber.scrub(""))
        assertEquals("bridge_down", TextScrubber.scrub("bridge_down"))
    }

    @Test
    fun scrubIsDeterministic() {
        val text = "imsi 001010000000001 at 48.858412 key 0xcafebabe"
        assertEquals(TextScrubber.scrub(text), TextScrubber.scrub(text))
    }

    @Test
    fun percentEscapesAreDecodedAsUtf8() {
        assertEquals("001", TextScrubber.percentDecoded("%30%30%31"))
        assertEquals("a=b c", TextScrubber.percentDecoded("a%3Db%20c"))
        assertEquals("•", TextScrubber.percentDecoded("%E2%80%A2"))
    }

    @Test
    fun doubleEncodedTextIsDecodedAgain() {
        assertEquals("0", TextScrubber.percentDecoded("%2530"))
        assertEquals("0", TextScrubber.percentDecoded("%252530"))
    }

    @Test
    fun decodingStopsAfterThreeRounds() {
        assertEquals("%30", TextScrubber.percentDecoded("%25252530"))
    }

    @Test
    fun decodingIsIncompleteWhenEscapesRemainAfterTheLastRound() {
        // Four rounds of encoding.
        assertEquals("%30" to false, TextScrubber.decode("%25252530"))
        // Three rounds of encoding.
        assertEquals("0" to true, TextScrubber.decode("%252530"))
        assertEquals("plain" to true, TextScrubber.decode("plain"))
        assertEquals("100%" to true, TextScrubber.decode("100%"))
    }

    @Test
    fun textWithoutValidEscapesStays() {
        assertEquals("100%", TextScrubber.percentDecoded("100%"))
        assertEquals("%G1", TextScrubber.percentDecoded("%G1"))
        assertEquals("plain", TextScrubber.percentDecoded("plain"))
    }

    @Test
    fun invalidUtf8BecomesTheReplacementCharacter() {
        assertEquals("a�b", TextScrubber.percentDecoded("a%FFb"))
    }
}
