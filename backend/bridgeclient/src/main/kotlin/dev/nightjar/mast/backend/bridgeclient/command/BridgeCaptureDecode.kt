package dev.nightjar.mast.backend.bridgeclient.command

import dev.nightjar.mast.dal.api.model.CommandOutcome
import nightjar.contract.v1.DecodeCaptureResult
import java.io.IOException

/**
 * The answer of the bridge to an offline capture decode.
 *
 * @property outputPath The file with the events: length-delimited NormalizedEvent messages.
 * @property frames HDLC frames with a valid checksum.
 * @property droppedFrames HDLC frames that the bridge dropped.
 * @property records Records that the decoders made.
 * @property events Events in the output file.
 * @property truncated True when the bridge stopped at the event or size limit.
 */
data class BridgeCaptureDecode(
    val outputPath: String,
    val frames: Long,
    val droppedFrames: Long,
    val records: Long,
    val events: Long,
    val truncated: Boolean,
) {
    companion object {
        /**
         * The result in the payload of a successful outcome, or null for any other outcome or a
         * payload that does not decode. It never throws.
         */
        fun of(outcome: CommandOutcome): BridgeCaptureDecode? {
            if (outcome !is CommandOutcome.Success) return null
            val result = try {
                DecodeCaptureResult.ADAPTER.decode(outcome.payload)
            } catch (_: IOException) {
                return null
            }
            if (result.output_path.isEmpty()) return null
            return BridgeCaptureDecode(
                outputPath = result.output_path,
                frames = result.frames,
                droppedFrames = result.dropped_frames,
                records = result.records,
                events = result.events,
                truncated = result.truncated,
            )
        }
    }
}
