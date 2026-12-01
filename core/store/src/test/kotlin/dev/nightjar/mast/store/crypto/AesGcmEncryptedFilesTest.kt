package dev.nightjar.mast.store.crypto

import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import kotlin.random.Random
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AesGcmEncryptedFilesTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val fileKey = ByteArray(32) { (it * 3).toByte() }
    private val files = AesGcmEncryptedFiles({ fileKey.copyOf() })

    private val segment = AesGcmEncryptedFiles.SEGMENT_BYTES

    private fun plaintext(size: Int): ByteArray = Random(size).nextBytes(size)

    private fun write(file: File, data: ByteArray) {
        files.sink(file).use { it.write(data) }
    }

    private fun readAll(file: File, using: AesGcmEncryptedFiles = files): ByteArray =
        using.source(file).use { it.readBytes() }

    @Test
    fun roundTripsEverySizeAroundTheSegmentBoundary() {
        for (size in listOf(0, 1, 100, segment - 1, segment, segment + 1, 3 * segment, 3 * segment + 17)) {
            val file = File(folder.root, "f$size.enc")
            val data = plaintext(size)
            write(file, data)
            assertContentEquals(data, readAll(file), "size $size")
        }
    }

    @Test
    fun smallWritesAndSingleByteReadsGiveTheSameBytes() {
        val file = File(folder.root, "small.enc")
        val data = plaintext(segment + 300)
        files.sink(file).use { out -> data.forEach { out.write(it.toInt()) } }
        val back = files.source(file).use { input ->
            generateSequence { input.read().takeIf { it >= 0 }?.toByte() }.toList().toByteArray()
        }
        assertContentEquals(data, back)
    }

    @Test
    fun plaintextIsNotOnDisk() {
        val file = File(folder.root, "secret.enc")
        val data = "NightJar plaintext that must stay secret".repeat(50).encodeToByteArray()
        write(file, data)
        val stored = file.readBytes()
        assertFalse(stored.containsRun(data.copyOfRange(0, 32)))
        assertTrue(stored.size > data.size)
    }

    @Test
    fun sameContentEncryptsDifferentlyEachTime() {
        val a = File(folder.root, "a.enc")
        val b = File(folder.root, "b.enc")
        val data = plaintext(1000)
        write(a, data)
        write(b, data)
        assertFalse(a.readBytes().contentEquals(b.readBytes()))
    }

    @Test
    fun aChangedByteFailsAuthentication() {
        val file = File(folder.root, "tamper.enc")
        write(file, plaintext(2 * segment + 5))
        val bytes = file.readBytes()
        bytes[100] = (bytes[100].toInt() xor 0x01).toByte()
        file.writeBytes(bytes)
        assertFailsWith<IOException> { readAll(file) }
    }

    @Test
    fun aFileCutAtASegmentBoundaryFailsAuthentication() {
        val file = File(folder.root, "cut.enc")
        write(file, plaintext(2 * segment + 5))
        val bytes = file.readBytes()
        val header = 4 + 1 + 32
        // Keep the header and the first sealed segment only.
        file.writeBytes(bytes.copyOfRange(0, header + segment + 16))
        assertFailsWith<IOException> { readAll(file) }
    }

    @Test
    fun appendedBytesFailAuthentication() {
        val file = File(folder.root, "append.enc")
        write(file, plaintext(segment))
        file.appendBytes(ByteArray(40))
        assertFailsWith<IOException> { readAll(file) }
    }

    @Test
    fun aHeaderOnlyFileIsRejected() {
        val file = File(folder.root, "header.enc")
        write(file, ByteArray(0))
        file.writeBytes(file.readBytes().copyOfRange(0, 4 + 1 + 32))
        assertFailsWith<IOException> { readAll(file) }
    }

    @Test
    fun aFileThatIsNotEncryptedIsRejected() {
        val file = File(folder.root, "plain.txt")
        file.writeBytes(ByteArray(200) { 'a'.code.toByte() })
        assertFailsWith<IOException> { readAll(file) }
    }

    @Test
    fun anotherFileKeyCannotRead() {
        val file = File(folder.root, "other.enc")
        write(file, plaintext(500))
        val other = AesGcmEncryptedFiles({ ByteArray(32) { 9 } })
        assertFailsWith<IOException> { readAll(file, other) }
    }

    @Test
    fun anUnknownVersionIsRejected() {
        val file = File(folder.root, "version.enc")
        write(file, plaintext(10))
        val bytes = file.readBytes()
        bytes[4] = 2
        file.writeBytes(bytes)
        assertFailsWith<IOException> { readAll(file) }
    }

    @Test
    fun sinkReplacesAnExistingFile() {
        val file = File(folder.root, "replace.enc")
        write(file, plaintext(3 * segment))
        val second = plaintext(10)
        write(file, second)
        assertContentEquals(second, readAll(file))
    }

    @Test
    fun aWriteThatStopsBeforeCloseIsRejected() {
        val file = File(folder.root, "unclosed.enc")
        val out = files.sink(file)
        out.write(plaintext(2 * segment + 10))
        // No close: the final segment is never written, as after a crash.
        assertFailsWith<IOException> { readAll(file) }
        out.close()
    }

    @Test
    fun useAfterCloseFailsAndCloseTwiceIsHarmless() {
        val file = File(folder.root, "closed.enc")
        val out = files.sink(file)
        out.write(plaintext(5))
        out.close()
        out.close()
        assertFailsWith<IOException> { out.write(1) }

        val input = files.source(file)
        input.close()
        input.close()
        assertFailsWith<IOException> { input.read() }
    }

    @Test
    fun zeroLengthWriteAndReadAreNoOps() {
        val file = File(folder.root, "zero.enc")
        files.sink(file).use { it.write(ByteArray(4), 0, 0) }
        files.source(file).use { input ->
            assertEquals(0, input.read(ByteArray(4), 0, 0))
            assertEquals(-1, input.read())
        }
    }

    @Test
    fun badBoundsAreRejected() {
        val file = File(folder.root, "bounds.enc")
        files.sink(file).use { out ->
            assertFailsWith<IndexOutOfBoundsException> { out.write(ByteArray(4), 3, 2) }
            assertFailsWith<IndexOutOfBoundsException> { out.write(ByteArray(4), -1, 1) }
        }
        files.source(file).use { input ->
            assertFailsWith<IndexOutOfBoundsException> { input.read(ByteArray(4), 2, 3) }
        }
    }

    @Test
    fun anUnavailableFileKeyFailsWithIoExceptionCreatesNoFileAndALaterCallRetries() {
        var attempts = 0
        val flaky = AesGcmEncryptedFiles({
            attempts++
            if (attempts == 1) {
                throw StoreKeyException(StoreKeyException.Reason.KEYSTORE_UNAVAILABLE, "Keystore busy")
            }
            fileKey.copyOf()
        })
        val file = File(folder.root, "flaky.enc")
        val error = assertFailsWith<IOException> { flaky.sink(file) }
        assertIs<StoreKeyException>(error.cause)
        assertFalse(file.exists())

        val data = plaintext(100)
        flaky.sink(file).use { it.write(data) }
        assertContentEquals(data, readAll(file))
    }

    @Test
    fun aMissingFileFailsWithIoException() {
        assertFailsWith<IOException> { files.source(File(folder.root, "absent.enc")) }
    }
}
