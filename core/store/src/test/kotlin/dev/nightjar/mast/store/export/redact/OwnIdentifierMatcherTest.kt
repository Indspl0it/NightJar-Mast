package dev.nightjar.mast.store.export.redact

import dev.nightjar.mast.store.export.redact.RedactFixture.IMEI
import dev.nightjar.mast.store.export.redact.RedactFixture.IMEI_MASK
import dev.nightjar.mast.store.export.redact.RedactFixture.IMSI
import dev.nightjar.mast.store.export.redact.RedactFixture.IMSI_MASK
import dev.nightjar.mast.store.export.redact.RedactFixture.MSISDN_MASK
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OwnIdentifierMatcherTest {

    private val matcher = OwnIdentifierMatcher(RedactFixture.own())

    @Test
    fun decimalIdentifierInTextBecomesItsMask() {
        assertEquals("imsi=$IMSI_MASK;", matcher.redactText("imsi=$IMSI;"))
        assertEquals("a $IMEI_MASK b", matcher.redactText("a $IMEI b"))
    }

    @Test
    fun separatorsBetweenDigitsDoNotHideTheIdentifier() {
        assertEquals(IMSI_MASK, matcher.redactText("001 01 0000-000001"))
        assertEquals("tel +$MSISDN_MASK", matcher.redactText("tel +1 (555) 010-0001"))
        assertEquals("tel $MSISDN_MASK", matcher.redactText("tel 555.010.0001"))
    }

    @Test
    fun threeSeparatorsEndTheDigitGroup() {
        val text = "00101   0000000001"
        assertEquals(text, matcher.redactText(text))
    }

    @Test
    fun integerFormWithoutLeadingZerosIsFound() {
        assertEquals("v=$IMSI_MASK", matcher.redactText("v=${IMSI.trimStart('0')}"))
    }

    @Test
    fun hexTextOfTheValueIsFoundInAnyLetterCase() {
        val hex = RedactFixture.valueHex(IMEI)
        assertEquals("id 0x$IMEI_MASK", matcher.redactText("id 0x$hex"))
        assertEquals("id 0x$IMEI_MASK", matcher.redactText("id 0x${hex.uppercase()}"))
    }

    @Test
    fun bcdHexDumpInTextIsFound() {
        val dump = RedactFixture.hex(RedactFixture.mobileIdentity(IMSI, 0x1))
        val out = matcher.redactText("dump $dump end")
        assertFalse(RedactFixture.hex(RedactFixture.tbcd(IMSI.drop(1))) in out)
        assertTrue(out.startsWith("dump "))
        assertTrue(out.endsWith(" end"))
    }

    @Test
    fun otherDigitsStayUnchanged() {
        val text = "id 123456789012345 at 1700000000000"
        assertEquals(text, matcher.redactText(text))
        assertEquals("", matcher.redactText(""))
    }

    @Test
    fun overlappingMatchesBecomeOneMask() {
        // The integer form lies inside the full form: one mask, not two.
        assertEquals("[$IMSI_MASK]", matcher.redactText("[$IMSI]"))
    }

    @Test
    fun asciiDigitsInBytesKeepTheLastTwoDigits() {
        val bytes = RedactFixture.ascii("x${IMSI}y")
        assertEquals(1, matcher.redactBytes(bytes))
        assertEquals("x*************01y", String(bytes, Charsets.US_ASCII))
    }

    @Test
    fun signallingIdentityInBytesIsOverwritten() {
        val identity = RedactFixture.mobileIdentity(IMSI, 0x1)
        val bytes = byteArrayOf(0x17, 0x08) + identity + byteArrayOf(0x55)
        assertTrue(matcher.redactBytes(bytes) >= 1)
        assertEquals(0x17, bytes[0].toInt())
        assertEquals(0x08, bytes[1].toInt())
        assertEquals(0x55, bytes.last().toInt())
        val tail = bytes.copyOfRange(3, 3 + identity.size - 1)
        assertTrue(tail.all { it == 0xFF.toByte() })
    }

    @Test
    fun swappedAndPlainBcdAndBinaryFormsInBytesAreOverwritten() {
        val forms = listOf(
            RedactFixture.tbcd(RedactFixture.ICCID),
            RedactFixture.bcd(RedactFixture.ICCID),
            java.math.BigInteger(IMEI).toByteArray().dropWhile { it == 0.toByte() }.toByteArray(),
            java.math.BigInteger(IMEI).toByteArray().dropWhile { it == 0.toByte() }.reversed().toByteArray(),
            RedactFixture.ascii(RedactFixture.valueHex(IMEI)),
        )
        for (form in forms) {
            val bytes = byteArrayOf(0x01) + form + byteArrayOf(0x02)
            assertTrue(matcher.redactBytes(bytes) >= 1, "form ${RedactFixture.hex(form)}")
            assertFalse(RedactFixture.hex(bytes).contains(RedactFixture.hex(form)))
            assertEquals(0x01, bytes.first().toInt())
            assertEquals(0x02, bytes.last().toInt())
        }
    }

    @Test
    fun bytesWithoutIdentifiersStayUnchanged() {
        val bytes = byteArrayOf(0x0a, 0x02, 0x08, 0x01, 0x10, 0x20)
        val copy = bytes.copyOf()
        assertEquals(0, matcher.redactBytes(bytes))
        assertContentEquals(copy, bytes)
        assertEquals(0, matcher.redactBytes(ByteArray(0)))
    }

    @Test
    fun hexTextAtAnOddNibbleOffsetIsOverwritten() {
        val (hex, count) = matcher.redactHexNibbles("0$IMSI")
        assertEquals("0fffffffffffffff", hex)
        assertEquals(1, count)
    }

    @Test
    fun everyHexTextOccurrenceIsOverwritten() {
        val (hex, count) = matcher.redactHexNibbles("0${IMSI}00${IMSI}a")
        assertEquals("0" + "f".repeat(IMSI.length) + "00" + "f".repeat(IMSI.length) + "a", hex)
        assertEquals(2, count)
    }

    @Test
    fun separatedDigitsInByteTextAreOverwritten() {
        val bytes = "tel +1 555-010 0001;".toByteArray(Charsets.ISO_8859_1)
        assertEquals(1, matcher.redactByteText(bytes))
        assertEquals("tel +************01;", String(bytes, Charsets.ISO_8859_1))
    }

    @Test
    fun utf16LittleEndianDigitsAreOverwrittenAtAnyByteOffset() {
        for (prefix in listOf(ByteArray(0), byteArrayOf(0x41))) {
            val bytes = prefix + IMEI.toByteArray(Charsets.UTF_16LE)
            assertEquals(1, matcher.redactByteText(bytes))
            val text = String(bytes.copyOfRange(prefix.size, bytes.size), Charsets.UTF_16LE)
            assertEquals("*".repeat(IMEI.length - 2) + "23", text)
            assertContentEquals(prefix, bytes.copyOfRange(0, prefix.size))
        }
    }

    @Test
    fun utf16BigEndianDigitsWithSeparatorsAreOverwritten() {
        val bytes = "001 01 0000000001".toByteArray(Charsets.UTF_16BE)
        assertEquals(1, matcher.redactByteText(bytes))
        assertEquals("*".repeat(15) + "01", String(bytes, Charsets.UTF_16BE))
    }

    @Test
    fun byteTextWithoutIdentifiersStays() {
        val bytes = "tel 12345 and 98".toByteArray(Charsets.UTF_16LE)
        val copy = bytes.copyOf()
        assertEquals(0, matcher.redactByteText(bytes))
        assertContentEquals(copy, bytes)
        assertEquals(0, matcher.redactByteText(ByteArray(0)))
        assertEquals(0, matcher.redactByteText(byteArrayOf(0x31)))
        assertEquals(0, OwnIdentifierMatcher(OwnIdentifiers.NONE).redactByteText("001010000000001".toByteArray()))
    }

    @Test
    fun numberEqualToAnIdentifierIsFound() {
        assertEquals(IMEI_MASK, matcher.matchNumber(IMEI.toLong())?.mask)
        assertEquals(IMSI_MASK, matcher.matchNumber(IMSI.toLong())?.mask)
        assertEquals(IMEI_MASK, matcher.matchNumber(-IMEI.toLong())?.mask)
        assertNull(matcher.matchNumber(42))
    }

    @Test
    fun emptyMatcherChangesNothing() {
        val empty = OwnIdentifierMatcher(OwnIdentifiers.NONE)
        assertTrue(empty.isEmpty)
        assertEquals("imsi $IMSI", empty.redactText("imsi $IMSI"))
        assertEquals(0, empty.redactBytes(RedactFixture.ascii(IMSI)))
        assertEquals(IMSI to 0, empty.redactHexNibbles(IMSI))
        assertNull(empty.matchNumber(IMSI.toLong()))
    }
}
