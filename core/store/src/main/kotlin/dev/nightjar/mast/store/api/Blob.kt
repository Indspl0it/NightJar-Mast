package dev.nightjar.mast.store.api

/**
 * An immutable byte string for `BLOB` columns.
 *
 * Rows are data classes, and a raw [ByteArray] compares by identity. A [Blob] compares by content,
 * so two rows with the same bytes are equal. The class copies on the way in and on the way out, so
 * no caller can change the bytes of a stored row.
 */
class Blob private constructor(private val bytes: ByteArray) {

    /** Number of bytes. */
    val size: Int get() = bytes.size

    /** A copy of the bytes. */
    fun toByteArray(): ByteArray = bytes.copyOf()

    override fun equals(other: Any?): Boolean = other is Blob && bytes.contentEquals(other.bytes)

    override fun hashCode(): Int = bytes.contentHashCode()

    override fun toString(): String = "Blob(size=$size)"

    companion object {
        /** The empty blob, for example an empty advertised-neighbour list. */
        val EMPTY: Blob = Blob(ByteArray(0))

        /** Wraps a copy of [bytes]. */
        fun of(bytes: ByteArray): Blob = Blob(bytes.copyOf())
    }
}
