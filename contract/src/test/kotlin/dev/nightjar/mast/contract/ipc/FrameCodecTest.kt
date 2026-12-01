package dev.nightjar.mast.contract.ipc

import com.google.common.truth.Truth.assertThat
import nightjar.contract.v1.Frame
import nightjar.contract.v1.Goodbye
import nightjar.contract.v1.Heartbeat
import nightjar.contract.v1.Hello
import okio.ByteString.Companion.toByteString
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream

class FrameCodecTest {

    @Test
    fun writeFrameBytesPutsBigEndianLengthBeforeBody() {
        val body = ByteArray(0x010203) { (it % 251).toByte() }
        val out = ByteArrayOutputStream()

        FrameCodec.writeFrameBytes(out, body)

        val written = out.toByteArray()
        assertThat(written.size).isEqualTo(4 + body.size)
        assertThat(written.copyOfRange(0, 4)).isEqualTo(byteArrayOf(0x00, 0x01, 0x02, 0x03))
        assertThat(written.copyOfRange(4, written.size)).isEqualTo(body)
    }

    @Test
    fun roundTripReturnsSameBody() {
        val body = byteArrayOf(1, 2, 3, 4, 5)
        val out = ByteArrayOutputStream()
        FrameCodec.writeFrameBytes(out, body)

        val read = FrameCodec.readFrameBytes(ByteArrayInputStream(out.toByteArray()))

        assertThat(read).isEqualTo(body)
    }

    @Test
    fun zeroLengthFrameReadsAsEmptyArray() {
        val input = ByteArrayInputStream(byteArrayOf(0, 0, 0, 0))

        assertThat(FrameCodec.readFrameBytes(input)).isEqualTo(ByteArray(0))
        assertThat(FrameCodec.readFrameBytes(input)).isNull()
    }

    @Test
    fun emptyStreamReadsAsEndOfStream() {
        assertThat(FrameCodec.readFrameBytes(ByteArrayInputStream(ByteArray(0)))).isNull()
        assertThat(FrameCodec.readFrame(ByteArrayInputStream(ByteArray(0)))).isNull()
    }

    @Test
    fun frameOfExactlyOneMebibyteIsAccepted() {
        val body = ByteArray(IpcConstants.MAX_FRAME_BYTES) { 7 }
        val out = ByteArrayOutputStream()
        FrameCodec.writeFrameBytes(out, body)

        val read = FrameCodec.readFrameBytes(ByteArrayInputStream(out.toByteArray()))

        assertThat(read).isEqualTo(body)
    }

    @Test
    fun oversizeLengthPrefixIsRejectedBeforeBodyIsRead() {
        val tooLarge = IpcConstants.MAX_FRAME_BYTES + 1
        val stream = ByteArrayInputStream(prefix(tooLarge.toLong()) + ByteArray(16))

        val error = assertThrows(IpcProtocolException::class.java) {
            FrameCodec.readFrameBytes(stream)
        }

        assertThat(error.reason).isEqualTo(IpcProtocolException.Reason.FRAME_TOO_LARGE)
        // Only the 4 prefix bytes were consumed. No body byte was read.
        assertThat(stream.available()).isEqualTo(16)
    }

    @Test
    fun maximumUnsignedLengthPrefixIsRejectedAsOversize() {
        val stream = ByteArrayInputStream(byteArrayOf(-1, -1, -1, -1))

        val error = assertThrows(IpcProtocolException::class.java) {
            FrameCodec.readFrameBytes(stream)
        }

        assertThat(error.reason).isEqualTo(IpcProtocolException.Reason.FRAME_TOO_LARGE)
    }

    @Test
    fun oversizeBodyIsRefusedByWriterAndNothingIsWritten() {
        val out = ByteArrayOutputStream()

        val error = assertThrows(IpcProtocolException::class.java) {
            FrameCodec.writeFrameBytes(out, ByteArray(IpcConstants.MAX_FRAME_BYTES + 1))
        }

        assertThat(error.reason).isEqualTo(IpcProtocolException.Reason.FRAME_TOO_LARGE)
        assertThat(out.size()).isEqualTo(0)
    }

    @Test
    fun streamEndingInsideLengthPrefixIsTruncated() {
        val stream = ByteArrayInputStream(byteArrayOf(0, 0))

        val error = assertThrows(IpcProtocolException::class.java) {
            FrameCodec.readFrameBytes(stream)
        }

        assertThat(error.reason).isEqualTo(IpcProtocolException.Reason.TRUNCATED)
    }

    @Test
    fun streamEndingInsideBodyIsTruncated() {
        val stream = ByteArrayInputStream(prefix(10) + byteArrayOf(1, 2, 3))

        val error = assertThrows(IpcProtocolException::class.java) {
            FrameCodec.readFrameBytes(stream)
        }

        assertThat(error.reason).isEqualTo(IpcProtocolException.Reason.TRUNCATED)
    }

    @Test
    fun lastFrameTruncatedAfterCompleteFramesReadsCompleteFramesThenFails() {
        val out = ByteArrayOutputStream()
        FrameCodec.writeFrameBytes(out, byteArrayOf(9))
        val stream = ByteArrayInputStream(out.toByteArray() + prefix(5) + byteArrayOf(1))

        assertThat(FrameCodec.readFrameBytes(stream)).isEqualTo(byteArrayOf(9))
        val error = assertThrows(IpcProtocolException::class.java) {
            FrameCodec.readFrameBytes(stream)
        }
        assertThat(error.reason).isEqualTo(IpcProtocolException.Reason.TRUNCATED)
    }

    @Test
    fun multipleFramesInOneStreamReadInOrderThenEndOfStream() {
        val bodies = listOf(byteArrayOf(1), ByteArray(0), byteArrayOf(2, 3, 4), ByteArray(300) { 5 })
        val out = ByteArrayOutputStream()
        bodies.forEach { FrameCodec.writeFrameBytes(out, it) }
        val stream = ByteArrayInputStream(out.toByteArray())

        bodies.forEach { assertThat(FrameCodec.readFrameBytes(stream)).isEqualTo(it) }
        assertThat(FrameCodec.readFrameBytes(stream)).isNull()
    }

    @Test
    fun multipleFramesDeliveredOneByteAtATimeReadInOrder() {
        val bodies = listOf(byteArrayOf(1, 2), byteArrayOf(3), ByteArray(70_000) { 6 })
        val out = ByteArrayOutputStream()
        bodies.forEach { FrameCodec.writeFrameBytes(out, it) }
        val stream = OneByteInputStream(out.toByteArray())

        bodies.forEach { assertThat(FrameCodec.readFrameBytes(stream)).isEqualTo(it) }
        assertThat(FrameCodec.readFrameBytes(stream)).isNull()
    }

    @Test
    fun typedFramesRoundTripInOrder() {
        val frames = listOf(
            Frame(
                hello = Hello(
                    api_level = IpcConstants.IPC_API_LEVEL,
                    schema_minor = 0,
                    app_version = "test",
                    identifier_salt = ByteArray(IpcConstants.IDENTIFIER_SALT_BYTES).toByteString(),
                    session_nonce = byteArrayOf(1, 2, 3).toByteString(),
                ),
            ),
            Frame(heartbeat = Heartbeat(seq = 1L, sent_elapsed_ns = 5_000_000_000L)),
            Frame(goodbye = Goodbye(reason = "test")),
        )
        val out = ByteArrayOutputStream()
        frames.forEach { FrameCodec.writeFrame(out, it) }
        val stream = ByteArrayInputStream(out.toByteArray())

        frames.forEach { assertThat(FrameCodec.readFrame(stream)).isEqualTo(it) }
        assertThat(FrameCodec.readFrame(stream)).isNull()
    }

    @Test
    fun writtenTypedFrameHasLengthPrefixOfEncodedSize() {
        val frame = Frame(heartbeat = Heartbeat(seq = 7L, sent_elapsed_ns = 1L))
        val out = ByteArrayOutputStream()

        FrameCodec.writeFrame(out, frame)

        val encoded = Frame.ADAPTER.encode(frame)
        assertThat(out.toByteArray()).isEqualTo(prefix(encoded.size.toLong()) + encoded)
    }

    @Test
    fun invalidFrameBodyIsMalformed() {
        // Tag byte 0x0F: field 1 with wire type 7, which protobuf does not define.
        val stream = ByteArrayInputStream(prefix(1) + byteArrayOf(0x0F))

        val error = assertThrows(IpcProtocolException::class.java) {
            FrameCodec.readFrame(stream)
        }

        assertThat(error.reason).isEqualTo(IpcProtocolException.Reason.MALFORMED)
    }

    @Test
    fun frameBodyWithTruncatedInnerMessageIsMalformed() {
        // Field 1 (hello), length-delimited, says 5 bytes but none follow.
        val error = assertThrows(IpcProtocolException::class.java) {
            FrameCodec.decodeFrame(byteArrayOf(0x0A, 0x05))
        }

        assertThat(error.reason).isEqualTo(IpcProtocolException.Reason.MALFORMED)
    }

    @Test
    fun protocolExceptionIsAnIoException() {
        val error: Throwable =
            IpcProtocolException(IpcProtocolException.Reason.TRUNCATED, "test")

        assertThat(error).isInstanceOf(IOException::class.java)
    }

    private fun prefix(length: Long): ByteArray = byteArrayOf(
        (length ushr 24).toByte(),
        (length ushr 16).toByte(),
        (length ushr 8).toByte(),
        length.toByte(),
    )

    /** Gives at most one byte for each read call, as a slow socket can. */
    private class OneByteInputStream(bytes: ByteArray) : InputStream() {
        private val delegate = ByteArrayInputStream(bytes)

        override fun read(): Int = delegate.read()

        override fun read(b: ByteArray, off: Int, len: Int): Int =
            if (len == 0) 0 else delegate.read(b, off, 1)
    }
}
