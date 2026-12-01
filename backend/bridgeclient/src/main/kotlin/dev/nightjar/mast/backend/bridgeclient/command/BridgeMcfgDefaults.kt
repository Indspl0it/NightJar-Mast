package dev.nightjar.mast.backend.bridgeclient.command

import dev.nightjar.mast.dal.api.model.CommandOutcome
import nightjar.contract.v1.McfgDefaultsResult
import java.io.IOException

/**
 * The carrier defaults that the bridge read from the carrier configuration image.
 *
 * @property imageName The name of the image that matched the active configuration.
 * @property values For each asked path: the bytes that the image sets, or null when the image does
 *   not set the path (the firmware default applies). A path that was not asked is not in the map.
 */
class BridgeMcfgDefaults(val imageName: String, val values: Map<String, ByteArray?>) {
    companion object {
        /**
         * The defaults in the payload of a successful outcome, or null for any other outcome or a
         * payload that does not decode. It never throws.
         */
        fun of(outcome: CommandOutcome): BridgeMcfgDefaults? {
            if (outcome !is CommandOutcome.Success) return null
            val result = try {
                McfgDefaultsResult.ADAPTER.decode(outcome.payload)
            } catch (_: IOException) {
                return null
            }
            if (result.image_name.isEmpty()) return null
            val values = LinkedHashMap<String, ByteArray?>(result.defaults.size)
            for (entry in result.defaults) {
                values[entry.path] = if (entry.present) entry.value_.toByteArray() else null
            }
            return BridgeMcfgDefaults(result.image_name, values)
        }

        /** A short key for an outcome that gave no defaults. It holds no identifier. */
        fun reasonOf(outcome: CommandOutcome): String = when (outcome) {
            is CommandOutcome.Refused -> outcome.detail.ifEmpty { "lookup_refused" }
            is CommandOutcome.Failed -> outcome.error.ifEmpty { "lookup_failed" }
            CommandOutcome.Timeout -> "lookup_timeout"
            CommandOutcome.Unsupported -> "no_image_folder"
            is CommandOutcome.Success -> "lookup_no_result"
        }
    }
}
