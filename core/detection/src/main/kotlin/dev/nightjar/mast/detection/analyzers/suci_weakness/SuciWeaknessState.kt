package dev.nightjar.mast.detection.analyzers.suci_weakness

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

/**
 * The memory of the analyzer for one SIM.
 *
 * @property nullReported true when this SIM load already gave the null-scheme report.
 */
internal data class SuciWeaknessState(
    val nullReported: Boolean = false,
) {
    fun encode(): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeByte(VERSION)
            out.writeBoolean(nullReported)
        }
        return bytes.toByteArray()
    }

    companion object {
        private const val VERSION = 5

        /**
         * The state in [bytes], or a new state when [bytes] is empty, from another version or broken.
         * A checkpoint of an older version starts a new state: at worst the null-scheme report of the
         * current SIM load comes one more time.
         */
        fun decode(bytes: ByteArray): SuciWeaknessState {
            if (bytes.isEmpty()) return SuciWeaknessState()
            return try {
                DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                    if (input.readUnsignedByte() != VERSION) return SuciWeaknessState()
                    val nullReported = input.readBoolean()
                    if (input.available() != 0) return SuciWeaknessState()
                    SuciWeaknessState(nullReported)
                }
            } catch (_: IOException) {
                SuciWeaknessState()
            }
        }
    }
}
