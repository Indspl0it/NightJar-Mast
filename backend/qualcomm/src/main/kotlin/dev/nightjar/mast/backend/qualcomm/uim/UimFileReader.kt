package dev.nightjar.mast.backend.qualcomm.uim

import dev.nightjar.mast.dal.api.model.CommandOutcome

/**
 * Reads one SIM file through the Qualcomm QMI UIM service (`ReadTransparent` and `ReadRecord` on the
 * provisioning session of a SIM slot). This class holds the QMI service and message numbers, the
 * request TLVs and the reply decoder, so the app code that watches SIM files knows none of them.
 *
 * @param request Sends one QMI request (service, message, TLVs) through the bridge and gives its outcome.
 */
class UimFileReader(private val request: suspend (service: Int, message: Int, tlvs: ByteArray) -> CommandOutcome) {

    /** The result of one file read. */
    sealed interface FileRead {
        /** The file content. It is only for hashing. */
        class Data(val bytes: ByteArray) : FileRead

        /** The bridge or the modem refuses the read. Another read will not work either. */
        data object Refused : FileRead

        /** No data: no SIM in the slot, no reply, a reply that is not whole, or a slot that has no session. */
        data object Unavailable : FileRead
    }

    /**
     * Reads the file [fileId] below [path] (file IDs of the directories, root first) of the SIM in
     * [slot]. A record file is read by its first record, any other file as a whole.
     */
    suspend fun read(slot: Int, fileId: Int, path: List<Int>, record: Boolean): FileRead {
        val session = sessionType(slot) ?: return FileRead.Unavailable
        val message = if (record) READ_RECORD else READ_TRANSPARENT
        return when (val outcome = request(UIM_SERVICE, message, requestTlvs(session, fileId, path, record))) {
            is CommandOutcome.Success -> readData(outcome.payload)?.let { FileRead.Data(it) } ?: FileRead.Unavailable
            is CommandOutcome.Refused -> FileRead.Refused
            is CommandOutcome.Failed -> if (NOT_ALLOWED in outcome.error) FileRead.Refused else FileRead.Unavailable
            CommandOutcome.Timeout, CommandOutcome.Unsupported -> FileRead.Unavailable
        }
    }

    companion object {
        /** The QMI UIM service. */
        const val UIM_SERVICE: Int = 11

        /** The QMI UIM `ReadTransparent` message. */
        const val READ_TRANSPARENT: Int = 0x0020

        /** The QMI UIM `ReadRecord` message. */
        const val READ_RECORD: Int = 0x0021

        private const val NOT_ALLOWED = "not_allowed"
        private const val TLV_SESSION: Int = 0x01
        private const val TLV_FILE: Int = 0x02
        private const val TLV_READ_INFO: Int = 0x03
        private const val TLV_RESULT: Int = 0x02
        private const val TLV_READ_RESULT: Int = 0x11

        /** The provisioning session type of a SIM slot: 0 for the first SIM, 2 for the second, null for any other. */
        fun sessionType(slot: Int): Int? = when (slot) {
            0 -> 0
            1 -> 2
            else -> null
        }

        /** The request TLVs: session (type, no AID), file (ID, path as little-endian u16), whole file or record 1. */
        fun requestTlvs(sessionType: Int, fileId: Int, path: List<Int>, record: Boolean): ByteArray {
            val fileValue = ByteArray(3 + path.size * 2)
            fileValue[0] = fileId.toByte()
            fileValue[1] = (fileId shr 8).toByte()
            fileValue[2] = (path.size * 2).toByte()
            path.forEachIndexed { i, id ->
                fileValue[3 + i * 2] = id.toByte()
                fileValue[4 + i * 2] = (id shr 8).toByte()
            }
            // Transparent: offset 0, length 0 (the whole file). Record: record 1, length 0 (the whole record).
            val readInfo = if (record) byteArrayOf(1, 0, 0, 0) else byteArrayOf(0, 0, 0, 0)
            return tlv(TLV_SESSION, byteArrayOf(sessionType.toByte(), 0)) +
                tlv(TLV_FILE, fileValue) +
                tlv(TLV_READ_INFO, readInfo)
        }

        /** The file bytes of an OK read response, or null when the read failed or the reply is not whole. */
        fun readData(tlvs: ByteArray): ByteArray? {
            val map = HashMap<Int, ByteArray>()
            var i = 0
            while (i + 3 <= tlvs.size) {
                val type = tlvs[i].toInt() and 0xFF
                val len = (tlvs[i + 1].toInt() and 0xFF) or ((tlvs[i + 2].toInt() and 0xFF) shl 8)
                if (i + 3 + len > tlvs.size) return null
                map[type] = tlvs.copyOfRange(i + 3, i + 3 + len)
                i += 3 + len
            }
            val result = map[TLV_RESULT]
            if (result == null || result.size < 2 || (result[0].toInt() or result[1].toInt()) != 0) return null
            val read = map[TLV_READ_RESULT] ?: return null
            if (read.size < 2) return null
            val len = (read[0].toInt() and 0xFF) or ((read[1].toInt() and 0xFF) shl 8)
            if (read.size != 2 + len) return null
            return read.copyOfRange(2, read.size)
        }

        private fun tlv(type: Int, value: ByteArray): ByteArray =
            byteArrayOf(type.toByte(), value.size.toByte(), (value.size shr 8).toByte()) + value
    }
}
