package dev.nightjar.mast.store.crypto

import dev.nightjar.mast.store.api.StoreHealth
import dev.nightjar.mast.store.crypto.StoreKeyException.Reason
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.KeyStoreException
import java.security.ProviderException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.spec.SecretKeySpec
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The JVM stands in for the Keystore with a software AES key. The wrap format is the same. */
class WrappedSecretFileTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val kekA = KekProvider { SecretKeySpec(ByteArray(32) { it.toByte() }, "AES") }
    private val kekB = KekProvider { SecretKeySpec(ByteArray(32) { (it + 1).toByte() }, "AES") }

    private fun file(): File = File(folder.root, StoreKeys.DATABASE_KEY_FILE)

    private val health = RecordingHealthSink()

    private fun wrapped(
        file: File = file(),
        kek: KekProvider = kekA,
        purpose: String = StoreKeys.DATABASE_KEY_PURPOSE,
        dataExists: Boolean = false,
    ) = WrappedSecretFile(file, purpose, kek, existingData = { dataExists }, health = health)

    // First run

    @Test
    fun firstReadCreatesRandom256BitSecretAndWritesOnlyWrappedForm() {
        val file = file()
        val secret = wrapped(file).read()

        assertEquals(32, secret.size)
        assertTrue(file.exists())
        // Version byte, 12-byte IV, 32-byte ciphertext, 16-byte tag.
        val stored = file.readBytes()
        assertEquals(1 + 12 + 32 + 16, stored.size)
        assertFalse(stored.containsRun(secret), "The plaintext key must not be on disk")
        assertFalse(File(folder.root, StoreKeys.DATABASE_KEY_FILE + ".tmp").exists())
    }

    @Test
    fun missingDirectoryIsCreated() {
        val file = File(folder.root, "a/b/" + StoreKeys.DATABASE_KEY_FILE)
        wrapped(file).read()
        assertTrue(file.exists())
    }

    @Test
    fun missingFileWithoutCreateIsSecretMissingAndWritesNothing() {
        val file = file()
        val error = assertFailsWith<StoreKeyException> { wrapped(file, dataExists = true).read() }
        assertEquals(Reason.SECRET_MISSING, error.reason)
        assertFalse(file.exists())
    }

    @Test
    fun aTemporaryFileLeftByACrashIsOverwritten() {
        val file = file()
        File(folder.root, file.name + ".tmp").writeBytes(ByteArray(7) { 1 })
        val secret = wrapped(file).read()
        assertContentEquals(secret, wrapped(file, dataExists = true).read())
        assertFalse(File(folder.root, file.name + ".tmp").exists())
    }

    @Test
    fun twoInstallsGetDifferentSecrets() {
        val a = wrapped(File(folder.newFolder(), "k")).read()
        val b = wrapped(File(folder.newFolder(), "k")).read()
        assertFalse(a.contentEquals(b))
    }

    // Later runs

    @Test
    fun laterReadsReturnTheSameSecret() {
        val file = file()
        val first = wrapped(file).read()
        assertContentEquals(first, wrapped(file, dataExists = true).read())
        assertContentEquals(first, wrapped(file).read())
    }

    @Test
    fun eachReadReturnsAnArrayTheCallerCanZero() {
        val wrapped = wrapped()
        val first = wrapped.read()
        val copy = first.copyOf()
        first.fill(0)
        assertContentEquals(copy, wrapped.read())
    }

    @Test
    fun concurrentFirstReadsAgreeOnOneSecret() {
        val file = file()
        val threads = 8
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(threads)
        try {
            val results = (1..threads).map {
                pool.submit<ByteArray> {
                    start.await()
                    wrapped(file).read()
                }
            }
            start.countDown()
            val secrets = results.map { it.get(10, TimeUnit.SECONDS) }
            secrets.forEach { assertContentEquals(secrets.first(), it) }
            assertContentEquals(secrets.first(), wrapped(file, dataExists = true).read())
        } finally {
            pool.shutdownNow()
        }
    }

    // Wrong or lost key-encryption key

    @Test
    fun anotherKekWithoutCreateIsSecretInvalidAndTheFileIsKept() {
        val file = file()
        wrapped(file).read()
        val before = file.readBytes()

        val error = assertFailsWith<StoreKeyException> { wrapped(file, kekB, dataExists = true).read() }
        assertEquals(Reason.SECRET_INVALID, error.reason)
        assertContentEquals(before, file.readBytes())
    }

    @Test
    fun anUnrecoverableFileIsKeptAsideAndANewSecretIsMadeWhenCreateIsAllowed() {
        val file = file()
        val old = wrapped(file).read()
        val oldBytes = file.readBytes()
        val fresh = wrapped(file, kekB).read()
        assertFalse(old.contentEquals(fresh))
        assertContentEquals(fresh, wrapped(file, kekB, dataExists = true).read())
        // The old file is never overwritten: it is kept under a new name, byte for byte.
        val aside = folder.root.listFiles().orEmpty()
            .single { it.name.startsWith(file.name + WrappedSecretFile.INVALID_SUFFIX) }
        assertContentEquals(oldBytes, aside.readBytes())
    }

    @Test
    fun aPlainInvalidKeyErrorAtCipherStartIsKeystoreUnavailableAndKeepsTheFile() {
        // The Keystore reports a busy state ("too many operations") as an InvalidKeyException at
        // Cipher.init. A 5-byte AES key makes the JVM throw a plain InvalidKeyException the same way.
        val file = file()
        val secret = wrapped(file).read()
        val before = file.readBytes()
        val busy = KekProvider { SecretKeySpec(ByteArray(5), "AES") }

        // No existing data: an invalid file would be replaced, but a busy Keystore must not do that.
        val error = assertFailsWith<StoreKeyException> { wrapped(file, busy, dataExists = false).read() }
        assertEquals(Reason.KEYSTORE_UNAVAILABLE, error.reason)
        assertEquals(listOf(StoreHealth.State.RECOVERING), health.states())
        assertContentEquals(before, file.readBytes())
        assertEquals(1, folder.root.listFiles().orEmpty().size, "Nothing is moved aside or added")
        assertContentEquals(secret, wrapped(file, dataExists = true).read())
    }

    @Test
    fun anUnusableKekIsSecretInvalidAndKeepsTheFile() {
        val file = file()
        wrapped(file).read()
        val before = file.readBytes()
        val unusable = KekProvider { throw KekUnusableException("missing") }
        val error = assertFailsWith<StoreKeyException> { wrapped(file, unusable, dataExists = true).read() }
        assertEquals(Reason.SECRET_INVALID, error.reason)
        assertEquals(listOf(StoreHealth.State.CORRUPT), health.states())
        assertContentEquals(before, file.readBytes())
    }

    @Test
    fun onlyAnUnusableKekCountsAsAPermanentLossOnTheJvm() {
        assertTrue(WrappedSecretFile.isPermanentKeyLoss(KekUnusableException("gone")))
        assertFalse(WrappedSecretFile.isPermanentKeyLoss(java.security.InvalidKeyException("busy")))
        assertFalse(WrappedSecretFile.isPermanentKeyLoss(KeyStoreException("busy")))
    }

    // Keystore unavailable

    @Test
    fun keystoreFailureOnFirstRunIsKeystoreUnavailableAndWritesNothing() {
        val file = file()
        val down = KekProvider { throw KeyStoreException("Keystore busy") }
        val error = assertFailsWith<StoreKeyException> { wrapped(file, down).read() }
        assertEquals(Reason.KEYSTORE_UNAVAILABLE, error.reason)
        assertFalse(file.exists())
        assertFalse(File(folder.root, file.name + ".tmp").exists())
    }

    @Test
    fun keystoreFailureOnLaterRunKeepsTheFileAndARetryWorks() {
        val file = file()
        val secret = wrapped(file).read()
        val before = file.readBytes()
        val down = KekProvider { throw ProviderException("Keystore daemon gone") }

        val error = assertFailsWith<StoreKeyException> { wrapped(file, down).read() }
        assertEquals(Reason.KEYSTORE_UNAVAILABLE, error.reason)
        assertContentEquals(before, file.readBytes())
        assertContentEquals(secret, wrapped(file, dataExists = true).read())
    }

    // Damaged file

    @Test
    fun aFileWrappedForAnotherPurposeIsRejected() {
        val file = file()
        wrapped(file, purpose = StoreKeys.HASH_SECRET_PURPOSE).read()
        val error = assertFailsWith<StoreKeyException> { wrapped(file, dataExists = true).read() }
        assertEquals(Reason.SECRET_INVALID, error.reason)
    }

    @Test
    fun aChangedByteFailsAuthentication() {
        val file = file()
        wrapped(file).read()
        val bytes = file.readBytes()
        bytes[bytes.size - 1] = (bytes[bytes.size - 1].toInt() xor 1).toByte()
        file.writeBytes(bytes)
        val error = assertFailsWith<StoreKeyException> { wrapped(file, dataExists = true).read() }
        assertEquals(Reason.SECRET_INVALID, error.reason)
        assertContentEquals(bytes, file.readBytes())
    }

    @Test
    fun emptyShortLongAndWrongVersionFilesAreSecretInvalid() {
        val good = file().also { wrapped(it).read() }.readBytes()
        val wrongVersion = good.copyOf().also { it[0] = 9 }
        for (content in listOf(ByteArray(0), ByteArray(10), good + byteArrayOf(0), wrongVersion)) {
            val file = File(folder.newFolder(), "k")
            file.writeBytes(content)
            val error = assertFailsWith<StoreKeyException> { wrapped(file, dataExists = true).read() }
            assertEquals(Reason.SECRET_INVALID, error.reason, "content size ${content.size}")
        }
    }

    @Test
    fun anUnreadablePathIsIoErrorAndNothingIsReplaced() {
        // A directory at the key path cannot be read as a file or replaced by a file.
        val dir = File(folder.root, "k").also { it.mkdirs() }
        val error = assertFailsWith<StoreKeyException> { wrapped(dir).read() }
        assertEquals(Reason.IO_ERROR, error.reason)
        assertTrue(dir.isDirectory)
    }

    // Existing data and health reports

    @Test
    fun missingKeyWithExistingDataIsNeverRecreatedAndReportsCorrupt() {
        val file = file()
        val error = assertFailsWith<StoreKeyException> { wrapped(file, dataExists = true).read() }
        assertEquals(Reason.SECRET_MISSING, error.reason)
        assertTrue(error.message.orEmpty().contains("is missing, and the store holds data keyed with it"))
        assertFalse(file.exists())
        assertEquals(listOf(StoreHealth.State.CORRUPT), health.states())
        assertSame(error, health.reports.single().second)
    }

    @Test
    fun aFailingDataCheckCountsAsExistingData() {
        val file = file()
        val wrapped = WrappedSecretFile(
            file,
            StoreKeys.DATABASE_KEY_PURPOSE,
            kekA,
            existingData = { throw IllegalStateException("Cannot check") },
            health = health,
        )
        val error = assertFailsWith<StoreKeyException> { wrapped.read() }
        assertEquals(Reason.SECRET_MISSING, error.reason)
        assertFalse(file.exists())
    }

    @Test
    fun theDataCheckIsAskedOnlyWhenASecretWouldBeMade() {
        val file = file()
        wrapped(file).read()
        var checks = 0
        WrappedSecretFile(file, StoreKeys.DATABASE_KEY_PURPOSE, kekA, existingData = { checks++; true }, health = health)
            .read()
        assertEquals(0, checks)
    }

    @Test
    fun invalidSecretWithExistingDataReportsCorrupt() {
        val file = file()
        wrapped(file).read()
        assertFailsWith<StoreKeyException> { wrapped(file, kekB, dataExists = true).read() }
        assertEquals(listOf(StoreHealth.State.CORRUPT), health.states())
    }

    @Test
    fun transientFailuresReportRecovering() {
        val file = file()
        val down = KekProvider { throw KeyStoreException("Keystore busy") }
        assertFailsWith<StoreKeyException> { wrapped(file, down).read() }
        val dir = File(folder.root, "dir").also { it.mkdirs() }
        assertFailsWith<StoreKeyException> { wrapped(dir).read() }
        assertEquals(listOf(StoreHealth.State.RECOVERING, StoreHealth.State.RECOVERING), health.states())
    }

    @Test
    fun successfulReadsReportNothing() {
        val file = file()
        wrapped(file).read()
        wrapped(file, dataExists = true).read()
        assertTrue(health.reports.isEmpty())
    }

    @Test
    fun aThrowingHealthSinkDoesNotHideTheFailure() {
        val sinkError = IllegalStateException("sink broken")
        val wrapped = WrappedSecretFile(
            file(),
            StoreKeys.DATABASE_KEY_PURPOSE,
            kekA,
            existingData = { true },
            health = { _, _ -> throw sinkError },
        )
        val error = assertFailsWith<StoreKeyException> { wrapped.read() }
        assertEquals(Reason.SECRET_MISSING, error.reason)
        assertSame(sinkError, error.suppressed.single())
    }

    @Test
    fun theExceptionMessageHasNoKeyMaterial() {
        val file = file()
        val secret = wrapped(file).read()
        val hex = secret.joinToString("") { "%02x".format(it) }
        val error = assertFailsWith<StoreKeyException> { wrapped(file, kekB, dataExists = true).read() }
        assertFalse(error.message.orEmpty().contains(hex))
    }
}

/** True when [run] occurs as a contiguous run inside this array. */
internal fun ByteArray.containsRun(run: ByteArray): Boolean {
    if (run.isEmpty() || run.size > size) return false
    for (start in 0..size - run.size) {
        var match = true
        for (i in run.indices) {
            if (this[start + i] != run[i]) {
                match = false
                break
            }
        }
        if (match) return true
    }
    return false
}
