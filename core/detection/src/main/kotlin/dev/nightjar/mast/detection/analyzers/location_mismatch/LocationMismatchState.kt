package dev.nightjar.mast.detection.analyzers.location_mismatch

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/**
 * The checkpoint of the location mismatch analyzer: the memory of the tower check and the memory of
 * the position check, each in its own format.
 *
 * @property tower the memory of the tower check.
 * @property position the memory of the position check.
 */
internal class LocationMismatchState(val tower: ByteArray, val position: ByteArray) {

    fun encode(): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeByte(FORMAT)
            out.writeInt(tower.size)
            out.write(tower)
            out.writeInt(position.size)
            out.write(position)
        }
        return bytes.toByteArray()
    }

    companion object {
        private const val FORMAT = 1

        /** The most bytes that one memory may have. Each memory has a fixed small size. */
        const val MAX_PART_BYTES: Int = 64 * 1024

        /** The state in [bytes], or null when the bytes do not parse. Never throws. */
        fun decode(bytes: ByteArray): LocationMismatchState? = try {
            DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                require(input.readByte().toInt() == FORMAT)
                val tower = readPart(input)
                val position = readPart(input)
                require(input.read() == -1)
                LocationMismatchState(tower, position)
            }
        } catch (_: Exception) {
            null
        }

        private fun readPart(input: DataInputStream): ByteArray {
            val size = input.readInt()
            require(size in 0..MAX_PART_BYTES)
            val part = ByteArray(size)
            input.readFully(part)
            return part
        }
    }
}
