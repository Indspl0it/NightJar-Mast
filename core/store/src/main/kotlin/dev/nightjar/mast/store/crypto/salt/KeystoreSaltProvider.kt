package dev.nightjar.mast.store.crypto.salt

import dev.nightjar.mast.core.api.security.SaltProvider
import dev.nightjar.mast.store.crypto.SecretSource
import dev.nightjar.mast.store.crypto.StoreKeyException

/**
 * The per-install identifier salt, kept only in wrapped form.
 *
 * [source] is a wrapped secret file: on first use it creates 32 random bytes, wraps them with the
 * Android Keystore key and writes them in device-protected storage. Later reads, also after an app
 * restart, unwrap the same bytes. An app-data wipe removes the file, so the next read creates a
 * new salt.
 *
 * The salt is read once and then kept in memory for the life of the process. Each call returns a
 * new copy that the caller owns. The salt never goes to a log, an exception message or
 * [toString].
 *
 * A failure is thrown, never replaced by a default salt: [StoreKeyException] when the file cannot
 * be read or unwrapped, [IllegalStateException] when the secret has the wrong size. The next call
 * asks [source] again. In the app, [source] is the shared cached secret, which asks the Keystore
 * again only after its retry wait. The first call can wait for the Keystore, so do not call it on
 * the main thread.
 */
class KeystoreSaltProvider(private val source: SecretSource) : SaltProvider {
    private val lock = Any()
    private var cached: ByteArray? = null

    @Throws(StoreKeyException::class)
    override fun salt(): ByteArray = synchronized(lock) {
        val salt = cached ?: load().also { cached = it }
        salt.copyOf()
    }

    private fun load(): ByteArray {
        val secret = source.read()
        if (secret.size != SaltProvider.SALT_BYTES) {
            val size = secret.size
            secret.fill(0)
            throw IllegalStateException("The identifier salt has $size bytes, expected ${SaltProvider.SALT_BYTES}")
        }
        return secret
    }

    /** Never shows the salt. */
    override fun toString(): String = "KeystoreSaltProvider"

    companion object {
        /** The wrapped salt file, in the device-protected `noBackupFilesDir`. */
        const val SALT_FILE: String = "salt.key.enc"

        /** The purpose label bound into the wrapped file. */
        const val SALT_PURPOSE: String = "identifier-salt"
    }
}
