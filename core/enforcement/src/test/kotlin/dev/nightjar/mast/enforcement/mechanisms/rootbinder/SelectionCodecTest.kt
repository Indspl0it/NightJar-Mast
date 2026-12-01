package dev.nightjar.mast.enforcement.mechanisms.rootbinder

import com.google.common.truth.Truth.assertThat
import org.junit.Assert.assertThrows
import org.junit.Test

class SelectionCodecTest {
    private val lte = SelectionSpec(SelectionSpec.EUTRAN, bands = setOf(1, 3, 8, 40, 88))
    private val nr = SelectionSpec(SelectionSpec.NGRAN, bands = setOf(77, 78, 261), channels = listOf(632628, 1))
    private val open = SelectionSpec(SelectionSpec.GERAN)

    @Test
    fun `a list round trips, including bands over eight and an open spec`() {
        val specs = listOf(open, lte, nr)

        val bytes = SelectionCodec.encode(specs)

        assertThat(SelectionCodec.decode(bytes!!)).isEqualTo(specs)
    }

    @Test
    fun `an empty list round trips`() {
        val bytes = SelectionCodec.encode(emptyList())

        assertThat(bytes).isEqualTo(byteArrayOf(0))
        assertThat(SelectionCodec.decode(bytes!!)).isEmpty()
    }

    @Test
    fun `band one is bit zero of the first byte`() {
        val bytes = SelectionCodec.encode(listOf(SelectionSpec(SelectionSpec.EUTRAN, bands = setOf(1, 10))))

        assertThat(bytes).isEqualTo(byteArrayOf(1, 3, 2, 0b0000_0001, 0b0000_0010, 0))
    }

    @Test
    fun `a channel is four bytes, big endian`() {
        val bytes = SelectionCodec.encode(listOf(SelectionSpec(SelectionSpec.NGRAN, channels = listOf(0x01020304))))

        assertThat(bytes).isEqualTo(byteArrayOf(1, 6, 0, 1, 1, 2, 3, 4))
    }

    @Test
    fun `more specs than the limit give no encoding`() {
        val specs = List(SelectionSpec.MAX_SPECS + 1) { open }

        assertThat(SelectionCodec.encode(specs)).isNull()
    }

    @Test
    fun `an invalid spec is refused when it is built`() {
        assertThrows(IllegalArgumentException::class.java) { SelectionSpec(0) }
        assertThrows(IllegalArgumentException::class.java) { SelectionSpec(7) }
        assertThrows(IllegalArgumentException::class.java) { SelectionSpec(3, bands = setOf(0)) }
        assertThrows(IllegalArgumentException::class.java) { SelectionSpec(3, bands = setOf(262)) }
        assertThrows(IllegalArgumentException::class.java) { SelectionSpec(3, channels = listOf(1, 2, 3, 4, 5)) }
        assertThrows(IllegalArgumentException::class.java) { SelectionSpec(3, channels = listOf(-1)) }
    }

    @Test
    fun `every cut of a valid message decodes to null and never throws`() {
        val bytes = SelectionCodec.encode(listOf(open, lte, nr))!!

        for (size in 0 until bytes.size) {
            assertThat(SelectionCodec.decode(bytes.copyOf(size))).isNull()
        }
    }

    @Test
    fun `extra bytes after the last spec are damage`() {
        val bytes = SelectionCodec.encode(listOf(lte))!! + byteArrayOf(0)

        assertThat(SelectionCodec.decode(bytes)).isNull()
    }

    @Test
    fun `a count, bitmap length or channel count over its limit is damage`() {
        assertThat(SelectionCodec.decode(byteArrayOf(7))).isNull()
        assertThat(SelectionCodec.decode(byteArrayOf(1, 3, 34) + ByteArray(34) + byteArrayOf(0))).isNull()
        assertThat(SelectionCodec.decode(byteArrayOf(1, 3, 0, 5, 0, 0, 0, 1))).isNull()
    }

    @Test
    fun `a channel above the int range and a bad access network are damage`() {
        assertThat(SelectionCodec.decode(byteArrayOf(1, 3, 0, 1, -1, -1, -1, -1))).isNull()
        assertThat(SelectionCodec.decode(byteArrayOf(1, 9, 0, 0))).isNull()
    }

    @Test
    fun `random bytes never throw`() {
        val random = java.util.Random(7)
        repeat(2_000) {
            val bytes = ByteArray(random.nextInt(60)).also(random::nextBytes)
            SelectionCodec.decode(bytes)
        }
    }

    @Test
    fun `the comparison ignores the order of the specs and the channels`() {
        val a = listOf(lte, SelectionSpec(SelectionSpec.NGRAN, channels = listOf(5, 3)))
        val b = listOf(SelectionSpec(SelectionSpec.NGRAN, channels = listOf(3, 5)), lte)

        assertThat(SelectionSpec.normalized(a)).isEqualTo(SelectionSpec.normalized(b))
    }
}
