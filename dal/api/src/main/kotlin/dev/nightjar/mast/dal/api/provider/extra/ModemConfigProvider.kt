package dev.nightjar.mast.dal.api.provider.extra

import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.Plugin
import dev.nightjar.mast.dal.api.plugin.TxnId

/**
 * The ID of one software (carrier) modem configuration, as lower-case hexadecimal text of the ID
 * bytes that the modem reports. The modem treats the ID as opaque bytes.
 *
 * @property hex The ID bytes as lower-case hexadecimal text: 1 to [MAX_BYTES] bytes.
 * @since apiLevel 1
 */
public data class ModemConfigId(public val hex: String) {
    init {
        require(hex.isNotEmpty() && hex.length % 2 == 0 && hex.length <= MAX_BYTES * 2) {
            "A configuration ID has 1 to $MAX_BYTES bytes."
        }
        require(hex.all { it in '0'..'9' || it in 'a'..'f' }) { "A configuration ID is lower-case hexadecimal text." }
    }

    /** The ID bytes. */
    public fun bytes(): ByteArray = ByteArray(hex.length / 2) { index ->
        hex.substring(index * 2, index * 2 + 2).toInt(HEX_RADIX).toByte()
    }

    override fun toString(): String = "ModemConfigId(${hex.length / 2} bytes)"

    public companion object {
        /** The longest ID: the modem gives the length in one byte. */
        public const val MAX_BYTES: Int = 255

        private const val HEX_RADIX = 16
        private const val HEX_DIGITS = "0123456789abcdef"
        private const val NIBBLE_BITS = 4
        private const val NIBBLE_MASK = 0x0F

        /** The ID of [bytes], or null when [bytes] is empty or longer than [MAX_BYTES]. */
        public fun ofBytes(bytes: ByteArray): ModemConfigId? {
            if (bytes.isEmpty() || bytes.size > MAX_BYTES) return null
            val out = StringBuilder(bytes.size * 2)
            for (byte in bytes) {
                out.append(HEX_DIGITS[(byte.toInt() shr NIBBLE_BITS) and NIBBLE_MASK])
                out.append(HEX_DIGITS[byte.toInt() and NIBBLE_MASK])
            }
            return ModemConfigId(out.toString())
        }
    }
}

/**
 * One software modem configuration that the modem holds.
 *
 * @property id The configuration ID.
 * @property description The description that the modem gives, or empty when it gives none.
 * @property version The configuration version, or null when the modem gives none.
 * @since apiLevel 1
 */
public data class ModemConfig(public val id: ModemConfigId, public val description: String, public val version: Long?)

/**
 * Lists, reads and selects the software (carrier) modem configurations that are already on the
 * modem. It can only switch between those configurations: it never loads a new or unsigned one.
 *
 * Every change takes a journal transaction and goes through the bridge guarded writer. The writer checks the expected previous configuration, selects and
 * activates the new one, and reads the active configuration back. Activation can restart the
 * modem, so a change can cut service for a short time. The bridge allows a change only while
 * research mode is on; a revert is always allowed.
 *
 * A successful change returns [ControlResult.Done] with the ID bytes of the active configuration
 * as the read-back.
 *
 * @since apiLevel 1
 */
public interface ModemConfigProvider : Plugin {
    /** Lists the software configurations on the modem. */
    public suspend fun configs(): DeviceReadResult<List<ModemConfig>>

    /**
     * Reads the active software configuration. [DeviceReadResult.Known] with null means that the
     * modem reports no active configuration.
     */
    public suspend fun activeConfig(): DeviceReadResult<ModemConfigId?>

    /**
     * Selects and activates [id]. The bridge refuses the change when the active configuration is
     * not [expectedPrevious]. Null accepts any previous configuration; the old one is then not saved.
     */
    public suspend fun select(
        id: ModemConfigId,
        expectedPrevious: ModemConfigId?,
        txn: TxnId,
    ): ControlResult

    /**
     * Puts back the configuration [previous] that was active before a selection. It reads the
     * active configuration first: when [previous] is already active, nothing is sent and the
     * result is [ControlResult.Done]. Otherwise it selects [previous] with the active
     * configuration as the expected previous one.
     */
    public suspend fun revertSelection(previous: ModemConfigId, txn: TxnId): ControlResult
}
