package dev.nightjar.mast.store.crypto

import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import dev.nightjar.mast.core.api.security.NjLog
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory

/** Where the key that protects the database key is kept, as the Keystore reports it. */
enum class KeyStorageLevel {
    /** In the StrongBox secure element. */
    STRONGBOX,

    /** In the trusted execution environment (TEE) of the phone. */
    TEE,

    /** In software only. Some root modules replace the hardware key with a software key. */
    SOFTWARE,

    /** The Keystore did not say, or there is no key yet. */
    UNKNOWN,
    ;

    /** True when the key is kept in software. */
    val inSoftware: Boolean get() = this == SOFTWARE

    companion object {
        /** The level for a `KeyInfo.getSecurityLevel` value. An unlisted value gives [UNKNOWN]. */
        fun of(securityLevel: Int): KeyStorageLevel = when (securityLevel) {
            KeyProperties.SECURITY_LEVEL_STRONGBOX -> STRONGBOX
            KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT -> TEE
            KeyProperties.SECURITY_LEVEL_SOFTWARE -> SOFTWARE
            else -> UNKNOWN
        }
    }
}

/** Reads where the key of the store is kept. It never makes, changes or deletes a key. */
fun interface KeyStorageLevelReader {
    /** The level now. It never throws: a failed read gives [KeyStorageLevel.UNKNOWN]. */
    fun read(): KeyStorageLevel
}

/**
 * The source of the [KeyInfo.getSecurityLevel] value of one key.
 *
 * @return the security level, or null when the alias has no secret key.
 */
internal fun interface KeyInfoSource {
    @Throws(GeneralSecurityException::class)
    fun securityLevel(): Int?
}

/**
 * [KeyStorageLevelReader] for NightJar's own database key alias, over a [KeyInfoSource].
 *
 * Only the one alias is read. The reader never lists aliases and never touches another key.
 */
class DatabaseKeyStorageLevelReader internal constructor(
    private val source: KeyInfoSource,
) : KeyStorageLevelReader {

    constructor(alias: String = StoreKeys.KEK_ALIAS) : this(AndroidKeyInfoSource(alias))

    override fun read(): KeyStorageLevel {
        val level = try {
            source.securityLevel()?.let(KeyStorageLevel::of) ?: KeyStorageLevel.UNKNOWN
        } catch (e: GeneralSecurityException) {
            NjLog.w(TAG, "The security level of the database key could not be read: ${e.javaClass.simpleName}.")
            return KeyStorageLevel.UNKNOWN
        } catch (e: RuntimeException) {
            NjLog.w(TAG, "The security level of the database key could not be read: ${e.javaClass.simpleName}.")
            return KeyStorageLevel.UNKNOWN
        }
        NjLog.i(TAG, "The database key is kept in: ${level.name}.")
        return level
    }

    private companion object {
        const val TAG = "KeyStorageLevel"
    }
}

/** Reads the [KeyInfo] of one alias from the Android Keystore. */
internal class AndroidKeyInfoSource(private val alias: String) : KeyInfoSource {
    override fun securityLevel(): Int? {
        val store = KeyStore.getInstance(AndroidKeystoreKek.ANDROID_KEYSTORE).apply { load(null) }
        val key = store.getKey(alias, null) as? SecretKey ?: return null
        val factory = SecretKeyFactory.getInstance(key.algorithm, AndroidKeystoreKek.ANDROID_KEYSTORE)
        val info = factory.getKeySpec(key, KeyInfo::class.java) as KeyInfo
        return info.securityLevel
    }
}
