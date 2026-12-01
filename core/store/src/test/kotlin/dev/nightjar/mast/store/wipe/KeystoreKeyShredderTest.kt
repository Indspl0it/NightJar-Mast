package dev.nightjar.mast.store.wipe

import dev.nightjar.mast.store.crypto.StoreKeys
import dev.nightjar.mast.store.crypto.salt.KeystoreSaltProvider
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.KeyStoreException
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class KeystoreKeyShredderTest {

    @get:Rule
    val folder = TemporaryFolder()

    /** A Keystore by alias. It records each delete. */
    private class FakeStore(vararg aliases: String) : KeystoreKeyShredder.AliasStore {
        val entries = aliases.toMutableSet()
        val deleted = mutableListOf<String>()
        var failOn: String? = null

        override fun contains(alias: String): Boolean = alias in entries

        override fun delete(alias: String) {
            if (alias == failOn) throw KeyStoreException("busy")
            deleted += alias
            entries.remove(alias)
        }
    }

    private val foreign = listOf("passkey:example.org", "other_app_key", "nj_db_kek_backup")

    @Test
    fun aFullWipeDeletesOnlyTheNightJarAliasesAndEveryForeignKeySurvives() {
        val store = FakeStore(*(StoreKeys.APP_KEYSTORE_ALIASES + foreign).toTypedArray())
        val dir = folder.newFolder()
        File(dir, StoreKeys.DATABASE_KEY_FILE).writeBytes(ByteArray(4))

        val gone = KeystoreKeyShredder(dir, StoreKeys.APP_KEYSTORE_ALIASES, store).destroyKeys()

        assertTrue(gone)
        assertEquals(foreign.toSet(), store.entries, "Only the foreign keys stay")
        assertEquals(StoreKeys.APP_KEYSTORE_ALIASES.toSet(), store.deleted.toSet())
        assertFalse(File(dir, StoreKeys.DATABASE_KEY_FILE).exists())
    }

    @Test
    fun theWrappedSaltInDeviceProtectedStorageIsDeletedToo() {
        val store = FakeStore(*StoreKeys.APP_KEYSTORE_ALIASES.toTypedArray())
        val dir = folder.newFolder()
        val deviceDir = folder.newFolder()
        val salt = File(deviceDir, KeystoreSaltProvider.SALT_FILE).apply { writeBytes(ByteArray(4)) }
        val other = File(deviceDir, "not-a-secret.bin").apply { writeBytes(ByteArray(4)) }

        val gone = KeystoreKeyShredder(dir, StoreKeys.APP_KEYSTORE_ALIASES, store, deviceDir).destroyKeys()

        assertTrue(gone)
        assertFalse(salt.exists())
        assertTrue(other.exists(), "The shredder deletes only the wrapped secrets")
    }

    @Test
    fun theNightJarAliasListNamesOnlyNightJarKeys() {
        assertEquals(listOf("nj_db_kek", "nj_export_sign", "nightjar_replay_captures"), StoreKeys.APP_KEYSTORE_ALIASES)
    }

    @Test
    fun anAliasThatCannotBeDeletedIsReportedAndTheOthersStillGo() {
        val store = FakeStore(*StoreKeys.APP_KEYSTORE_ALIASES.toTypedArray()).apply { failOn = StoreKeys.KEK_ALIAS }

        val gone = KeystoreKeyShredder(folder.newFolder(), StoreKeys.APP_KEYSTORE_ALIASES, store).destroyKeys()

        assertFalse(gone)
        assertEquals(setOf(StoreKeys.KEK_ALIAS), store.entries)
    }

    @Test
    fun missingAliasesCountAsGone() {
        val store = FakeStore("passkey:example.org")
        assertTrue(KeystoreKeyShredder(folder.newFolder(), StoreKeys.APP_KEYSTORE_ALIASES, store).destroyKeys())
        assertEquals(setOf("passkey:example.org"), store.entries)
        assertTrue(store.deleted.isEmpty())
    }
}
