package dev.nightjar.mast.recorder.raw

import com.google.common.truth.Truth.assertThat
import nightjar.contract.v1.RawSource
import okio.Buffer
import okio.ByteString
import okio.ByteString.Companion.encodeUtf8
import okio.ByteString.Companion.toByteString
import org.junit.Assert.assertThrows
import org.junit.Test

class RawFrameCodecTest {

    @Test
    fun theCrcMatchesTheX25CheckValue() {
        assertThat(DiagHdlc.crc("123456789".encodeUtf8())).isEqualTo(0x906E)
    }

    @Test
    fun aFrameEscapesFlagAndEscapeBytesAndRoundTrips() {
        val packet = byteArrayOf(0x7E, 0x01, 0x7D, 0x02).toByteString()

        val frame = DiagHdlc.frame(packet)

        assertThat(frame[0].toInt()).isEqualTo(DiagHdlc.ESCAPE)
        assertThat(frame[1].toInt()).isEqualTo(0x5E)
        assertThat(frame[frame.size - 1].toInt()).isEqualTo(DiagHdlc.FLAG)
        assertThat(DiagHdlc.unframe(frame)).isEqualTo(packet)
    }

    @Test
    fun unframeRefusesBadInput() {
        val frame = DiagHdlc.frame(byteArrayOf(0x10, 0x20, 0x30).toByteString())
        val corrupt = frame.toByteArray().also { it[0] = 0x11 }.toByteString()

        assertThat(DiagHdlc.unframe(ByteString.EMPTY)).isNull()
        assertThat(DiagHdlc.unframe(frame.substring(0, frame.size - 1))).isNull()
        assertThat(DiagHdlc.unframe(corrupt)).isNull()
        assertThat(DiagHdlc.unframe(byteArrayOf(0x7D, 0x7E).toByteString())).isNull()
        assertThat(DiagHdlc.unframe(byteArrayOf(0x01, 0x7E).toByteString())).isNull()
        assertThat(DiagHdlc.unframe(frame.concat(frame))).isNull()
        // A flag before the frame is allowed.
        assertThat(DiagHdlc.unframe(byteArrayOf(0x7E).toByteString().concat(frame))).isNotNull()
    }

    @Test
    fun splitSkipsBadFramesAndCountsTheRest() {
        val a = DiagHdlc.frame(byteArrayOf(0x01, 0x02).toByteString())
        val b = DiagHdlc.frame(byteArrayOf(0x03).toByteString())
        val bad = byteArrayOf(0x05, 0x06, 0x07, 0x7E).toByteString()
        val stream = a.concat(bad).concat(b).concat(byteArrayOf(0x09).toByteString())

        val split = DiagHdlc.split(stream)

        assertThat(split.packets).containsExactly(byteArrayOf(0x01, 0x02).toByteString(), byteArrayOf(0x03).toByteString()).inOrder()
        assertThat(split.badFrames).isEqualTo(1)
        assertThat(split.trailingBytes).isEqualTo(1)
        assertThat(DiagHdlc.split(stream, maxPackets = 1).droppedPackets).isEqualTo(1)
    }

    @Test
    fun theClassifierReadsLogCodesAndSubsystemIds() {
        val ext = ByteArray(20).also {
            it[0] = 0x79
            it[14] = 0x34
            it[15] = 0x12
        }.toByteString()

        assertThat(RawFrameClassifier.classify(RawSource.RAW_SOURCE_F3, ext, NAS)?.logCode).isEqualTo(0x1234)
        assertThat(RawFrameClassifier.classify(RawSource.RAW_SOURCE_OTA, RawFrameCopierTest.logPacket(0xB0C0), NAS)?.logCode)
            .isEqualTo(0xB0C0)
        assertThat(RawFrameClassifier.classify(RawSource.RAW_SOURCE_F3, RawFrameCopierTest.mtrace(9), NAS)?.logCode).isEqualTo(9)
        // A short or unknown packet has no log code, and nothing fails.
        assertThat(RawFrameClassifier.classify(RawSource.RAW_SOURCE_F3, byteArrayOf(0x10).toByteString(), NAS)?.logCode).isNull()
        assertThat(RawFrameClassifier.classify(RawSource.RAW_SOURCE_F3, byteArrayOf(0x55, 0x01).toByteString(), NAS)?.logCode).isNull()
    }

    @Test
    fun unknownCasesBearIdentifiers() {
        val f3 = RawFrameCopierTest.mtrace(1)

        assertThat(RawFrameClassifier.classify(RawSource.RAW_SOURCE_F3, f3, NAS)?.identifierBearing).isFalse()
        assertThat(RawFrameClassifier.classify(RawSource.RAW_SOURCE_F3, f3, 0)?.identifierBearing).isTrue()
        assertThat(RawFrameClassifier.classify(RawSource.RAW_SOURCE_F3, f3, 99)?.identifierBearing).isTrue()
        assertThat(RawFrameClassifier.classify(RawSource.RAW_SOURCE_F3, f3, 19)?.identifierBearing).isTrue()
        assertThat(RawFrameClassifier.classify(RawSource.RAW_SOURCE_QMI_INDICATION, ByteString.EMPTY, NAS)?.identifierBearing).isTrue()
        assertThat(RawFrameClassifier.classify(RawSource.RAW_SOURCE_UNSPECIFIED, f3, NAS)).isNull()
    }

    @Test
    fun packedReferencesRoundTrip() {
        val refs = listOf(0L, 1L, 127L, 128L, 300L, Long.MAX_VALUE)

        assertThat(PackedRawRefs.decode(PackedRawRefs.encode(refs))).isEqualTo(refs)
        assertThat(PackedRawRefs.decode(null)).isEmpty()
        assertThat(PackedRawRefs.encode(emptyList())).isNull()
        assertThrows(IllegalArgumentException::class.java) { PackedRawRefs.encode(listOf(-1L)) }
    }

    @Test
    fun malformedPackedReferencesGiveNull() {
        // A varint that does not end.
        assertThat(PackedRawRefs.decode(byteArrayOf(0x81.toByte()).toByteString())).isNull()
        // A value above the largest Long (ten bytes, top bit set).
        val tooBig = ByteArray(10) { 0xFF.toByte() }.also { it[9] = 0x01 }.toByteString()
        assertThat(PackedRawRefs.decode(tooBig)).isNull()
        // More values than the limit.
        val many = Buffer().apply { repeat(PackedRawRefs.MAX_REFS + 1) { writeByte(1) } }.readByteString()
        assertThat(PackedRawRefs.decode(many)).isNull()
    }

    private companion object {
        const val NAS = 32
    }
}

/** The bytes of this string followed by the bytes of [other]. Okio has no concat on ByteString. */
private fun ByteString.concat(other: ByteString): ByteString = Buffer().write(this).write(other).readByteString()
