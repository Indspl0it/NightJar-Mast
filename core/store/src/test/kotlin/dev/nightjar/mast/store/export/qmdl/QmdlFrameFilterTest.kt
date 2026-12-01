package dev.nightjar.mast.store.export.qmdl

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class QmdlFrameFilterTest {

    // --- Packets -----------------------------------------------------------------------------------

    private fun logPacket(code: Int, payload: ByteArray = byteArrayOf(1, 2, 3)): ByteArray {
        val length = 12 + payload.size
        return byteArrayOf(
            0x10, 0x00,
            (length and 0xFF).toByte(), (length shr 8).toByte(),
            (length and 0xFF).toByte(), (length shr 8).toByte(),
            (code and 0xFF).toByte(), (code shr 8).toByte(),
            0, 0, 0, 0, 0, 0, 0, 0,
        ) + payload
    }

    private fun extMsg(cmd: Int, ssid: Int, text: String = "rrc.c ok"): ByteArray {
        val header = ByteArray(18)
        header[0] = cmd.toByte()
        header[14] = (ssid and 0xFF).toByte()
        header[15] = (ssid shr 8).toByte()
        return header + text.toByteArray(Charsets.US_ASCII)
    }

    private fun qmdl(vararg frames: ByteArray): ByteArray = frames.fold(ByteArray(0)) { acc, f -> acc + f }

    private fun filter(input: ByteArray, policy: QmdlFramePolicy = QmdlFramePolicy(), max: Int = QmdlFilterInputStream.DEFAULT_MAX_FRAME_BYTES): Pair<ByteArray, QmdlFilterStats> {
        val stream = QmdlFilterInputStream(ByteArrayInputStream(input), policy, maxFrameBytes = max)
        val out = stream.use { it.readBytes() }
        return out to stream.stats
    }

    /** The packets of a QMDL file, as a QMDL reader parses it. Fails on any frame that does not parse. */
    private fun parse(bytes: ByteArray): List<ByteArray> {
        val packets = ArrayList<ByteArray>()
        var start = 0
        for (i in bytes.indices) {
            if (bytes[i].toInt() and 0xFF != QmdlHdlc.FLAG) continue
            val body = bytes.copyOfRange(start, i)
            start = i + 1
            if (body.isEmpty()) continue
            val frame = QmdlHdlc.unframe(body)
            check(frame is QmdlHdlc.Unframed.Packet) { "A frame does not parse: $frame" }
            packets += frame.packet
        }
        check(start == bytes.size) { "The file ends inside a frame." }
        return packets
    }

    // --- HDLC --------------------------------------------------------------------------------------

    @Test
    fun `the CRC is CRC-16 X-25`() {
        assertThat(QmdlHdlc.crc16("123456789".toByteArray(Charsets.US_ASCII))).isEqualTo(0x906E)
    }

    @Test
    fun `a frame escapes the flag and the escape byte and parses back`() {
        val packet = byteArrayOf(0x7E, 0x01, 0x7D, 0x5E)
        val framed = QmdlHdlc.frame(packet)

        assertThat(framed.dropLast(1).none { it.toInt() and 0xFF == QmdlHdlc.FLAG }).isTrue()
        assertThat(framed.last().toInt() and 0xFF).isEqualTo(QmdlHdlc.FLAG)
        assertThat(parse(framed).single().toList()).isEqualTo(packet.toList())
    }

    @Test
    fun `a body with a bad CRC, an escape at its end or too few bytes does not parse`() {
        val framed = QmdlHdlc.frame(byteArrayOf(1, 2, 3, 4))
        val body = framed.copyOf(framed.size - 1)
        body[0] = 9

        assertThat(QmdlHdlc.unframe(body)).isEqualTo(QmdlHdlc.Unframed.BadCrc)
        assertThat(QmdlHdlc.unframe(byteArrayOf(1, 2, 0x7D))).isEqualTo(QmdlHdlc.Unframed.Malformed)
        assertThat(QmdlHdlc.unframe(byteArrayOf(1, 2))).isEqualTo(QmdlHdlc.Unframed.Malformed)
    }

    // --- Filter ------------------------------------------------------------------------------------

    @Test
    fun `identifier-bearing frames are removed and the file stays parseable`() {
        val keep1 = logPacket(0xB0C0)
        val keep2 = extMsg(QmdlFramePolicy.CMD_EXT_MSG, ssid = 9500, text = "lte_rrc_sec.c SMC ok")
        val input = qmdl(
            QmdlHdlc.frame(keep1),
            QmdlHdlc.frame(logPacket(0x1098)),
            QmdlHdlc.frame(extMsg(QmdlFramePolicy.CMD_EXT_MSG, ssid = 7, text = "MmGsDi_session.c read ok")),
            QmdlHdlc.frame(extMsg(QmdlFramePolicy.CMD_EXT_MSG_TERSE, ssid = 21)),
            QmdlHdlc.frame(byteArrayOf(QmdlFramePolicy.CMD_MTRACE.toByte()) + "x mmgsdi y".toByteArray()),
            QmdlHdlc.frame(keep2),
        )

        val (out, stats) = filter(input, QmdlFramePolicy(identifierSsids = setOf(21)))

        assertThat(parse(out).map { it.toList() }).containsExactly(keep1.toList(), keep2.toList()).inOrder()
        assertThat(stats.kept.get()).isEqualTo(2L)
        assertThat(stats.removed.get()).isEqualTo(4L)
        assertThat(stats.truncated).isFalse()
    }

    @Test
    fun `a short log or message packet counts as identifier-bearing`() {
        val policy = QmdlFramePolicy()

        assertThat(policy.identifierBearing(byteArrayOf())).isTrue()
        assertThat(policy.identifierBearing(byteArrayOf(0x10, 0, 0, 0))).isTrue()
        assertThat(policy.identifierBearing(byteArrayOf(0x79, 0, 0))).isTrue()
        assertThat(policy.identifierBearing(byteArrayOf(0x92.toByte(), 0, 0))).isTrue()
        assertThat(policy.identifierBearing(byteArrayOf(0x4B, 0x12, 0, 0))).isFalse()
    }

    @Test
    fun `bad CRC, malformed and oversize frames are removed and counted, and the rest go on`() {
        val good = logPacket(0xB0C0)
        val bad = QmdlHdlc.frame(logPacket(0xB0C1)).also { it[2] = (it[2] + 1).toByte() }
        val oversize = ByteArray(40) { 0x11 } + byteArrayOf(0x7E)
        val input = qmdl(bad, byteArrayOf(0x01, 0x7E), oversize, QmdlHdlc.frame(good))

        // The good frame body is 21 bytes; the oversize body is 40.
        val (out, stats) = filter(input, max = 32)

        assertThat(parse(out).map { it.toList() }).containsExactly(good.toList())
        assertThat(stats.badCrc.get()).isEqualTo(1L)
        assertThat(stats.malformed.get()).isEqualTo(2L)
    }

    @Test
    fun `a file that ends inside a frame loses that part and says so`() {
        val good = logPacket(0xB0C0)
        val tail = QmdlHdlc.frame(logPacket(0xB0C1)).dropLast(3).toByteArray()

        val (out, stats) = filter(qmdl(QmdlHdlc.frame(good), tail))

        assertThat(parse(out)).hasSize(1)
        assertThat(stats.truncated).isTrue()
    }

    @Test
    fun `leading and repeated flags mark no frame`() {
        val good = logPacket(0xB0C0)

        val (out, stats) = filter(byteArrayOf(0x7E, 0x7E) + QmdlHdlc.frame(good) + byteArrayOf(0x7E))

        assertThat(parse(out)).hasSize(1)
        assertThat(stats.malformed.get()).isEqualTo(0L)
    }

    @Test
    fun `an empty file gives an empty file`() {
        val (out, stats) = filter(ByteArray(0))

        assertThat(out).isEmpty()
        assertThat(stats.truncated).isFalse()
    }

    @Test
    fun `two reads of one file give the same bytes, byte by byte or in blocks`() {
        val input = qmdl(*(0 until 200).map { QmdlHdlc.frame(logPacket(0xB000 + it, ByteArray(it) { b -> (b * 7).toByte() })) }.toTypedArray())

        val blocks = filter(input).first
        val single = ByteArrayOutputStream().also { out ->
            QmdlFilterInputStream(ByteArrayInputStream(input)).use { s ->
                while (true) {
                    val b = s.read()
                    if (b < 0) break
                    out.write(b)
                }
            }
        }.toByteArray()

        assertThat(single.toList()).isEqualTo(blocks.toList())
        assertThat(parse(blocks)).hasSize(200)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `a marker must be ASCII text`() {
        QmdlFramePolicy(textMarkers = listOf("sím"))
    }
}
