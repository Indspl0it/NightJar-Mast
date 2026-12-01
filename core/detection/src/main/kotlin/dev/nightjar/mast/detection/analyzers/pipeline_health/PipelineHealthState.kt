package dev.nightjar.mast.detection.analyzers.pipeline_health

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/** What the analyzer knows about the root bridge. */
internal enum class BridgeKnown {
    /** No bridge report arrived yet: no evidence either way, nothing is raised. */
    NOT_REPORTED,

    /** The bridge reported that it is up. */
    UP,

    /** The bridge reported that it is down, lost or disabled. */
    DOWN,

    /** A bridge report arrived with an unknown state. Unknown never reads healthy. */
    UNKNOWN,
}

/**
 * One open blind spot.
 *
 * @property reason the state key, for example `diag_silent`.
 * @property startNs when the problem started.
 * @property startSeq the event that started it, or the last event before a timer started it.
 */
internal data class OpenProblem(val reason: String, val startNs: Long, val startSeq: Long)

/**
 * The serialised memory of the pipeline health analyzer between steps.
 *
 * @property bridge what the analyzer knows about the bridge.
 * @property bridgeUpSinceNs when the bridge came up, or [NONE].
 * @property lastFrameNs the time of the last modem log frame, or [NONE].
 * @property diagSilent true while the bridge reports the modem log stream as silent or down.
 * @property hookProblem true while the hook module is installed but not loaded, or its state is
 *   not known.
 * @property registered true while the SIM is registered.
 * @property registeredSinceNs when the SIM registered, or [NONE].
 * @property radioOff true while airplane mode is on or the radio is off.
 * @property radioOnSinceNs when the radio came on, or [NONE].
 * @property nasSeen true after the first NAS event: the phone has a NAS source.
 * @property lastNasNs the time of the last NAS event, or [NONE].
 * @property open the open blind spots, at most one for each state.
 * @property lastSeq the sequence number of the newest event.
 * @property lastEventNs the time of the newest event, or [NONE].
 * @property lastWallMs the wall-clock time of the newest event, or 0.
 */
internal data class PipelineHealthState(
    val bridge: BridgeKnown = BridgeKnown.NOT_REPORTED,
    val bridgeUpSinceNs: Long = NONE,
    val lastFrameNs: Long = NONE,
    val diagSilent: Boolean = false,
    val hookProblem: Boolean = false,
    val registered: Boolean = false,
    val registeredSinceNs: Long = NONE,
    val radioOff: Boolean = false,
    val radioOnSinceNs: Long = NONE,
    val nasSeen: Boolean = false,
    val lastNasNs: Long = NONE,
    val open: List<OpenProblem> = emptyList(),
    val lastSeq: Long = 0L,
    val lastEventNs: Long = NONE,
    val lastWallMs: Long = 0L,
) {
    fun encode(): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeByte(FORMAT)
            out.writeByte(bridge.ordinal)
            out.writeLong(bridgeUpSinceNs)
            out.writeLong(lastFrameNs)
            out.writeBoolean(diagSilent)
            out.writeBoolean(hookProblem)
            out.writeBoolean(registered)
            out.writeLong(registeredSinceNs)
            out.writeBoolean(radioOff)
            out.writeLong(radioOnSinceNs)
            out.writeBoolean(nasSeen)
            out.writeLong(lastNasNs)
            out.writeInt(open.size)
            for (p in open) {
                out.writeUTF(p.reason)
                out.writeLong(p.startNs)
                out.writeLong(p.startSeq)
            }
            out.writeLong(lastSeq)
            out.writeLong(lastEventNs)
            out.writeLong(lastWallMs)
        }
        return bytes.toByteArray()
    }

    companion object {
        /** The "never" value of the time fields. */
        const val NONE: Long = Long.MIN_VALUE

        private const val FORMAT = 2

        /** The state in [bytes], or an empty state when the bytes do not parse. Never throws. */
        fun decode(bytes: ByteArray): PipelineHealthState = try {
            DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                require(input.readByte().toInt() == FORMAT)
                val bridge = BridgeKnown.entries[input.readByte().toInt()]
                val bridgeUpSince = input.readLong()
                val lastFrame = input.readLong()
                val diagSilent = input.readBoolean()
                val hook = input.readBoolean()
                val registered = input.readBoolean()
                val registeredSince = input.readLong()
                val radioOff = input.readBoolean()
                val radioOnSince = input.readLong()
                val nasSeen = input.readBoolean()
                val lastNas = input.readLong()
                val count = input.readInt()
                require(count in 0..PipelineHealthAnalyzer.REASONS.size)
                val open = List(count) { OpenProblem(input.readUTF(), input.readLong(), input.readLong()) }
                require(open.all { it.reason in PipelineHealthAnalyzer.REASONS })
                require(open.map { it.reason }.toSet().size == open.size)
                val state = PipelineHealthState(
                    bridge, bridgeUpSince, lastFrame, diagSilent, hook, registered, registeredSince,
                    radioOff, radioOnSince, nasSeen, lastNas, open,
                    lastSeq = input.readLong(),
                    lastEventNs = input.readLong(),
                    lastWallMs = input.readLong(),
                )
                require(input.read() == -1)
                state
            }
        } catch (_: Exception) {
            PipelineHealthState()
        }
    }
}
