package dev.nightjar.mast.buildlogic.stubs

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Reads the names of the classes a dex file defines. A class that the file only refers to
 * (a call into the framework, for example) is not listed: only entries of the class definition table count.
 */
internal object DexClasses {
    private const val HEADER_SIZE = 0x70
    private const val STRING_IDS_SIZE = 0x38
    private const val TYPE_IDS_SIZE = 0x40
    private const val CLASS_DEFS_SIZE = 0x60
    private const val CLASS_DEF_BYTES = 32
    private const val STRING_ID_BYTES = 4
    private const val TYPE_ID_BYTES = 4
    private const val MASK = 0xFFFFFFFFL
    private val MAGIC = byteArrayOf(0x64, 0x65, 0x78, 0x0A)

    /**
     * The dotted names (`com.example.Type`) of the classes defined in [dex].
     * Throws [IllegalArgumentException] on a malformed file.
     */
    fun definedClasses(dex: ByteArray): List<String> {
        require(dex.size >= HEADER_SIZE && dex.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)) { "Not a dex file." }
        val buffer = ByteBuffer.wrap(dex).order(ByteOrder.LITTLE_ENDIAN)
        val strings = Table(buffer, STRING_IDS_SIZE, STRING_ID_BYTES)
        val types = Table(buffer, TYPE_IDS_SIZE, TYPE_ID_BYTES)
        val classes = Table(buffer, CLASS_DEFS_SIZE, CLASS_DEF_BYTES)
        return (0 until classes.count).map { index ->
            val typeIndex = classes.field(index, 0)
            require(typeIndex < types.count) { "Class definition $index names a type outside the type table." }
            val stringIndex = types.field(typeIndex, 0)
            require(stringIndex < strings.count) { "Type $typeIndex names a string outside the string table." }
            val descriptor = readString(dex, strings.field(stringIndex, 0))
            require(descriptor.startsWith("L") && descriptor.endsWith(";")) {
                "Class descriptor \"$descriptor\" is malformed."
            }
            descriptor.substring(1, descriptor.length - 1).replace('/', '.')
        }
    }

    /**
     * One table of fixed-size entries, described by a count and an offset in the header. Both are
     * checked against the file size before any entry is read, so a wrong count cannot make a
     * long list or an arithmetic overflow. Offsets are computed in Long.
     */
    private class Table(private val buffer: ByteBuffer, header: Int, private val entryBytes: Int) {
        val count: Int
        private val start: Long

        init {
            val size = buffer.limit().toLong()
            val declared = buffer.getInt(header).toLong() and MASK
            start = buffer.getInt(header + 4).toLong() and MASK
            require(start <= size) { "A dex table points outside the file." }
            require(declared <= (size - start) / entryBytes) { "A dex table is larger than the file." }
            count = declared.toInt()
        }

        /** The unsigned 32-bit value at [offset] inside entry [index], as an Int that is never negative. */
        fun field(index: Int, offset: Int): Int {
            val value = buffer.getInt((start + index.toLong() * entryBytes + offset).toInt()).toLong() and MASK
            require(value <= Int.MAX_VALUE) { "A dex table value is out of range." }
            return value.toInt()
        }
    }

    /**
     * A string item: a ULEB128 length in UTF-16 units, then the bytes, ending with a zero byte.
     * The bytes are MUTF-8. Class names in an APK are plain ASCII or ordinary UTF-8, which MUTF-8 shares,
     * so decoding them as UTF-8 is enough for package matching.
     */
    private fun readString(dex: ByteArray, start: Int): String {
        require(start in dex.indices) { "A string points outside the file." }
        var position = start
        while (true) {
            require(position < dex.size) { "A string length runs past the end of the file." }
            val more = dex[position].toInt() and 0x80 != 0
            position += 1
            if (!more) break
        }
        var end = position
        while (end < dex.size && dex[end] != 0.toByte()) end += 1
        require(end < dex.size) { "A string has no end." }
        return String(dex, position, end - position, Charsets.UTF_8)
    }
}
