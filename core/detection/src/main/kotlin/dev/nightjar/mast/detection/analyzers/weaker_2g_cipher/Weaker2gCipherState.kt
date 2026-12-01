package dev.nightjar.mast.detection.analyzers.weaker_2g_cipher

import nightjar.contract.v1.CellKey
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/** The strongest cipher seen on one key (a 2G cell or a 4G PLMN). */
internal data class Strongest(val key: String, val rank: Int, val alg: Int, val seq: Long)

/**
 * The serialised memory of the weaker cipher analyzer.
 *
 * @property block2gOn true while the Block 2G protection is known to be on.
 * @property unknown2gOnSeq the last 2G session with encryption on and an unknown algorithm, or null.
 * @property cells the strongest 2G cipher per PLMN and cell, oldest first.
 * @property plmns the strongest 4G cipher per PLMN, oldest first.
 */
internal data class Weaker2gCipherState(
    val lastCell: CellKey? = null,
    val block2gOn: Boolean = false,
    val unknown2gOnSeq: Long? = null,
    val cells: List<Strongest> = emptyList(),
    val plmns: List<Strongest> = emptyList(),
) {
    fun encode(): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { out ->
            out.writeByte(FORMAT)
            val cell = lastCell?.let { CellKey.ADAPTER.encode(it) }
            out.writeInt(cell?.size ?: -1)
            if (cell != null) out.write(cell)
            out.writeBoolean(block2gOn)
            out.writeBoolean(unknown2gOnSeq != null)
            unknown2gOnSeq?.let { out.writeLong(it) }
            for (list in listOf(cells, plmns)) {
                out.writeInt(list.size)
                for (s in list) {
                    out.writeUTF(s.key)
                    out.writeInt(s.rank)
                    out.writeInt(s.alg)
                    out.writeLong(s.seq)
                }
            }
        }
        return bytes.toByteArray()
    }

    companion object {
        private const val FORMAT = 1
        private const val MAX_CELL_BYTES = 4096

        /** The state in [bytes], or an empty state when the bytes do not parse. Never throws. */
        fun decode(bytes: ByteArray): Weaker2gCipherState = try {
            DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                require(input.readByte().toInt() == FORMAT)
                val cellSize = input.readInt()
                require(cellSize in -1..MAX_CELL_BYTES)
                val cell = if (cellSize >= 0) CellKey.ADAPTER.decode(ByteArray(cellSize).also { input.readFully(it) }) else null
                val block = input.readBoolean()
                val unknown = if (input.readBoolean()) input.readLong() else null
                val lists = List(2) { index ->
                    val size = input.readInt()
                    val max = if (index == 0) Weaker2gCipherAnalyzer.MAX_CELLS else Weaker2gCipherAnalyzer.MAX_PLMNS
                    require(size in 0..max)
                    List(size) { Strongest(input.readUTF(), input.readInt(), input.readInt(), input.readLong()) }
                }
                require(input.read() == -1)
                Weaker2gCipherState(cell, block, unknown, lists[0], lists[1])
            }
        } catch (_: Exception) {
            Weaker2gCipherState()
        }
    }
}
