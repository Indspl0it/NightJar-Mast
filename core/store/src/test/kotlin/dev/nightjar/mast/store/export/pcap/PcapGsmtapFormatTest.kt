package dev.nightjar.mast.store.export.pcap

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.service.platform.ExportedRawFile
import dev.nightjar.mast.store.export.pcap.PcapTestSupport.IMSI
import dev.nightjar.mast.store.export.pcap.PcapTestSupport.bundle
import dev.nightjar.mast.store.export.pcap.PcapTestSupport.hex
import dev.nightjar.mast.store.export.pcap.PcapTestSupport.logPacket
import dev.nightjar.mast.store.export.pcap.PcapTestSupport.nasPayload
import dev.nightjar.mast.store.export.pcap.PcapTestSupport.qmdl
import dev.nightjar.mast.store.export.pcap.PcapTestSupport.rawFile
import dev.nightjar.mast.store.export.pcap.PcapTestSupport.rrcV19
import dev.nightjar.mast.store.export.pcap.PcapTestSupport.toHex
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlin.test.assertFailsWith

class PcapGsmtapFormatTest {

    private suspend fun convert(vararg files: ExportedRawFile, redact: Boolean = true, stats: PcapStats = PcapStats()): ByteArray {
        val out = ByteArrayOutputStream()
        PcapGsmtapFormat().write(bundle(*files, redact = redact), out, stats)
        return out.toByteArray()
    }

    // --- Golden files ------------------------------------------------------------------------------

    @Test
    fun `the redacted pcap matches the golden file byte for byte`() = runTest {
        val stats = PcapStats()
        val pcap = convert(rawFile("raw/slice-1.qmdl", hex(QMDL_HEX)), stats = stats)

        assertThat(pcap.toHex()).isEqualTo(PCAP_REDACTED_HEX)
        assertThat(stats.files).isEqualTo(1)
        assertThat(stats.lteRrc).isEqualTo(2L)
        assertThat(stats.lteNas).isEqualTo(2L)
        assertThat(stats.pagingRemoved).isEqualTo(1L)
        assertThat(stats.identitiesMasked).isEqualTo(2L)
        assertThat(stats.protectedNas).isEqualTo(1L)
        assertThat(stats.nrNotConverted).isEqualTo(1L)
        assertThat(stats.unknownVersion).isEqualTo(1L)
        assertThat(stats.badCrcFrames + stats.malformedFrames).isEqualTo(1L)
        assertThat(stats.truncated).isTrue()
        assertThat(stats.rrcRemovedUnmasked).isEqualTo(0L)
    }

    @Test
    fun `without redaction the pcap keeps paging and identities and matches its golden file`() = runTest {
        val stats = PcapStats()
        val pcap = convert(rawFile("raw/slice-1.qmdl", hex(QMDL_HEX)), redact = false, stats = stats)

        assertThat(pcap.toHex()).isEqualTo(PCAP_PLAIN_HEX)
        assertThat(stats.lteRrc).isEqualTo(3L)
        assertThat(stats.lteNas).isEqualTo(2L)
        assertThat(stats.pagingRemoved).isEqualTo(0L)
        assertThat(stats.identitiesMasked).isEqualTo(0L)
    }

    @Test
    fun `no IMSI digits stay in the redacted pcap`() = runTest {
        val pcap = convert(rawFile("raw/slice-1.qmdl", hex(QMDL_HEX)))
        assertThat(pcap.toHex()).doesNotContain(IMSI.toHex())
        assertThat(convert(rawFile("raw/slice-1.qmdl", hex(QMDL_HEX)), redact = false).toHex()).contains(IMSI.toHex())
    }

    // --- Files -------------------------------------------------------------------------------------

    @Test
    fun `a bundle without QMDL files gives a pcap with only the global header`() = runTest {
        val pcap = convert(rawFile("raw/notes.txt", byteArrayOf(1, 2, 3)))
        assertThat(pcap.toHex()).isEqualTo("d4c3b2a1020004000000000000000000ffff000001000000")
    }

    @Test
    fun `the QMDL suffix is matched in any letter case and files are read in bundle order`() = runTest {
        val sib = byteArrayOf(0x40, 0x12, 0x34)
        val first = qmdl(logPacket(0xB0C0, rrcV19(2, 1300, 10 shl 4, sib), 0))
        val second = qmdl(logPacket(0xB0C0, rrcV19(2, 1300, 11 shl 4, sib), 1))
        val stats = PcapStats()
        val pcap = convert(rawFile("raw/b.QMDL", second), rawFile("raw/a.qmdl", first), stats = stats)

        assertThat(stats.files).isEqualTo(2)
        assertThat(stats.lteRrc).isEqualTo(2L)
        // The frame number of the first frame is 11: the order of the bundle, not of the names.
        val firstFrameNumber = pcap.copyOfRange(24 + 16 + 42 + 8, 24 + 16 + 42 + 12).toHex()
        assertThat(firstFrameNumber).isEqualTo("0000000b")
    }

    @Test
    fun `a raw file that fails to open with a runtime error gives an IOException`() = runTest {
        val broken = ExportedRawFile("raw/x.qmdl", 1) { throw IllegalStateException("gone") }
        assertFailsWith<IOException> { convert(broken) }
    }

    @Test
    fun `an empty QMDL file gives only the header and counts the file`() = runTest {
        val stats = PcapStats()
        val pcap = convert(rawFile("raw/x.qmdl", ByteArray(0)), stats = stats)
        assertThat(pcap.size).isEqualTo(24)
        assertThat(stats.files).isEqualTo(1)
        assertThat(stats.written).isEqualTo(0L)
        assertThat(stats.truncated).isFalse()
    }

    // --- Redaction limits --------------------------------------------------------------------------

    @Test
    fun `too many identities to mask removes the RRC messages`() = runTest {
        val packets = ArrayList<ByteArray>()
        for (i in 0 until NasIdentityMasker.DEFAULT_MAX_IDENTITIES + 1) {
            // Identity responses with distinct synthetic IMSIs 00101000000xxxx.
            val identity = hex("0910100000") + byteArrayOf(((i % 10) shl 4).toByte(), ((i / 10) shl 4).toByte(), 0x10)
            packets += logPacket(0xB0ED, nasPayload(byteArrayOf(0x07, 0x56, identity.size.toByte()) + identity), i.toLong())
        }
        packets += logPacket(0xB0C0, rrcV19(9, 1300, 0, byteArrayOf(0x22, 0x33, 0x44)), 100)
        val stats = PcapStats()
        convert(rawFile("raw/x.qmdl", qmdl(*packets.toTypedArray())), stats = stats)

        assertThat(stats.rrcRemovedUnmasked).isEqualTo(1L)
        assertThat(stats.lteRrc).isEqualTo(0L)
        assertThat(stats.lteNas).isEqualTo((NasIdentityMasker.DEFAULT_MAX_IDENTITIES + 1).toLong())
        assertThat(stats.identitiesMasked).isEqualTo((NasIdentityMasker.DEFAULT_MAX_IDENTITIES + 1).toLong())
    }

    @Test
    fun `the format names a pcap file`() {
        val format = PcapGsmtapFormat()
        assertThat(format.id).isEqualTo("pcap-gsmtap/1")
        assertThat(format.mimeType).isEqualTo("application/vnd.tcpdump.pcap")
        assertThat(format.fileExtension).isEqualTo("pcap")
    }

    private companion object {
        // Made by an independent reference script from the same synthetic packets: a system
        // information block (version 2), a paging message, an uplink RRC message that carries an
        // attach request at bit offset 5, the plain attach request with the synthetic IMSI, a
        // protected NAS packet, an NR packet, an RRC packet of unknown version 5, a short downlink
        // detach request, a frame with a bad CRC and a cut frame at the end.
        val QMDL_HEX: String =
            "10001c001c00c0b03412403c338c13010209000165001405431f0203004012340cd17e100022002200c0b03412413c33" +
                "8c1301130f0001650014050000511f0500000000030040000106607e100034003400c0b03412423c338c1301130f0001" +
                "650014050000621f09000000001500283a0b884048808000000000801707000018100e8403c47e100024002400edb034" +
                "12433c338c1301010f000007417108091010000000001002e0e000030201d03e727e100018001800eab03412443c338c" +
                "1301010f00002701020304050742be0f7e10001000100021b83412453c338c130101020304e7437e10001a001a00c0b0" +
                "3412463c338c1301050900016500000000000000000046257e100012001200ecb03412473c338c1301010f000007453a" +
                "e17e100024002400ecb03412483c338c1301010f000007417108091010000000001002e0e000030201d07f4c7e100005"

        val PCAP_REDACTED_HEX: String =
            "d4c3b2a1020004000000000000000000ffff000001000000a01a026b000000003d0000003d0000000000000000000000" +
                "0000000008004500002f0000000040117cbc7f0000017f00000112791279001b000002040d0005140000000001f40500" +
                "0000401234a01a026bc40900004f0000004f0000000000000000000000000000000800450000410001000040117ca97f" +
                "0000017f00000112791279002d000002040d0045140000000001f603000000283a0b8840480000000000000017070000" +
                "18100e84a01a026ba60e00004e0000004e0000000000000000000000000000000800450000400002000040117ca97f00" +
                "00017f00000112791279002c00000204120040000000000000000000000007417108090000000000000002e0e0000302" +
                "01d0a01a026b2e2200003c0000003c00000000000000000000000000000008004500002e0003000040117cba7f000001" +
                "7f00000112791279001a0000020412000000000000000000000000000745"

        val PCAP_PLAIN_HEX: String =
            "d4c3b2a1020004000000000000000000ffff000001000000a01a026b000000003d0000003d0000000000000000000000" +
                "0000000008004500002f0000000040117cbc7f0000017f00000112791279001b000002040d0005140000000001f40500" +
                "0000401234a01a026be20400003d0000003d00000000000000000000000000000008004500002f0001000040117cbb7f" +
                "0000017f00000112791279001b000002040d0005140000000001f506000000400001a01a026bc40900004f0000004f00" +
                "00000000000000000000000000000800450000410002000040117ca87f0000017f00000112791279002d000002040d00" +
                "45140000000001f603000000283a0b884048808000000000801707000018100e84a01a026ba60e00004e0000004e0000" +
                "000000000000000000000000000800450000400003000040117ca87f0000017f00000112791279002c00000204120040" +
                "000000000000000000000007417108091010000000001002e0e000030201d0a01a026b2e2200003c0000003c00000000" +
                "000000000000000000000008004500002e0004000040117cb97f0000017f00000112791279001a000002041200000000" +
                "0000000000000000000745"
    }
}
