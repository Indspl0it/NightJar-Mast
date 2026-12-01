package dev.nightjar.mast.store.crypto

import android.security.keystore.KeyPermanentlyInvalidatedException
import org.junit.Test
import java.security.KeyStoreException
import java.security.UnrecoverableKeyException
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

/**
 * The key rules with a fake Keystore entry: no rule may delete or replace an existing entry,
 * except the delete of a key that the Keystore reports as permanently invalidated.
 */
class AndroidKeystoreKekTest {

    private class FakeEntries(var entry: Any? = null) : KeystoreEntries {
        var readError: Exception? = null
        var reads = 0
        var generated = 0
        val made: SecretKey = SecretKeySpec(ByteArray(32) { 7 }, "AES")

        override fun read(): Any? {
            reads++
            readError?.let { throw it }
            return entry
        }

        override fun contains(): Boolean = entry != null

        override fun generate(): SecretKey {
            generated++
            entry = made
            return made
        }

        var deletes = 0

        override fun deleteInvalidated() {
            deletes++
            entry = null
        }
    }

    private val existing: SecretKey = SecretKeySpec(ByteArray(32) { 1 }, "AES")

    @Test
    fun anExistingKeyIsReturnedWithoutATrialOperationAndCached() {
        val entries = FakeEntries(existing)
        val kek = AndroidKeystoreKek(entries) { true }
        assertSame(existing, kek.kek())
        assertSame(existing, kek.kek())
        assertEquals(1, entries.reads)
        assertEquals(0, entries.generated)
    }

    @Test
    fun aTransientReadErrorIsThrownAndNeverMakesANewKey() {
        // The provider wraps a busy or restarting Keystore in UnrecoverableKeyException.
        val entries = FakeEntries(existing).apply { readError = UnrecoverableKeyException("Keystore busy") }
        val kek = AndroidKeystoreKek(entries) { false }

        assertFailsWith<UnrecoverableKeyException> { kek.kek() }
        assertEquals(0, entries.generated)
        assertSame(existing, entries.entry, "The entry must not be deleted")

        // Nothing is cached after a failure: the next call reads again and gets the same key.
        entries.readError = null
        assertSame(existing, kek.kek())
        assertEquals(0, entries.generated)
    }

    @Test
    fun otherKeystoreReadErrorsAreThrownToo() {
        val entries = FakeEntries(existing).apply { readError = KeyStoreException("system error") }
        assertFailsWith<KeyStoreException> { AndroidKeystoreKek(entries) { false }.kek() }
        assertEquals(0, entries.generated)
    }

    @Test
    fun anEntryOfAnotherTypeIsUnusableAndKept() {
        val other = Any()
        val entries = FakeEntries(other)
        assertFailsWith<KekUnusableException> { AndroidKeystoreKek(entries) { false }.kek() }
        assertSame(other, entries.entry)
        assertEquals(0, entries.generated)
    }

    @Test
    fun aMissingKeyWhileTheDatabaseExistsIsUnusableAndNoKeyIsMade() {
        val entries = FakeEntries(null)
        assertFailsWith<KekUnusableException> { AndroidKeystoreKek(entries) { true }.kek() }
        assertEquals(0, entries.generated)
    }

    @Test
    fun aDatabaseCheckThatThrowsCountsAsExistingData() {
        val entries = FakeEntries(null)
        assertFailsWith<KekUnusableException> {
            AndroidKeystoreKek(entries) { throw SecurityException("no access") }.kek()
        }
        assertEquals(0, entries.generated)
    }

    @Test
    fun noReadErrorOrUnusableEntryEverDeletesTheAlias() {
        val errors = listOf(UnrecoverableKeyException("busy"), KeyStoreException("system error"))
        for (error in errors) {
            val entries = FakeEntries(existing).apply { readError = error }
            runCatching { AndroidKeystoreKek(entries) { false }.kek() }
            assertEquals(0, entries.deletes, "$error must not delete the alias")
        }
        val other = FakeEntries(Any())
        runCatching { AndroidKeystoreKek(other) { false }.kek() }
        assertEquals(0, other.deletes)
    }

    @Test
    fun onlyAPermanentlyInvalidatedKeyIsDeletedAndThenANewKeyCanBeMade() {
        val entries = FakeEntries(existing)
        val kek = AndroidKeystoreKek(entries) { false }
        assertSame(existing, kek.kek())

        kek.discardInvalidated(KeyPermanentlyInvalidatedException())

        assertEquals(1, entries.deletes)
        assertSame(entries.made, kek.kek(), "The cached invalid key is dropped")
    }

    @Test
    fun aMissingKeyWithoutDataIsMadeOnce() {
        val entries = FakeEntries(null)
        val kek = AndroidKeystoreKek(entries) { false }
        assertSame(entries.made, kek.kek())
        assertSame(entries.made, kek.kek())
        assertEquals(1, entries.generated)
    }
}
