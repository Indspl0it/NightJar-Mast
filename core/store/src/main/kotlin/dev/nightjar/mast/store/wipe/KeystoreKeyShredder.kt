package dev.nightjar.mast.store.wipe

import dev.nightjar.mast.store.crypto.StoreKeys
import dev.nightjar.mast.store.crypto.salt.KeystoreSaltProvider
import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException

/**
 * Destroys the Android Keystore keys of NightJar and the wrapped store secrets.
 *
 * It deletes only the aliases in [aliases], by name: the key that wraps the store secrets, the
 * export signing key and the replay capture key. It never lists the Keystore and never deletes
 * any other entry, because the Keystore can hold keys that are not NightJar's (for example
 * passkeys). Without the wrapping key, the wrapped database key, file key and identifier-hash
 * secret cannot be opened, so the database, the encrypted capture files and the hashes left on
 * flash are unreadable (crypto-shredding). The wrapped files are deleted too, also the wrapped
 * identifier salt in device-protected storage, so that the next start makes a new salt.
 *
 * @property secretsDir The folder of the wrapped store secrets (`noBackupFilesDir`).
 * @property aliases The NightJar aliases to delete.
 * @property keystore The Keystore, by alias. The app uses the Android Keystore.
 * @property deviceSecretsDir The folder of the wrapped identifier salt (the device-protected
 *   `noBackupFilesDir`), or null when there is none.
 */
class KeystoreKeyShredder internal constructor(
    private val secretsDir: File,
    private val aliases: List<String>,
    private val keystore: AliasStore,
    private val deviceSecretsDir: File? = null,
) : KeyShredder {

    constructor(secretsDir: File, deviceSecretsDir: File?) :
        this(secretsDir, StoreKeys.APP_KEYSTORE_ALIASES, AndroidAliasStore, deviceSecretsDir)

    override fun destroyKeys(): Boolean {
        var allGone = true
        val files = WRAPPED_FILES.map { File(secretsDir, it) } +
            listOfNotNull(deviceSecretsDir?.let { File(it, KeystoreSaltProvider.SALT_FILE) })
        for (file in files) {
            val gone = try {
                !file.exists() || file.delete()
            } catch (e: SecurityException) {
                false
            }
            if (!gone) allGone = false
        }
        return deleteOwnAliases() && allGone
    }

    private fun deleteOwnAliases(): Boolean {
        var allGone = true
        for (alias in aliases) {
            val gone = try {
                if (keystore.contains(alias)) keystore.delete(alias)
                !keystore.contains(alias)
            } catch (e: GeneralSecurityException) {
                false
            } catch (e: IOException) {
                false
            } catch (e: ProviderException) {
                false
            }
            if (!gone) allGone = false
        }
        return allGone
    }

    /** The Keystore, by alias only. It has no way to list the entries. */
    internal interface AliasStore {
        @Throws(GeneralSecurityException::class, IOException::class)
        fun contains(alias: String): Boolean

        @Throws(GeneralSecurityException::class, IOException::class)
        fun delete(alias: String)
    }

    private object AndroidAliasStore : AliasStore {
        private fun store(): KeyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

        override fun contains(alias: String): Boolean = store().containsAlias(alias)

        override fun delete(alias: String) = store().deleteEntry(alias)
    }

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        val WRAPPED_FILES = listOf(StoreKeys.DATABASE_KEY_FILE, StoreKeys.HASH_SECRET_FILE, StoreKeys.FILE_KEY_FILE)
    }
}
