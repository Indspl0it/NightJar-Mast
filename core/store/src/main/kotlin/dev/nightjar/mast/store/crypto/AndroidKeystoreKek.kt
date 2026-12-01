package dev.nightjar.mast.store.crypto

import android.content.Context
import android.content.pm.PackageManager
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/**
 * The key-encryption key in the Android Keystore: AES-256, GCM, no padding, random IV per wrap.
 *
 * The key is in StrongBox when the device has it, otherwise in the TEE. It is not bound to user
 * authentication or to an unlocked device, so background recording can open the store while the
 * screen is locked. The key material never leaves the Keystore.
 *
 * Getting the key starts no Keystore operation: there is no trial encryption. A Keystore
 * operation slot is used only by a wrap or an unwrap, and each of those is finished.
 *
 * Failure behaviour. This class deletes its own alias in one case only: the Keystore reported the
 * key as permanently invalidated ([discardInvalidated]). It never deletes or replaces an entry for
 * any other error, and it never touches another alias:
 * - Any Keystore error while the key is read (for example a busy or restarting Keystore, which
 *   the provider reports as [java.security.UnrecoverableKeyException]) is thrown as it comes.
 *   Nothing is cached, so the next call tries again. The caller maps it to "Keystore unavailable".
 * - An entry of another type under the alias: [KekUnusableException]. The entry is kept.
 * - No entry while the store database exists: [KekUnusableException]. A new key cannot unwrap
 *   the secrets of that database, and making one would hide the loss. The user must remove the
 *   data first.
 * - No entry and no database: a new key is made (see [KeystoreEntries.generate]).
 * - A key that the Keystore reports as permanently invalidated fails at unwrap time, where
 *   [WrappedSecretFile] reports it.
 *
 * @param databaseExists true when the store database file exists. Checked only before a new key
 *   would be made. A check that throws counts as true.
 */
class AndroidKeystoreKek internal constructor(
    private val entries: KeystoreEntries,
    private val databaseExists: () -> Boolean,
) : KekProvider {

    constructor(
        context: Context,
        alias: String = StoreKeys.KEK_ALIAS,
    ) : this(AndroidKeystoreEntries(context, alias), { StoreCryptoModule.databaseExists(context) })

    @Volatile
    private var cached: SecretKey? = null

    // One process-wide lock: two instances must not both generate the same alias.
    override fun kek(): SecretKey = cached ?: synchronized(KEYSTORE_LOCK) {
        cached ?: loadOrCreate().also { cached = it }
    }

    /**
     * Drops the cached key and deletes this alias, and only this alias. The type of [cause] makes
     * sure that no other error can lead here. A delete that fails is left for the next time.
     */
    override fun discardInvalidated(cause: KeyPermanentlyInvalidatedException) {
        synchronized(KEYSTORE_LOCK) {
            cached = null
            try {
                entries.deleteInvalidated()
            } catch (e: GeneralSecurityException) {
                // The invalid key stays. The next unwrap reports it again.
            } catch (e: ProviderException) {
                // Same as above.
            }
        }
    }

    private fun loadOrCreate(): SecretKey {
        // Errors are thrown as they come. A read error never leads to a delete or a new key.
        val entry = entries.read()
        if (entry is SecretKey) return entry
        if (entry != null || entries.contains()) {
            throw KekUnusableException("The Keystore entry of the store key has another type")
        }
        if (dataExists()) {
            throw KekUnusableException("The Keystore key of the existing store data is missing")
        }
        return entries.generate()
    }

    private fun dataExists(): Boolean = try {
        databaseExists()
    } catch (e: Exception) {
        true
    }

    companion object {
        const val ANDROID_KEYSTORE: String = "AndroidKeyStore"
        private val KEYSTORE_LOCK = Any()
    }
}

/**
 * The key-encryption key exists in a form that cannot be used, or is gone while data that it
 * protects exists. A retry cannot fix this. [WrappedSecretFile] reports it as a lost secret.
 */
class KekUnusableException(message: String) : GeneralSecurityException(message)

/** The Keystore entry of the key-encryption key. Each call may throw the Keystore error. */
internal interface KeystoreEntries {
    /** The entry under the alias, or null when there is none. */
    @Throws(GeneralSecurityException::class)
    fun read(): Any?

    /** True when the alias has an entry of any type. */
    @Throws(GeneralSecurityException::class)
    fun contains(): Boolean

    /** Makes a new key under the alias, which has no entry now. */
    @Throws(GeneralSecurityException::class)
    fun generate(): SecretKey

    /** Deletes the entry under the alias. Only for a key that is permanently invalidated. */
    @Throws(GeneralSecurityException::class)
    fun deleteInvalidated()
}

/** [KeystoreEntries] over the Android Keystore. */
internal class AndroidKeystoreEntries(
    private val context: Context,
    private val alias: String,
) : KeystoreEntries {

    private fun keyStore(): KeyStore = KeyStore.getInstance(AndroidKeystoreKek.ANDROID_KEYSTORE).apply { load(null) }

    override fun read(): Any? = keyStore().getKey(alias, null)

    override fun contains(): Boolean = keyStore().containsAlias(alias)

    override fun deleteInvalidated() {
        val keyStore = keyStore()
        if (keyStore.containsAlias(alias)) keyStore.deleteEntry(alias)
    }

    /**
     * StrongBox when the device reports it, otherwise the TEE. When StrongBox is reported but
     * cannot make this key, the TEE makes it under the same alias. Nothing is deleted.
     */
    override fun generate(): SecretKey {
        if (context.packageManager.hasSystemFeature(PackageManager.FEATURE_STRONGBOX_KEYSTORE)) {
            try {
                return generate(strongBox = true)
            } catch (e: ProviderException) {
                // StrongBoxUnavailableException is a ProviderException. The TEE makes the key.
            }
        }
        return generate(strongBox = false)
    }

    private fun generate(strongBox: Boolean): SecretKey {
        val spec = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setKeySize(KEY_BITS)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true)
            .setUserAuthenticationRequired(false)
            .setUnlockedDeviceRequired(false)
            .setIsStrongBoxBacked(strongBox)
            .build()
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, AndroidKeystoreKek.ANDROID_KEYSTORE)
        generator.init(spec)
        return generator.generateKey()
    }

    private companion object {
        const val KEY_BITS = 256
    }
}
