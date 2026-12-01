package dev.nightjar.mast.store.crypto.salt

import dev.nightjar.mast.core.api.security.SaltProvider
import dev.nightjar.mast.store.crypto.KekProvider
import dev.nightjar.mast.store.crypto.RecordingHealthSink
import dev.nightjar.mast.store.crypto.SecretSource
import dev.nightjar.mast.store.crypto.StoreKeyException
import dev.nightjar.mast.store.crypto.WrappedSecretFile
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.KeyStoreException
import javax.crypto.spec.SecretKeySpec
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

/** The JVM stands in for the Keystore with a software AES key. The wrap format is the same. */
class KeystoreSaltProviderTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val kek = KekProvider { SecretKeySpec(ByteArray(32) { it.toByte() }, "AES") }
    private val health = RecordingHealthSink()

    private fun file(): File = File(folder.root, KeystoreSaltProvider.SALT_FILE)

    private fun provider(dataExists: Boolean = false, key: KekProvider = kek) = KeystoreSaltProvider(
        WrappedSecretFile(
            file = file(),
            purpose = KeystoreSaltProvider.SALT_PURPOSE,
            kek = key,
            existingData = { dataExists },
            health = health,
            secretBytes = SaltProvider.SALT_BYTES,
        ),
    )

    @Test
    fun the_salt_has_32_bytes_and_each_call_gives_a_new_copy() {
        val provider = provider()
        val first = provider.salt()
        val second = provider.salt()

        assertEquals(SaltProvider.SALT_BYTES, first.size)
        assertContentEquals(first, second)
        assertNotSame(first, second)
        first.fill(0)
        assertContentEquals(second, provider.salt())
        assertFalse(second.all { it == 0.toByte() })
    }

    @Test
    fun the_same_salt_comes_back_after_a_restart() {
        val before = provider().salt()
        // A new provider over the same file stands in for a new process.
        val after = provider(dataExists = true).salt()

        assertContentEquals(before, after)
    }

    @Test
    fun an_app_data_wipe_gives_a_new_salt() {
        val before = provider().salt()
        assertTrue(file().delete())

        val after = provider(dataExists = false).salt()

        assertEquals(SaltProvider.SALT_BYTES, after.size)
        assertFalse(before.contentEquals(after))
    }

    @Test
    fun a_lost_salt_file_with_existing_data_fails_and_never_gives_a_new_salt() {
        provider().salt()
        assertTrue(file().delete())

        val error = assertFailsWith<StoreKeyException> { provider(dataExists = true).salt() }
        assertEquals(StoreKeyException.Reason.SECRET_MISSING, error.reason)
        assertFalse(file().exists())
    }

    @Test
    fun a_keystore_failure_is_thrown_and_the_next_call_tries_again() {
        var fail = true
        val flaky = KekProvider { if (fail) throw KeyStoreException("busy") else kek.kek() }
        val provider = provider(key = flaky)

        assertFailsWith<StoreKeyException> { provider.salt() }
        fail = false
        assertEquals(SaltProvider.SALT_BYTES, provider.salt().size)
    }

    @Test
    fun a_secret_of_the_wrong_size_is_refused() {
        val short = KeystoreSaltProvider(SecretSource { ByteArray(16) { 1 } })
        val error = assertFailsWith<IllegalStateException> { short.salt() }
        assertTrue(error.message.orEmpty().contains("16 bytes"))
    }

    @Test
    fun no_salt_bytes_reach_logs_or_messages() {
        val provider = provider()
        val salt = provider.salt()
        val hex = salt.joinToString("") { "%02x".format(it) }
        val upperHex = hex.uppercase()
        val decimal = salt.joinToString(", ")

        val texts = mutableListOf(provider.toString())
        provider().salt()
        assertTrue(file().delete())
        texts += assertFailsWith<StoreKeyException> { provider(dataExists = true).salt() }.message.orEmpty()
        texts += health.reports.mapNotNull { it.second?.message }

        for (text in texts) {
            assertFalse(text.contains(hex), text)
            assertFalse(text.contains(upperHex), text)
            assertFalse(text.contains(decimal), text)
        }
    }

    @Test
    fun the_file_holds_only_the_wrapped_salt() {
        val salt = provider().salt()
        val stored = file().readBytes()

        assertTrue(stored.size > salt.size)
        val asText = stored.joinToString(",")
        assertFalse(asText.contains(salt.joinToString(",")))
    }
}
