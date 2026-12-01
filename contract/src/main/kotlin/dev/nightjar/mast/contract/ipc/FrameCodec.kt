package dev.nightjar.mast.contract.ipc

import nightjar.contract.v1.Frame
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * Reads and writes protocol frames on a byte stream.
 *
 * Wire format: each frame is a 4-byte big-endian unsigned length, followed by one encoded Frame
 * of exactly that length. The length does not include the 4 prefix bytes. A length larger than
 * IpcConstants.MAX_FRAME_BYTES is a protocol error.
 *
 * Input is untrusted. The reader checks the length prefix against the hard limit before it
 * allocates a buffer. On any IpcProtocolException the caller must close the connection. The
 * codec does not close streams.
 *
 * The codec keeps no state. It is not synchronized: one reader and one writer per stream at a
 * time. The streams can be socket streams or in-memory streams.
 *
 * @since apiLevel 1
 */
public object FrameCodec {

    /**
     * Writes one frame body with its length prefix, then flushes the stream.
     *
     * @param output Stream that gets the frame.
     * @param body One encoded Frame.
     * @throws IpcProtocolException with reason FRAME_TOO_LARGE when body is larger than
     *   IpcConstants.MAX_FRAME_BYTES. The method then writes nothing.
     * @throws IOException when the stream fails.
     */
    @Throws(IOException::class)
    public fun writeFrameBytes(output: OutputStream, body: ByteArray) {
        if (body.size > IpcConstants.MAX_FRAME_BYTES) {
            throw IpcProtocolException(
                IpcProtocolException.Reason.FRAME_TOO_LARGE,
                "Frame of ${body.size} bytes is larger than ${IpcConstants.MAX_FRAME_BYTES} bytes",
            )
        }
        val size = body.size
        val prefix = byteArrayOf(
            (size ushr 24).toByte(),
            (size ushr 16).toByte(),
            (size ushr 8).toByte(),
            size.toByte(),
        )
        output.write(prefix)
        output.write(body)
        output.flush()
    }

    /**
     * Reads one frame body.
     *
     * @param input Stream that holds frames.
     * @return The frame body, or null when the stream ends exactly before a length prefix. A
     *   length of 0 gives an empty array.
     * @throws IpcProtocolException with reason FRAME_TOO_LARGE when the length prefix is larger
     *   than IpcConstants.MAX_FRAME_BYTES. The method then reads no body bytes.
     * @throws IpcProtocolException with reason TRUNCATED when the stream ends inside the length
     *   prefix or inside the body.
     * @throws IOException when the stream fails.
     */
    @Throws(IOException::class)
    public fun readFrameBytes(input: InputStream): ByteArray? {
        val prefix = ByteArray(IpcConstants.FRAME_LENGTH_PREFIX_BYTES)
        val prefixRead = readFully(input, prefix)
        if (prefixRead == 0) return null
        if (prefixRead < prefix.size) {
            throw IpcProtocolException(
                IpcProtocolException.Reason.TRUNCATED,
                "Stream ended after $prefixRead of ${prefix.size} length prefix bytes",
            )
        }
        val length = ((prefix[0].toLong() and 0xFF) shl 24) or
            ((prefix[1].toLong() and 0xFF) shl 16) or
            ((prefix[2].toLong() and 0xFF) shl 8) or
            (prefix[3].toLong() and 0xFF)
        if (length > IpcConstants.MAX_FRAME_BYTES) {
            throw IpcProtocolException(
                IpcProtocolException.Reason.FRAME_TOO_LARGE,
                "Frame length $length is larger than ${IpcConstants.MAX_FRAME_BYTES} bytes",
            )
        }
        // The check above limits length to MAX_FRAME_BYTES, so the conversion to Int is exact.
        val body = ByteArray(length.toInt())
        val bodyRead = readFully(input, body)
        if (bodyRead < body.size) {
            throw IpcProtocolException(
                IpcProtocolException.Reason.TRUNCATED,
                "Stream ended after $bodyRead of ${body.size} frame bytes",
            )
        }
        return body
    }

    /**
     * Encodes one Frame and writes it with its length prefix, then flushes the stream.
     *
     * @throws IpcProtocolException with reason FRAME_TOO_LARGE when the encoded frame is larger
     *   than IpcConstants.MAX_FRAME_BYTES. The method then writes nothing.
     * @throws IOException when the stream fails.
     */
    @Throws(IOException::class)
    public fun writeFrame(output: OutputStream, frame: Frame) {
        writeFrameBytes(output, Frame.ADAPTER.encode(frame))
    }

    /**
     * Reads and decodes one Frame.
     *
     * A Frame with a body that this contract does not know (a newer peer) decodes to a Frame with
     * no known body set. The caller decides what to do with it.
     *
     * @return The frame, or null when the stream ends exactly before a length prefix.
     * @throws IpcProtocolException with reason FRAME_TOO_LARGE or TRUNCATED as readFrameBytes
     *   throws them, or with reason MALFORMED when the body is not a valid encoded Frame.
     * @throws IOException when the stream fails.
     */
    @Throws(IOException::class)
    public fun readFrame(input: InputStream): Frame? {
        val body = readFrameBytes(input) ?: return null
        return decodeFrame(body)
    }

    /**
     * Decodes one frame body that has no length prefix.
     *
     * @throws IpcProtocolException with reason MALFORMED when the body is not a valid encoded
     *   Frame.
     */
    @Throws(IpcProtocolException::class)
    public fun decodeFrame(body: ByteArray): Frame {
        try {
            return Frame.ADAPTER.decode(body)
        } catch (e: IOException) {
            throw malformed(body.size, e)
        } catch (e: IllegalArgumentException) {
            throw malformed(body.size, e)
        } catch (e: IllegalStateException) {
            throw malformed(body.size, e)
        }
    }

    private fun malformed(size: Int, cause: Throwable): IpcProtocolException =
        IpcProtocolException(
            IpcProtocolException.Reason.MALFORMED,
            "Frame body of $size bytes is not a valid Frame",
            cause,
        )

    /**
     * Reads until buffer is full or the stream ends.
     *
     * @return The number of bytes read: buffer.size, or less when the stream ended.
     */
    private fun readFully(input: InputStream, buffer: ByteArray): Int {
        var total = 0
        while (total < buffer.size) {
            val count = input.read(buffer, total, buffer.size - total)
            if (count < 0) break
            total += count
        }
        return total
    }
}
