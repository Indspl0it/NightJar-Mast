package dev.nightjar.mast.store.export.pcap

import java.io.OutputStream

/**
 * Writes a classic pcap file (LINKTYPE_ETHERNET) with one GSMTAP-over-UDP frame for each message.
 *
 * - The global header is little-endian, version 2.4, microsecond times, snap length 65535.
 * - Each frame is Ethernet (zero addresses, IPv4), IPv4 from 127.0.0.1 to 127.0.0.1 with a
 *   computed header checksum and an ID that counts up from 0, UDP from and to port 4729 with no
 *   checksum (allowed for IPv4), then the 16-byte GSMTAP version 2 header and the message.
 * - GSMTAP numbers are big-endian. The ARFCN field has the uplink flag (0x4000). An EARFCN that does
 *   not fit its 14 bits is written as 0.
 *
 * The output depends only on the messages, so the same input gives the same bytes.
 * The writer does not close [sink].
 */
internal class GsmtapPcapWriter(private val sink: OutputStream) {
    private var ipId = 0

    /** Writes the global header. Call it one time, before the first frame. */
    fun writeHeader() {
        val out = ByteArray(GLOBAL_HEADER_BYTES)
        putLe32(out, 0, PCAP_MAGIC)
        putLe16(out, 4, PCAP_VERSION_MAJOR)
        putLe16(out, 6, PCAP_VERSION_MINOR)
        // The time zone and the time accuracy are 0.
        putLe32(out, 16, SNAP_LENGTH.toLong())
        putLe32(out, 20, LINKTYPE_ETHERNET.toLong())
        sink.write(out)
    }

    /** True when [message] fits one frame. */
    fun fits(message: OtaMessage): Boolean = message.pdu.size <= MAX_PDU_BYTES

    /** Writes one frame for [message]. Check [fits] first. */
    fun writeFrame(message: OtaMessage) {
        require(fits(message)) { "The message is too long for one frame." }
        val pdu = message.pdu
        val gsmtapLength = GSMTAP_HEADER_BYTES + pdu.size
        val udpLength = UDP_HEADER_BYTES + gsmtapLength
        val ipLength = IPV4_HEADER_BYTES + udpLength
        val frameLength = ETHERNET_HEADER_BYTES + ipLength
        val frame = ByteArray(frameLength)

        // Ethernet: destination and source addresses are 0, then the IPv4 type.
        putBe16(frame, 12, ETHERTYPE_IPV4)

        val ip = ETHERNET_HEADER_BYTES
        frame[ip] = IPV4_VERSION_IHL.toByte()
        putBe16(frame, ip + 2, ipLength)
        putBe16(frame, ip + 4, ipId)
        ipId = (ipId + 1) and U16_MASK
        frame[ip + 8] = IPV4_TTL.toByte()
        frame[ip + 9] = IP_PROTOCOL_UDP.toByte()
        LOOPBACK.copyInto(frame, ip + 12)
        LOOPBACK.copyInto(frame, ip + 16)
        putBe16(frame, ip + 10, ipv4Checksum(frame, ip))

        val udp = ip + IPV4_HEADER_BYTES
        putBe16(frame, udp, GSMTAP_PORT)
        putBe16(frame, udp + 2, GSMTAP_PORT)
        putBe16(frame, udp + 4, udpLength)
        // The UDP checksum stays 0: no checksum.

        val g = udp + UDP_HEADER_BYTES
        frame[g] = GSMTAP_VERSION.toByte()
        frame[g + 1] = (GSMTAP_HEADER_BYTES / 4).toByte()
        frame[g + 2] = typeOf(message.kind).toByte()
        val earfcn = message.earfcn?.takeIf { it in 0..ARFCN_MASK.toLong() }?.toInt() ?: 0
        putBe16(frame, g + 4, earfcn or (if (message.uplink) ARFCN_UPLINK else 0))
        putBe32(frame, g + 8, message.sfn.toLong() and U32_MASK)
        frame[g + 12] = message.subType.toByte()
        pdu.copyInto(frame, g + GSMTAP_HEADER_BYTES)

        val record = ByteArray(RECORD_HEADER_BYTES)
        val micros = message.unixMicros.coerceAtLeast(0)
        val seconds = (micros / MICROS_PER_SECOND).coerceAtMost(U32_MASK)
        putLe32(record, 0, seconds)
        putLe32(record, 4, micros % MICROS_PER_SECOND)
        putLe32(record, 8, frameLength.toLong())
        putLe32(record, 12, frameLength.toLong())
        sink.write(record)
        sink.write(frame)
    }

    companion object {
        const val PCAP_MAGIC: Long = 0xA1B2C3D4L
        const val PCAP_VERSION_MAJOR: Int = 2
        const val PCAP_VERSION_MINOR: Int = 4
        const val SNAP_LENGTH: Int = 65_535
        const val LINKTYPE_ETHERNET: Int = 1
        const val GSMTAP_PORT: Int = 4729
        const val GSMTAP_VERSION: Int = 2
        const val GSMTAP_TYPE_LTE_RRC: Int = 0x0D
        const val GSMTAP_TYPE_LTE_NAS: Int = 0x12
        const val ARFCN_UPLINK: Int = 0x4000
        const val ARFCN_MASK: Int = 0x3FFF

        const val GLOBAL_HEADER_BYTES: Int = 24
        const val RECORD_HEADER_BYTES: Int = 16
        const val ETHERNET_HEADER_BYTES: Int = 14
        const val IPV4_HEADER_BYTES: Int = 20
        const val UDP_HEADER_BYTES: Int = 8
        const val GSMTAP_HEADER_BYTES: Int = 16

        /** The longest message that fits one frame within the snap length. */
        const val MAX_PDU_BYTES: Int =
            SNAP_LENGTH - ETHERNET_HEADER_BYTES - IPV4_HEADER_BYTES - UDP_HEADER_BYTES - GSMTAP_HEADER_BYTES

        private const val ETHERTYPE_IPV4 = 0x0800
        private const val IPV4_VERSION_IHL = 0x45
        private const val IPV4_TTL = 64
        private const val IP_PROTOCOL_UDP = 17
        private val LOOPBACK = byteArrayOf(127, 0, 0, 1)
        private const val MICROS_PER_SECOND = 1_000_000L
        private const val U16_MASK = 0xFFFF
        private const val U32_MASK = 0xFFFF_FFFFL
        private const val BYTE_MASK = 0xFF

        fun typeOf(kind: OtaKind): Int = when (kind) {
            OtaKind.LTE_RRC -> GSMTAP_TYPE_LTE_RRC
            OtaKind.LTE_NAS -> GSMTAP_TYPE_LTE_NAS
        }

        /** The IPv4 header checksum of the 20 bytes at [at], with the checksum field read as it is. */
        internal fun ipv4Checksum(bytes: ByteArray, at: Int): Int {
            var sum = 0L
            for (i in 0 until IPV4_HEADER_BYTES step 2) {
                if (i == 10) continue
                sum += ((bytes[at + i].toInt() and BYTE_MASK) shl 8) or (bytes[at + i + 1].toInt() and BYTE_MASK)
            }
            while (sum ushr 16 != 0L) sum = (sum and U16_MASK.toLong()) + (sum ushr 16)
            return sum.inv().toInt() and U16_MASK
        }

        private fun putLe16(b: ByteArray, at: Int, v: Int) {
            b[at] = (v and BYTE_MASK).toByte()
            b[at + 1] = ((v ushr 8) and BYTE_MASK).toByte()
        }

        private fun putLe32(b: ByteArray, at: Int, v: Long) {
            for (i in 0 until 4) b[at + i] = ((v ushr (8 * i)) and 0xFFL).toByte()
        }

        private fun putBe16(b: ByteArray, at: Int, v: Int) {
            b[at] = ((v ushr 8) and BYTE_MASK).toByte()
            b[at + 1] = (v and BYTE_MASK).toByte()
        }

        private fun putBe32(b: ByteArray, at: Int, v: Long) {
            for (i in 0 until 4) b[at + i] = ((v ushr (8 * (3 - i))) and 0xFFL).toByte()
        }
    }
}
