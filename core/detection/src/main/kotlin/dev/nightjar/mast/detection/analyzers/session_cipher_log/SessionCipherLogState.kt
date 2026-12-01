package dev.nightjar.mast.detection.analyzers.session_cipher_log

import nightjar.contract.v1.CellKey
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/**
 * The best cipher seen on one key (`<mcc>-<mnc>/<network type>`).
 *
 * @property rank 1 or 2 (rank 0, the null cipher, is never kept as a best value).
 * @property alg the [nightjar.contract.v1.CipherAlg] value.
 * @property seq the sequence number of the event that set it.
 * @property wallMs the wall clock time of that event, for the 30 day window.
 */
internal data class BestCipher(val key: String, val rank: Int, val alg: Int, val seq: Long, val wallMs: Long)

/**
 * The serialised memory of the session cipher logger.
 *
 * @property lastCell the last serving cell, or null.
 * @property best the best cipher per PLMN and network type, oldest first.
 */
internal data class SessionCipherLogState(
    val lastCell: CellKey? = null,
    val best: List<BestCipher> = emptyList(),
) {
    fun encode(): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeByte(FORMAT)
            val cell = lastCell?.let { CellKey.ADAPTER.encode(it) }
            out.writeInt(cell?.size ?: -1)
            if (cell != null) out.write(cell)
            out.writeInt(best.size)
            for (b in best) {
                out.writeUTF(b.key)
                out.writeInt(b.rank)
                out.writeInt(b.alg)
                out.writeLong(b.seq)
                out.writeLong(b.wallMs)
            }
        }
        return bytes.toByteArray()
    }

    companion object {
        private const val FORMAT = 1
        private const val MAX_CELL_BYTES = 4096

        /** The state in [bytes], or an empty state when the bytes do not parse. Never throws. */
        fun decode(bytes: ByteArray): SessionCipherLogState = try {
            DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                require(input.readByte().toInt() == FORMAT)
                val cellSize = input.readInt()
                require(cellSize in -1..MAX_CELL_BYTES)
                val cell = if (cellSize >= 0) {
                    CellKey.ADAPTER.decode(ByteArray(cellSize).also { input.readFully(it) })
                } else {
                    null
                }
                val size = input.readInt()
                require(size in 0..SessionCipherLogAnalyzer.MAX_KEYS)
                val best = List(size) {
                    BestCipher(input.readUTF(), input.readInt(), input.readInt(), input.readLong(), input.readLong())
                }
                require(input.read() == -1)
                SessionCipherLogState(cell, best)
            }
        } catch (_: Exception) {
            SessionCipherLogState()
        }
    }
}
