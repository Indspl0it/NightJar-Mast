package dev.nightjar.mast.detection.analyzers.modem_client_audit

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/**
 * The clients that the analyzer reported, each with the elapsed time of its last finding, in the
 * order of that time (oldest first). A key is `reason|uid|process`.
 */
internal data class ModemClientAuditState(val reported: Map<String, Long> = emptyMap()) {

    /**
     * This state with [key] reported at [atNs]. When the table holds [max] keys, the oldest goes
     * first. An entry later than [atNs] comes from before a reboot (the elapsed clock started
     * again) and is dropped: its client is reported again when it shows.
     */
    fun record(key: String, atNs: Long, max: Int): ModemClientAuditState {
        val rest = reported.filter { it.key != key && it.value <= atNs }.entries.sortedBy { it.value }
        val kept = rest.takeLast((max - 1).coerceAtLeast(0))
        val next = LinkedHashMap<String, Long>()
        for (entry in kept) next[entry.key] = entry.value
        next[key] = atNs
        return ModemClientAuditState(next)
    }

    fun encode(): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeByte(FORMAT)
            out.writeInt(reported.size)
            for ((key, atNs) in reported) {
                out.writeUTF(key)
                out.writeLong(atNs)
            }
        }
        return bytes.toByteArray()
    }

    companion object {
        private const val FORMAT = 1

        /** Decodes [bytes]. A state that cannot be read gives the empty state. */
        fun decode(bytes: ByteArray): ModemClientAuditState = try {
            DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                require(input.readByte().toInt() == FORMAT)
                val count = input.readInt()
                require(count in 0..ModemClientAuditAnalyzer.MAX_CLIENTS)
                val reported = LinkedHashMap<String, Long>()
                repeat(count) { reported[input.readUTF()] = input.readLong() }
                require(input.read() == -1)
                ModemClientAuditState(reported)
            }
        } catch (_: Exception) {
            ModemClientAuditState()
        }
    }
}
