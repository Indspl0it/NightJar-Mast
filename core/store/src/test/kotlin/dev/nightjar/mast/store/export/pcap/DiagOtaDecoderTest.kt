package dev.nightjar.mast.store.export.pcap

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.store.export.pcap.PcapTestSupport.UNITS
import dev.nightjar.mast.store.export.pcap.PcapTestSupport.logPacket
import dev.nightjar.mast.store.export.pcap.PcapTestSupport.nasPayload
import dev.nightjar.mast.store.export.pcap.PcapTestSupport.rrcV19
import dev.nightjar.mast.store.export.pcap.PcapTestSupport.rrcV2
import org.junit.Test

class DiagOtaDecoderTest {

    private fun message(decoded: Decoded): OtaMessage {
        assertThat(decoded).isInstanceOf(Decoded.Message::class.java)
        return (decoded as Decoded.Message).message
    }

    @Test
    fun `an LTE RRC packet of version 19 gives the channel, the EARFCN, the frame number and the message`() {
        val m = message(DiagOtaDecoder.decode(logPacket(0xB0C0, rrcV19(9, 70_000, (512 shl 4) or 5, byteArrayOf(1, 2, 3)))))
        assertThat(m.kind).isEqualTo(OtaKind.LTE_RRC)
        assertThat(m.channel).isEqualTo(LteRrcChannel.UL_DCCH)
        assertThat(m.subType).isEqualTo(3)
        assertThat(m.uplink).isTrue()
        assertThat(m.earfcn).isEqualTo(70_000L)
        assertThat(m.sfn).isEqualTo(512)
        assertThat(m.pdu.toList()).containsExactly(1.toByte(), 2.toByte(), 3.toByte()).inOrder()
    }

    @Test
    fun `the channel numbers of the old and the new layouts differ by one after MCCH`() {
        val old = message(DiagOtaDecoder.decode(logPacket(0xB0C0, rrcV2(4, 100, 0, byteArrayOf(1)))))
        val new = message(DiagOtaDecoder.decode(logPacket(0xB0C0, rrcV19(5, 100, 0, byteArrayOf(1)))))
        assertThat(old.channel).isEqualTo(LteRrcChannel.PCCH)
        assertThat(new.channel).isEqualTo(LteRrcChannel.PCCH)
        assertThat(message(DiagOtaDecoder.decode(logPacket(0xB0C0, rrcV2(8, 100, 0, byteArrayOf(1))))).channel)
            .isEqualTo(LteRrcChannel.UL_DCCH)
    }

    @Test
    fun `an unknown channel number and an unknown version are reported, not guessed`() {
        assertThat(DiagOtaDecoder.decode(logPacket(0xB0C0, rrcV19(3, 100, 0, byteArrayOf(1))))).isEqualTo(Decoded.UnknownChannel)
        assertThat(DiagOtaDecoder.decode(logPacket(0xB0C0, rrcV2(9, 100, 0, byteArrayOf(1))))).isEqualTo(Decoded.UnknownChannel)
        val v5 = rrcV2(2, 100, 0, byteArrayOf(1)).also { it[0] = 5 }
        assertThat(DiagOtaDecoder.decode(logPacket(0xB0C0, v5))).isEqualTo(Decoded.UnknownVersion)
    }

    @Test
    fun `a message length longer than the packet or zero is malformed`() {
        val long = rrcV19(2, 100, 0, byteArrayOf(1, 2)).also { it[17] = 3 }
        assertThat(DiagOtaDecoder.decode(logPacket(0xB0C0, long))).isEqualTo(Decoded.Malformed)
        val zero = rrcV19(2, 100, 0, byteArrayOf(1, 2)).also { it[17] = 0 }
        assertThat(DiagOtaDecoder.decode(logPacket(0xB0C0, zero))).isEqualTo(Decoded.Malformed)
        val cut = rrcV19(2, 100, 0, byteArrayOf()).copyOf(10)
        assertThat(DiagOtaDecoder.decode(logPacket(0xB0C0, cut))).isEqualTo(Decoded.Malformed)
    }

    @Test
    fun `an inner length outside the packet is malformed`() {
        val packet = logPacket(0xB0C0, rrcV19(2, 100, 0, byteArrayOf(1)))
        packet[4] = 0x7F
        assertThat(DiagOtaDecoder.decode(packet)).isEqualTo(Decoded.Malformed)
        val small = logPacket(0xB0C0, rrcV19(2, 100, 0, byteArrayOf(1))).also { it[4] = 4 }
        assertThat(DiagOtaDecoder.decode(small)).isEqualTo(Decoded.Malformed)
        assertThat(DiagOtaDecoder.decode(byteArrayOf(0x10, 0, 1))).isEqualTo(Decoded.Malformed)
    }

    @Test
    fun `bytes after the inner length are not part of the message`() {
        val packet = logPacket(0xB0ED, nasPayload(byteArrayOf(0x07, 0x56))) + byteArrayOf(9, 9)
        val m = message(DiagOtaDecoder.decode(packet))
        assertThat(m.pdu.toList()).containsExactly(0x07.toByte(), 0x56.toByte()).inOrder()
    }

    @Test
    fun `plain NAS packets give the direction, protected NAS and NR are reported`() {
        assertThat(message(DiagOtaDecoder.decode(logPacket(0xB0ED, nasPayload(byteArrayOf(7, 0x41))))).uplink).isTrue()
        assertThat(message(DiagOtaDecoder.decode(logPacket(0xB0E3, nasPayload(byteArrayOf(2, 1))))).uplink).isTrue()
        assertThat(message(DiagOtaDecoder.decode(logPacket(0xB0EC, nasPayload(byteArrayOf(7, 0x42))))).uplink).isFalse()
        assertThat(message(DiagOtaDecoder.decode(logPacket(0xB0E2, nasPayload(byteArrayOf(2, 1))))).kind).isEqualTo(OtaKind.LTE_NAS)
        for (code in listOf(0xB0E0, 0xB0E1, 0xB0EA, 0xB0EB)) {
            assertThat(DiagOtaDecoder.decode(logPacket(code, nasPayload(byteArrayOf(0x27))))).isEqualTo(Decoded.ProtectedNas)
        }
        assertThat(DiagOtaDecoder.decode(logPacket(0xB821, byteArrayOf(1)))).isEqualTo(Decoded.NrNotConverted)
        assertThat(DiagOtaDecoder.decode(logPacket(0xB0EC, byteArrayOf(1, 15, 0, 0)))).isEqualTo(Decoded.Malformed)
    }

    @Test
    fun `other packets are not over-the-air messages`() {
        assertThat(DiagOtaDecoder.decode(byteArrayOf())).isEqualTo(Decoded.NotOta)
        assertThat(DiagOtaDecoder.decode(byteArrayOf(0x79, 0, 0))).isEqualTo(Decoded.NotOta)
        assertThat(DiagOtaDecoder.decode(logPacket(0x1544, byteArrayOf(1)))).isEqualTo(Decoded.NotOta)
    }

    @Test
    fun `the time is GPS units of 1_25 ms less the leap seconds`() {
        assertThat(DiagOtaDecoder.unixMicros(UNITS shl 16)).isEqualTo(1_795_300_000_000_000L)
        assertThat(DiagOtaDecoder.unixMicros((UNITS shl 16) or 0xFFFF)).isEqualTo(1_795_300_000_000_000L)
        assertThat(DiagOtaDecoder.unixMicros(((UNITS + 1) shl 16))).isEqualTo(1_795_300_000_001_250L)
        assertThat(DiagOtaDecoder.unixMicros(-1L)).isGreaterThan(0L)
    }
}
