package dev.nightjar.mast.store.crypto

import android.content.Context
import dev.nightjar.mast.core.api.security.SaltProvider
import dev.nightjar.mast.store.crypto.salt.KeystoreSaltProvider
import java.io.File

/**
 * The store secrets of the app, one [CachedSecret] each. Every consumer of a secret takes it from
 * here, so each wrapped file is unwrapped at most once per process (one Keystore operation per
 * secret), and a failure is retried on a schedule, not once per call.
 *
 * Building this object touches no disk and no Keystore. The files are found and read at the
 * first read of each secret.
 *
 * Every secret treats the store database file as the data it protects: identifier hashes are in
 * the database, and encrypted files are written only by a store that has a database. While the
 * file exists, no secret is ever replaced.
 */
class StoreSecrets(
    /** The database key. The store and the recovery salvage both use it. */
    val databaseKey: SecretSource,
    /** The key of encrypted app files. */
    val fileKey: SecretSource,
    /** The per-install secret of identifier hashes in the store. */
    val hashSecret: SecretSource,
    /** The per-install identifier salt in device-protected storage. */
    val salt: SecretSource,
) {
    companion object {
        /**
         * The production secrets over the wrapped files of [context].
         *
         * [saltedData] tells if the database holds values keyed with the identifier salt, and
         * [hashedData] if it holds values keyed with the hash secret. Each is asked only when the
         * database file exists and that secret file is missing or broken: with no such rows a new
         * secret loses nothing, so the secret is created again. This also covers a secret that was
         * first asked for after the database was made. A check that throws counts as keyed data.
         * By default every database counts as keyed data.
         */
        fun create(
            context: Context,
            kek: KekProvider,
            health: StoreHealthSink,
            saltedData: () -> Boolean = { true },
            hashedData: () -> Boolean = { true },
        ): StoreSecrets {
            val app = context.applicationContext ?: context
            val dataExists = { StoreCryptoModule.databaseExists(app) }
            val saltedDataExists = saltedDataCheck(dataExists, saltedData)
            val hashedDataExists = saltedDataCheck(dataExists, hashedData)
            fun wrapped(
                folder: () -> File,
                name: String,
                purpose: String,
                bytes: Int,
                existing: () -> Boolean = dataExists,
            ) = CachedSecret(
                LazyFileSecret {
                    WrappedSecretFile(
                        file = File(folder(), name),
                        purpose = purpose,
                        kek = kek,
                        existingData = existing,
                        health = health,
                        secretBytes = bytes,
                    )
                },
            )
            val noBackup = { app.noBackupFilesDir }
            return StoreSecrets(
                databaseKey = wrapped(noBackup, StoreKeys.DATABASE_KEY_FILE, StoreKeys.DATABASE_KEY_PURPOSE, StoreKeys.SECRET_BYTES),
                fileKey = wrapped(noBackup, StoreKeys.FILE_KEY_FILE, StoreKeys.FILE_KEY_PURPOSE, StoreKeys.SECRET_BYTES),
                hashSecret = wrapped(
                    noBackup,
                    StoreKeys.HASH_SECRET_FILE,
                    StoreKeys.HASH_SECRET_PURPOSE,
                    StoreKeys.SECRET_BYTES,
                    hashedDataExists,
                ),
                salt = wrapped(
                    { app.createDeviceProtectedStorageContext().noBackupFilesDir },
                    KeystoreSaltProvider.SALT_FILE,
                    KeystoreSaltProvider.SALT_PURPOSE,
                    SaltProvider.SALT_BYTES,
                    saltedDataExists,
                ),
            )
        }

        /**
         * The "existing data" check of a keyed-hash secret file: true when the database file exists
         * and [saltedData] finds rows keyed with the secret, or cannot tell (it throws).
         */
        internal fun saltedDataCheck(dataExists: () -> Boolean, saltedData: () -> Boolean): () -> Boolean = {
            dataExists() &&
                try {
                    saltedData()
                } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                    true
                }
        }
    }
}

/**
 * Builds the wrapped file at the first read, so finding its folder (a disk access) happens on
 * the reading thread, not when the object graph is built. A build that throws is an
 * [StoreKeyException.Reason.IO_ERROR], and the build is tried again at the next read.
 */
internal class LazyFileSecret(private val build: () -> SecretSource) : SecretSource {
    @Volatile
    private var built: SecretSource? = null

    override fun read(): ByteArray {
        val source = built ?: synchronized(this) {
            built ?: try {
                build()
            } catch (e: RuntimeException) {
                throw StoreKeyException(StoreKeyException.Reason.IO_ERROR, "Cannot find the folder of a store secret", e)
            }.also { built = it }
        }
        return source.read()
    }
}
