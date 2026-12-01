package dev.nightjar.mast.store.crypto

import dev.nightjar.mast.store.api.EncryptedFiles
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * [EncryptedFiles] with AES-256-GCM in segments, so files of any size stream in bounded memory.
 *
 * File format:
 * - Header: the magic `NJEF`, one version byte, a 32-byte random salt.
 * - Segments: each holds up to [SEGMENT_BYTES] plaintext bytes, sealed with AES-256-GCM and a
 *   16-byte tag. The writer always ends with one final segment, which can be empty.
 *
 * The AES key of a file is HMAC-SHA256(file key, salt), so each file has its own key. The GCM
 * nonce is the segment number plus a final-segment flag. The header is the associated data of
 * every segment. A changed, reordered, removed, added or cut segment fails authentication.
 *
 * The file key comes from [fileKeySource] once and is kept only inside a [SecretKeySpec].
 *
 * Failure behaviour:
 * - File key unavailable: [sink] and [source] throw [IOException] with the [StoreKeyException]
 *   as cause. The next call tries the key again.
 * - [sink] replaces an existing file. A write that stops before close leaves a file without its
 *   final segment, which [source] rejects.
 * - Bad magic, unknown version, missing header, changed, cut or added bytes: [IOException].
 * - Use after close: [IOException]. Close twice: no effect.
 */
class AesGcmEncryptedFiles(
    private val fileKeySource: SecretSource,
    private val random: SecureRandom = SecureRandom(),
) : EncryptedFiles {

    private val fileKey: SecretKeySpec by lazy {
        val bytes = fileKeySource.read()
        try {
            SecretKeySpec(bytes, HMAC)
        } finally {
            bytes.fill(0)
        }
    }

    override fun sink(file: File): OutputStream {
        val salt = ByteArray(SALT_BYTES).also(random::nextBytes)
        val header = header(salt)
        val key = fileAesKey(salt)
        val out = FileOutputStream(file)
        return try {
            EncryptingStream(out, key, header)
        } catch (e: IOException) {
            out.close()
            throw e
        }
    }

    override fun source(file: File): InputStream {
        val input = FileInputStream(file)
        return try {
            val header = readHeader(input)
            val salt = header.copyOfRange(MAGIC.size + 1, HEADER_BYTES)
            DecryptingStream(input, fileAesKey(salt), header)
        } catch (e: IOException) {
            input.close()
            throw e
        }
    }

    private fun fileAesKey(salt: ByteArray): SecretKeySpec {
        val master = try {
            fileKey
        } catch (e: StoreKeyException) {
            throw IOException("The file key is not available", e)
        }
        val mac = Mac.getInstance(HMAC)
        mac.init(master)
        mac.update(SUBKEY_LABEL)
        val derived = mac.doFinal(salt)
        return try {
            SecretKeySpec(derived, "AES")
        } finally {
            derived.fill(0)
        }
    }

    private class EncryptingStream(
        private val out: OutputStream,
        private val key: SecretKeySpec,
        private val header: ByteArray,
    ) : OutputStream() {
        private val cipher = Cipher.getInstance(TRANSFORMATION)
        private val buffer = ByteArray(SEGMENT_BYTES)
        private var filled = 0
        private var segment = 0
        private var closed = false

        init {
            out.write(header)
        }

        override fun write(b: Int) {
            write(byteArrayOf(b.toByte()), 0, 1)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (closed) throw IOException("Stream closed")
            if (off < 0 || len < 0 || off > b.size - len) throw IndexOutOfBoundsException()
            var offset = off
            var remaining = len
            while (remaining > 0) {
                // A full buffer is sealed only when more data follows, so the final segment is
                // known at close.
                if (filled == SEGMENT_BYTES) emit(last = false)
                val count = minOf(remaining, SEGMENT_BYTES - filled)
                b.copyInto(buffer, filled, offset, offset + count)
                filled += count
                offset += count
                remaining -= count
            }
        }

        override fun flush() = out.flush()

        override fun close() {
            if (closed) return
            closed = true
            try {
                emit(last = true)
                out.flush()
            } finally {
                buffer.fill(0)
                out.close()
            }
        }

        private fun emit(last: Boolean) {
            try {
                cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, nonce(segment, last)))
                cipher.updateAAD(header)
                out.write(cipher.doFinal(buffer, 0, filled))
            } catch (e: GeneralSecurityException) {
                throw IOException("Cannot encrypt the file", e)
            }
            buffer.fill(0, 0, filled)
            filled = 0
            if (segment == Int.MAX_VALUE) throw IOException("File too large")
            segment++
        }
    }

    private class DecryptingStream(
        private val input: InputStream,
        private val key: SecretKeySpec,
        private val header: ByteArray,
    ) : InputStream() {
        private val cipher = Cipher.getInstance(TRANSFORMATION)
        private val sealed = ByteArray(SEGMENT_BYTES + TAG_BYTES)
        private var plain = ByteArray(0)
        private var position = 0
        private var segment = 0
        private var lookahead = -1
        private var finished = false
        private var closed = false

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) == -1) -1 else one[0].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (closed) throw IOException("Stream closed")
            if (off < 0 || len < 0 || off > b.size - len) throw IndexOutOfBoundsException()
            if (len == 0) return 0
            while (position == plain.size) {
                if (finished) return -1
                nextSegment()
            }
            val count = minOf(len, plain.size - position)
            plain.copyInto(b, off, position, position + count)
            position += count
            return count
        }

        override fun close() {
            if (closed) return
            closed = true
            plain.fill(0)
            input.close()
        }

        private fun nextSegment() {
            var count = 0
            if (lookahead >= 0) {
                sealed[0] = lookahead.toByte()
                lookahead = -1
                count = 1
            }
            count += readUpTo(input, sealed, count, sealed.size - count)
            val last = if (count < sealed.size) {
                true
            } else {
                lookahead = input.read()
                lookahead < 0
            }
            if (count < TAG_BYTES) throw IOException("The encrypted file is cut short")
            plain.fill(0)
            plain = try {
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, nonce(segment, last)))
                cipher.updateAAD(header)
                cipher.doFinal(sealed, 0, count)
            } catch (e: GeneralSecurityException) {
                throw IOException("The encrypted file failed authentication", e)
            }
            position = 0
            finished = last
            if (segment == Int.MAX_VALUE) throw IOException("File too large")
            segment++
        }
    }

    companion object {
        /** Plaintext bytes per segment. */
        const val SEGMENT_BYTES: Int = 64 * 1024

        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val HMAC = "HmacSHA256"
        private const val TAG_BYTES = 16
        private const val TAG_BITS = TAG_BYTES * 8
        private const val NONCE_BYTES = 12
        private const val SALT_BYTES = 32
        private const val VERSION: Byte = 1
        private val MAGIC = "NJEF".encodeToByteArray()
        private val SUBKEY_LABEL = "nightjar-mast/file-subkey".encodeToByteArray()
        private val HEADER_BYTES = MAGIC.size + 1 + SALT_BYTES

        private fun header(salt: ByteArray): ByteArray = MAGIC + byteArrayOf(VERSION) + salt

        private fun readHeader(input: InputStream): ByteArray {
            val header = ByteArray(HEADER_BYTES)
            if (readUpTo(input, header, 0, header.size) != header.size) {
                throw IOException("The encrypted file has no header")
            }
            for (i in MAGIC.indices) {
                if (header[i] != MAGIC[i]) throw IOException("Not an encrypted NightJar file")
            }
            if (header[MAGIC.size] != VERSION) throw IOException("Unknown encrypted file version")
            return header
        }

        /** Nonce: 7 zero bytes, the segment number (big-endian), then 1 for the final segment. */
        private fun nonce(segment: Int, last: Boolean): ByteArray {
            val nonce = ByteArray(NONCE_BYTES)
            nonce[7] = (segment ushr 24).toByte()
            nonce[8] = (segment ushr 16).toByte()
            nonce[9] = (segment ushr 8).toByte()
            nonce[10] = segment.toByte()
            nonce[11] = if (last) 1 else 0
            return nonce
        }

        /** Reads until [len] bytes or the end of the stream. Returns the count read. */
        private fun readUpTo(input: InputStream, b: ByteArray, off: Int, len: Int): Int {
            var total = 0
            while (total < len) {
                val n = input.read(b, off + total, len - total)
                if (n < 0) break
                total += n
            }
            return total
        }
    }
}
