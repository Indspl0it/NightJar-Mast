package dev.nightjar.mast.store.export.redact

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertNull

class ByteHexTest {

    @Test
    fun lowerCaseHexOfAnyEvenLengthDecodes() {
        assertContentEquals(byteArrayOf(0x01, 0x02, 0xff.toByte()), ByteHex.decode("0102ff"))
        assertContentEquals(ByteArray(0), ByteHex.decode(""))
    }

    @Test
    fun otherFormsGiveNull() {
        assertNull(ByteHex.decode("abc"))
        assertNull(ByteHex.decode("0102FF"))
        assertNull(ByteHex.decode("zz"))
        assertNull(ByteHex.decode("01 2"))
    }
}
