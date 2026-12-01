package dev.nightjar.mast.detection.runtime.checkpoint

import dev.nightjar.mast.detection.runtime.compile.SequenceState
import dev.nightjar.mast.detection.runtime.exec.AnalyzerState
import dev.nightjar.mast.detection.runtime.exec.EvidenceRef
import nightjar.contract.v1.Confidence
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException

/**
 * One decoded checkpoint blob: the analyzer state and the elapsed-time clock when it was saved.
 *
 * @property savedElapsedNs the elapsed real time since boot at the save, in nanoseconds. A value
 *   larger than the clock now means the phone restarted since the save.
 */
class DecodedCheckpoint(val state: AnalyzerState, val savedElapsedNs: Long)

/**
 * Turns an [AnalyzerState] into the bytes of one store row and back.
 *
 * The format is fixed and versioned, so two saves of the same state give the same bytes:
 *
 * - 4 bytes magic `NJCP`, 1 byte format version.
 * - 8 bytes the elapsed time of the save.
 * - 1 byte kind: 1 sequence, 2 Kotlin.
 * - Sequence: 4 bytes state index, 8 bytes entered-at time, 4 bytes events in state.
 *   Kotlin: 4 bytes length, then the analyzer bytes.
 * - 4 bytes evidence count, then for each: 8 bytes sequence number, 4 bytes confidence value.
 *
 * All numbers are big-endian. Decoding reads untrusted bytes from storage, so it checks every length
 * against a hard limit, refuses trailing bytes and never throws: a blob it cannot read gives null,
 * and the analyzer starts from its first state. Unknown never continues a machine.
 */
object CheckpointCodec {
    /** The format version this codec writes and reads. */
    const val FORMAT_VERSION: Int = 1

    /** The largest Kotlin analyzer state a checkpoint holds: 64 KiB. */
    const val MAX_KOTLIN_STATE_BYTES: Int = 64 * 1024

    /** The most evidence references a checkpoint holds. */
    const val MAX_EVIDENCE: Int = 256

    private val MAGIC = byteArrayOf('N'.code.toByte(), 'J'.code.toByte(), 'C'.code.toByte(), 'P'.code.toByte())
    private const val KIND_SEQUENCE = 1
    private const val KIND_KOTLIN = 2

    /**
     * The bytes of [state], saved at [savedElapsedNs].
     *
     * @throws IllegalArgumentException when the state is larger than the limits of this format. The
     *   checkpointer then leaves the analyzer out of the save.
     */
    fun encode(state: AnalyzerState, savedElapsedNs: Long): ByteArray {
        require(state.evidence.size <= MAX_EVIDENCE) { "Too many evidence references: ${state.evidence.size}" }
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.write(MAGIC)
            out.writeByte(FORMAT_VERSION)
            out.writeLong(savedElapsedNs)
            when (state) {
                is AnalyzerState.Sequence -> {
                    out.writeByte(KIND_SEQUENCE)
                    out.writeInt(state.state.state)
                    out.writeLong(state.state.enteredAtNs)
                    out.writeInt(state.state.eventsInState)
                }
                is AnalyzerState.Kotlin -> {
                    val size = state.bytes.size
                    require(size <= MAX_KOTLIN_STATE_BYTES) { "Kotlin state too large: $size" }
                    out.writeByte(KIND_KOTLIN)
                    out.writeInt(state.bytes.size)
                    out.write(state.bytes)
                }
            }
            out.writeInt(state.evidence.size)
            for (ref in state.evidence) {
                out.writeLong(ref.seq)
                out.writeInt(ref.confidence.value)
            }
        }
        return bytes.toByteArray()
    }

    /** The checkpoint in [bytes], or null when the bytes are not a valid checkpoint of this format. */
    fun decode(bytes: ByteArray): DecodedCheckpoint? {
        if (bytes.size > MAX_BLOB_BYTES) return null
        return try {
            DataInputStream(ByteArrayInputStream(bytes)).use { input -> read(input) }
        } catch (_: IOException) {
            null
        }
    }

    /** The largest blob [decode] reads: the largest Kotlin state plus the header and the evidence. */
    private const val MAX_BLOB_BYTES: Int = MAX_KOTLIN_STATE_BYTES + 64 + MAX_EVIDENCE * 12

    private fun read(input: DataInputStream): DecodedCheckpoint? {
        val magic = ByteArray(MAGIC.size)
        input.readFully(magic)
        if (!magic.contentEquals(MAGIC)) return null
        if (input.readUnsignedByte() != FORMAT_VERSION) return null
        val savedElapsedNs = input.readLong()
        if (savedElapsedNs < 0) return null
        val kind = input.readUnsignedByte()
        val partial = when (kind) {
            KIND_SEQUENCE -> {
                val index = input.readInt()
                val enteredAtNs = input.readLong()
                val eventsInState = input.readInt()
                if (index < 0 || eventsInState < 0) return null
                SequenceState(index, enteredAtNs, eventsInState)
            }
            KIND_KOTLIN -> {
                val length = input.readInt()
                if (length < 0 || length > MAX_KOTLIN_STATE_BYTES) return null
                ByteArray(length).also { input.readFully(it) }
            }
            else -> return null
        }
        val count = input.readInt()
        if (count < 0 || count > MAX_EVIDENCE) return null
        val evidence = ArrayList<EvidenceRef>(count)
        repeat(count) {
            val seq = input.readLong()
            // A confidence value this build does not know reads as unknown, which counts as low.
            val confidence = Confidence.fromValue(input.readInt()) ?: Confidence.CONFIDENCE_UNSPECIFIED
            evidence += EvidenceRef(seq, confidence)
        }
        if (input.read() != -1) return null
        val state = when (partial) {
            is SequenceState -> AnalyzerState.Sequence(partial, evidence)
            is ByteArray -> AnalyzerState.Kotlin(partial, evidence)
            else -> return null
        }
        return DecodedCheckpoint(state, savedElapsedNs)
    }
}
