package dev.nightjar.mast.detection.analyzers.call_forwarding_watchdog

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/**
 * The last known answer for one supplementary service.
 *
 * @property service the wire value of the service.
 * @property active whether the service was active.
 * @property targetHash the forwarding target hash (hex), or null when the answer had none.
 */
internal data class KnownService(val service: Int, val active: Boolean, val targetHash: String?)

/**
 * The serialised memory of the call forwarding watchdog.
 *
 * @property known the last known answer per service, at most one per service.
 * @property journalNs the time of the last forwarding change in the enforcement journal, or null.
 * @property lastNs the time of the last event, to see a time jump backwards.
 */
internal data class CallForwardingWatchdogState(
    val known: List<KnownService> = emptyList(),
    val journalNs: Long? = null,
    val lastNs: Long = Long.MIN_VALUE,
) {
    fun of(service: Int): KnownService? = known.firstOrNull { it.service == service }

    fun with(record: KnownService): CallForwardingWatchdogState =
        copy(known = (known.filter { it.service != record.service } + record).sortedBy { it.service })

    fun encode(): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeByte(FORMAT)
            out.writeInt(known.size)
            for (k in known) {
                out.writeInt(k.service)
                out.writeBoolean(k.active)
                out.writeBoolean(k.targetHash != null)
                k.targetHash?.let { out.writeUTF(it) }
            }
            out.writeBoolean(journalNs != null)
            journalNs?.let { out.writeLong(it) }
            out.writeLong(lastNs)
        }
        return bytes.toByteArray()
    }

    companion object {
        private const val FORMAT = 1
        private const val MAX_SERVICES = 16
        private const val MAX_HASH_CHARS = 128

        /** The state in [bytes], or an empty state when the bytes do not parse. Never throws. */
        fun decode(bytes: ByteArray): CallForwardingWatchdogState = try {
            DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                require(input.readByte().toInt() == FORMAT)
                val count = input.readInt()
                require(count in 0..MAX_SERVICES)
                val known = List(count) {
                    val service = input.readInt()
                    val active = input.readBoolean()
                    val target = if (input.readBoolean()) input.readUTF() else null
                    require(target == null || target.length <= MAX_HASH_CHARS)
                    KnownService(service, active, target)
                }
                val journal = if (input.readBoolean()) input.readLong() else null
                val last = input.readLong()
                require(input.read() == -1)
                require(known.map { it.service }.toSet().size == known.size)
                CallForwardingWatchdogState(known, journal, last)
            }
        } catch (_: Exception) {
            CallForwardingWatchdogState()
        }
    }
}
