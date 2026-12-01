package dev.nightjar.mast.store.export.pcap

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.store.export.pcap.PcapTestSupport.toHex
import dev.nightjar.mast.store.export.qmdl.QmdlHdlc
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.test.assertFailsWith

class PcapPartsTest {

    // --- HDLC reader -------------------------------------------------------------------------------

    private fun readAll(bytes: ByteArray, stats: PcapStats, maxFrame: Int = HdlcPacketReader.DEFAULT_MAX_FRAME_BYTES): List<String> {
        val reader = HdlcPacketReader(ByteArrayInputStream(bytes), stats, maxFrame)
        return generateSequence { reader.next() }.map { it.toHex() }.toList()
    }

    @Test
    fun `the reader gives each packet, unescaped, and skips empty frames`() {
        val a = byteArrayOf(0x10, 0x7E, 0x7D, 0x01)
        val b = byteArrayOf(0x20, 0x21, 0x22)
        val stream = byteArrayOf(0x7E) + QmdlHdlc.frame(a) + byteArrayOf(0x7E, 0x7E) + QmdlHdlc.frame(b)
        val stats = PcapStats()
        assertThat(readAll(stream, stats)).containsExactly(a.toHex(), b.toHex()).inOrder()
        assertThat(stats.badCrcFrames + stats.malformedFrames).isEqualTo(0L)
        assertThat(stats.truncated).isFalse()
    }

    @Test
    fun `bad CRC, short and over-long frames are counted and the next frame is still read`() {
        val good = byteArrayOf(0x10, 1, 2, 3)
        val bad = QmdlHdlc.frame(good).also { it[0] = 0x11 }
        val short = byteArrayOf(0x01, 0x7E)
        val long = ByteArray(40) { 0x33 } + byteArrayOf(0x7E)
        val stats = PcapStats()
        val out = readAll(bad + short + long + QmdlHdlc.frame(good), stats, maxFrame = 16)
        assertThat(out).containsExactly(good.toHex())
        assertThat(stats.badCrcFrames).isEqualTo(1L)
        assertThat(stats.malformedFrames).isEqualTo(2L)
    }

    @Test
    fun `bytes after the last flag mark the file as cut`() {
        val stats = PcapStats()
        assertThat(readAll(QmdlHdlc.frame(byteArrayOf(0x10, 1, 2)) + byteArrayOf(5, 6), stats)).hasSize(1)
        assertThat(stats.truncated).isTrue()
        val longStats = PcapStats()
        readAll(ByteArray(40) { 1 }, longStats, maxFrame = 16)
        assertThat(longStats.truncated).isTrue()
    }

    @Test
    fun `the frame limit must be in range`() {
        assertFailsWith<IllegalArgumentException> { HdlcPacketReader(ByteArrayInputStream(ByteArray(0)), PcapStats(), 1) }
    }

    // --- Pcap writer -------------------------------------------------------------------------------

    @Test
    fun `the IPv4 checksum of a known header is right`() {
        // The classic example header: 4500 0073 0000 4000 4011 xxxx c0a8 0001 c0a8 00c7, checksum b861.
        val header = PcapTestSupport.hex("450000730000400040110000c0a80001c0a800c7")
        assertThat(GsmtapPcapWriter.ipv4Checksum(header, 0)).isEqualTo(0xB861)
    }

    @Test
    fun `an EARFCN above 14 bits is written as 0 with the uplink flag kept`() {
        val out = ByteArrayOutputStream()
        val writer = GsmtapPcapWriter(out)
        writer.writeFrame(
            OtaMessage(OtaKind.LTE_RRC, 3, true, LteRrcChannel.UL_DCCH, 70_000L, 1, 0L, byteArrayOf(1)),
        )
        val bytes = out.toByteArray()
        val arfcn = bytes.copyOfRange(16 + 42 + 4, 16 + 42 + 6).toHex()
        assertThat(arfcn).isEqualTo("4000")
    }

    @Test
    fun `the IP ID counts up per frame and a too-long message does not fit`() {
        val out = ByteArrayOutputStream()
        val writer = GsmtapPcapWriter(out)
        val m = OtaMessage(OtaKind.LTE_NAS, 0, false, null, null, 0, 0L, byteArrayOf(7, 0x42))
        writer.writeFrame(m)
        writer.writeFrame(m)
        val bytes = out.toByteArray()
        val frame = 16 + 42 + 16 + 2
        assertThat(bytes.copyOfRange(16 + 14 + 4, 16 + 14 + 6).toHex()).isEqualTo("0000")
        assertThat(bytes.copyOfRange(frame + 16 + 14 + 4, frame + 16 + 14 + 6).toHex()).isEqualTo("0001")
        val big = OtaMessage(OtaKind.LTE_NAS, 0, false, null, null, 0, 0L, ByteArray(GsmtapPcapWriter.MAX_PDU_BYTES + 1))
        assertThat(writer.fits(big)).isFalse()
        assertFailsWith<IllegalArgumentException> { writer.writeFrame(big) }
    }

    @Test
    fun `a time before 1970 is written as 0`() {
        val out = ByteArrayOutputStream()
        GsmtapPcapWriter(out).writeFrame(OtaMessage(OtaKind.LTE_NAS, 0, false, null, null, 0, -5L, byteArrayOf(7)))
        assertThat(out.toByteArray().copyOfRange(0, 8).toHex()).isEqualTo("0000000000000000")
    }

    // --- Availability ------------------------------------------------------------------------------

    @Test
    fun `only tier T2 offers the PCAP export`() {
        assertThat(PcapAvailability.forTier("T2")).isEqualTo(PcapAvailability.Available)
        assertThat(PcapAvailability.forTier(" t2 ")).isEqualTo(PcapAvailability.Available)
        assertThat(PcapAvailability.forTier("T1")).isEqualTo(PcapAvailability.Unavailable(PcapUnavailableReason.ENCRYPTED_LOGS))
        assertThat(PcapAvailability.forTier("T3")).isEqualTo(PcapAvailability.Unavailable(PcapUnavailableReason.ENCRYPTED_LOGS))
        assertThat(PcapAvailability.forTier("T4")).isEqualTo(PcapAvailability.Unavailable(PcapUnavailableReason.NO_MODEM_LOG))
        assertThat(PcapAvailability.forTier("T5")).isEqualTo(PcapAvailability.Unavailable(PcapUnavailableReason.NO_MODEM_LOG))
        assertThat(PcapAvailability.forTier(null)).isEqualTo(PcapAvailability.Unavailable(PcapUnavailableReason.TIER_UNKNOWN))
        assertThat(PcapAvailability.forTier("T9")).isEqualTo(PcapAvailability.Unavailable(PcapUnavailableReason.TIER_UNKNOWN))
    }
}
