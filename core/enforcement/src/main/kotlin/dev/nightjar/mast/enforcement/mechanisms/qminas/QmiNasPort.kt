package dev.nightjar.mast.enforcement.mechanisms.qminas

import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.TxnId

/**
 * The QMI network access service (NAS) of the modem, through the root bridge. The app binds it to
 * the bridge client. Only [QmiNasPreference] calls it, always inside a journal transaction for a
 * write.
 *
 * Implementations never throw for a normal failure: they return [NasReply.Unavailable] or a
 * [ControlResult]. The adapter still catches exceptions and bounds every call with a timeout.
 */
interface QmiNasPort {
    /**
     * Sends one read-only NAS request (the bridge allows only the requests of its read catalog)
     * with the TLV area [tlvs], and returns the TLV area of the response, including the result TLV.
     */
    suspend fun read(msgId: Int, tlvs: ByteArray): NasReply

    /**
     * Sends one NAS write through the bridge guarded writer: a write request whose target is the
     * QMI message [msgId] of the NAS service, with the TLV area [tlvs].
     *
     * @param expectPrev the value that the bridge must read before it sends the message, in the
     *   form of its mutation log (for `SetSysSelPref`: the mode preference, two bytes,
     *   little-endian). Null when the app does not know the value: the bridge then accepts any
     *   previous value, and the old value is not saved.
     * @param txn the journal transaction of the write.
     * @return [ControlResult.Done] with the value that the bridge read back, in the same form as
     *   [expectPrev]; a refusal or failure when nothing was changed or the result is not known.
     */
    suspend fun write(msgId: Int, tlvs: ByteArray, expectPrev: ByteArray?, txn: TxnId): ControlResult
}

/** The answer to [QmiNasPort.read]. */
sealed interface NasReply {
    /** The modem answered. [area] is the TLV area of the response. */
    class Tlvs(area: ByteArray) : NasReply {
        private val bytes = area.copyOf()

        /** A copy of the TLV area. */
        val area: ByteArray get() = bytes.copyOf()

        override fun equals(other: Any?): Boolean = this === other || (other is Tlvs && bytes.contentEquals(other.bytes))

        override fun hashCode(): Int = bytes.contentHashCode()

        override fun toString(): String = "Tlvs(${bytes.size} bytes)"
    }

    /** No answer: the bridge is not connected, refused the request or timed out. [reason] is for logs. */
    data class Unavailable(val reason: String) : NasReply
}
