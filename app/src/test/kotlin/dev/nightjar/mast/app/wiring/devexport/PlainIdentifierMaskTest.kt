package dev.nightjar.mast.app.wiring.devexport

import org.junit.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class PlainIdentifierMaskTest {

    @Test
    fun anImsiInTextKeepsItsLengthAndItsLastFourDigits() {
        val (text, runs) = PlainIdentifierMask.maskText("imsi=001010000000001;")
        assertEquals("imsi=***********0001;", text)
        assertEquals(1, runs)
    }

    @Test
    fun anIccidAndAnInternationalNumberAreMasked() {
        val (text, runs) = PlainIdentifierMask.maskText("8901010000000000001 and +0010100001")
        assertEquals("***************0001 and +******0001", text)
        assertEquals(2, runs)
    }

    @Test
    fun otherDigitRunsStayTheSame() {
        val input = "ts 1700000000000, cell 12345, 16 digits 1234567890123456, 19 not 89: 1234567890123456789, 8 no plus 12345678"
        val (text, runs) = PlainIdentifierMask.maskText(input)
        assertEquals(input, text)
        assertEquals(0, runs)
    }

    @Test
    fun emptyTextAndARunAtTheEndAreHandled() {
        assertEquals("" to 0, PlainIdentifierMask.maskText(""))
        assertEquals("***********0001" to 1, PlainIdentifierMask.maskText("001010000000001"))
    }

    @Test
    fun bytesAreMaskedInPlaceAndBinaryBytesStay() {
        val bytes = byteArrayOf(0x0A, 0x0F) + "001010000000001".toByteArray(Charsets.US_ASCII) + byteArrayOf(0x00, 0x7F)
        val runs = PlainIdentifierMask.maskBytes(bytes)
        assertEquals(1, runs)
        assertContentEquals(
            byteArrayOf(0x0A, 0x0F) + "***********0001".toByteArray(Charsets.US_ASCII) + byteArrayOf(0x00, 0x7F),
            bytes,
        )
        assertEquals(0, PlainIdentifierMask.maskBytes(ByteArray(0)))
    }
}
