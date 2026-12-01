package dev.nightjar.mast.store.export.pcap

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.store.export.pcap.PcapTestSupport.IMSI
import dev.nightjar.mast.store.export.pcap.PcapTestSupport.IMSI_MASKED
import dev.nightjar.mast.store.export.pcap.PcapTestSupport.hex
import dev.nightjar.mast.store.export.pcap.PcapTestSupport.toHex
import org.junit.Test

class NasIdentityMaskerTest {

    private val attach = byteArrayOf(0x07, 0x41, 0x71, 0x08) + IMSI + byteArrayOf(0x02, 0xE0.toByte(), 0xE0.toByte())

    @Test
    fun `the IMSI of an attach request is masked and the rest stays`() {
        val pdu = attach.copyOf()
        assertThat(NasIdentityMasker().maskNas(pdu, uplink = true)).isEqualTo(1)
        assertThat(pdu.toHex()).isEqualTo("07417108" + IMSI_MASKED.toHex() + "02e0e0")
    }

    @Test
    fun `an identity response with an even IMEISV keeps its type and filler`() {
        // The flag says even, but the last high nibble is a digit, not the filler: not valid.
        val noFiller = hex("3321436587092113")
        val pdu = byteArrayOf(0x07, 0x56, noFiller.size.toByte()) + noFiller
        assertThat(NasIdentityMasker().maskNas(pdu.copyOf(), uplink = true)).isEqualTo(0)

        // An even IMEISV (type 3) with the filler F in the last high nibble.
        val valid = hex("33214365870921f3")
        val pdu2 = byteArrayOf(0x07, 0x56, valid.size.toByte()) + valid
        assertThat(NasIdentityMasker().maskNas(pdu2, uplink = true)).isEqualTo(1)
        assertThat(pdu2.copyOfRange(3, pdu2.size).toHex()).isEqualTo("03000000000000f0")
    }

    @Test
    fun `the IMEISV of a security mode complete is masked`() {
        val imei = hex("4a214365870921") // 15 digits: odd, type 2.
        val pdu = byteArrayOf(0x07, 0x5E, 0x23, imei.size.toByte()) + imei
        assertThat(NasIdentityMasker().maskNas(pdu, uplink = true)).isEqualTo(1)
        assertThat(pdu.copyOfRange(4, pdu.size).toHex()).isEqualTo("0a000000000000")
    }

    @Test
    fun `a protected message is read through its security header`() {
        val pdu = byteArrayOf(0x17, 1, 2, 3, 4, 5) + attach
        assertThat(NasIdentityMasker().maskNas(pdu, uplink = true)).isEqualTo(1)
        assertThat(pdu.toHex()).doesNotContain(IMSI.toHex())
    }

    @Test
    fun `a GUTI, a downlink detach and an ESM message are not touched`() {
        val guti = byteArrayOf(0x07, 0x41, 0x71, 0x0B, 0xF6.toByte(), 0x00, 0xF1.toByte(), 0x10, 1, 2, 3, 4, 5, 6, 7)
        assertThat(NasIdentityMasker().maskNas(guti.copyOf(), uplink = true)).isEqualTo(0)
        val detachDown = byteArrayOf(0x07, 0x45, 0x01, 0x08) + IMSI
        assertThat(NasIdentityMasker().maskNas(detachDown, uplink = false)).isEqualTo(0)
        val esm = byteArrayOf(0x02, 0x41, 0x71, 0x08) + IMSI
        assertThat(NasIdentityMasker().maskNas(esm, uplink = true)).isEqualTo(0)
    }

    @Test
    fun `a length past the end or a digit above 9 is not an identity`() {
        val cut = byteArrayOf(0x07, 0x56, 0x09) + IMSI
        assertThat(NasIdentityMasker().maskNas(cut, uplink = true)).isEqualTo(0)
        val badDigit = byteArrayOf(0x07, 0x56, 0x08) + IMSI.copyOf().also { it[2] = 0xA0.toByte() }
        assertThat(NasIdentityMasker().maskNas(badDigit, uplink = true)).isEqualTo(0)
        assertThat(NasIdentityMasker().maskNas(byteArrayOf(0x07), uplink = true)).isEqualTo(0)
        assertThat(NasIdentityMasker().maskNas(byteArrayOf(), uplink = true)).isEqualTo(0)
    }

    @Test
    fun `a learned identity is masked at any bit offset in another message`() {
        for (shift in 0 until 8) {
            val masker = NasIdentityMasker()
            masker.learn(attach, uplink = true)
            val bits = "1".repeat(shift) + IMSI.joinToString("") { (it.toInt() and 0xFF).toString(2).padStart(8, '0') } + "1"
            val padded = bits.padEnd((bits.length + 7) / 8 * 8, '0')
            val rrc = ByteArray(padded.length / 8) { i -> padded.substring(i * 8, i * 8 + 8).toInt(2).toByte() }
            assertThat(masker.maskKnown(rrc)).isEqualTo(1)
            val out = rrc.joinToString("") { (it.toInt() and 0xFF).toString(2).padStart(8, '0') }
            val expected = "1".repeat(shift) + IMSI_MASKED.joinToString("") { (it.toInt() and 0xFF).toString(2).padStart(8, '0') } + "1"
            assertThat(out.substring(0, expected.length)).isEqualTo(expected)
        }
    }

    @Test
    fun `learning keeps each identity once and stops at the limit`() {
        val masker = NasIdentityMasker(maxIdentities = 1)
        masker.learn(attach, uplink = true)
        masker.learn(attach, uplink = true)
        assertThat(masker.size).isEqualTo(1)
        assertThat(masker.overflowed).isFalse()
        val other = byteArrayOf(0x07, 0x56, 0x08) + hex("0910100000000020")
        masker.learn(other, uplink = true)
        assertThat(masker.size).isEqualTo(1)
        assertThat(masker.overflowed).isTrue()
    }

    @Test
    fun `learning does not change the message`() {
        val pdu = attach.copyOf()
        NasIdentityMasker().learn(pdu, uplink = true)
        assertThat(pdu.toHex()).isEqualTo(attach.toHex())
    }
}
