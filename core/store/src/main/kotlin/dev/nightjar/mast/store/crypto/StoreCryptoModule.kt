package dev.nightjar.mast.store.crypto

import android.content.Context
import dagger.Lazy
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.store.api.EncryptedFiles
import dev.nightjar.mast.store.api.IdentifierHasher
import dev.nightjar.mast.store.crypto.salt.SaltedData
import dev.nightjar.mast.store.db.NightJarDatabase
import java.io.File
import javax.inject.Singleton

/**
 * Provides the Keystore key, the store secrets, the database open helper and the store crypto
 * services.
 *
 * The database module binds [StoreHealthSink] to the implementation that backs
 * [dev.nightjar.mast.store.api.StoreHealth], and names the database [StoreKeys.DATABASE_NAME].
 *
 * Every consumer of a secret takes it from the one [StoreSecrets], so each secret is unwrapped at
 * most once per process. No provider here touches the disk or the Keystore: that happens at the
 * first use of a secret, on the thread that uses it.
 */
@Module
@InstallIn(SingletonComponent::class)
object StoreCryptoModule {

    @Provides
    @Singleton
    fun kekProvider(@ApplicationContext context: Context): KekProvider = AndroidKeystoreKek(context)

    @Provides
    @Singleton
    fun storeSecrets(
        @ApplicationContext context: Context,
        kek: KekProvider,
        health: StoreHealthSink,
        database: Lazy<NightJarDatabase>,
    ): StoreSecrets = StoreSecrets.create(
        context,
        kek,
        health,
        // Opening the database needs only the database key, never these secrets, so this is no
        // cycle. Each wrapped file asks these checks without holding its file lock, and the
        // database key has its own file lock, so the open (helper lock, then database key lock)
        // never waits for a thread that holds a secret file lock.
        saltedData = { SaltedData.present(database.get().openHelper.readableDatabase) },
        hashedData = { SaltedData.hashedPresent(database.get().openHelper.readableDatabase) },
    )

    @Provides
    @Singleton
    fun openHelperFactory(secrets: StoreSecrets, health: StoreHealthSink): SqlCipherOpenHelperFactory =
        SqlCipherOpenHelperFactory(secrets.databaseKey, health)

    @Provides
    @Singleton
    fun encryptedFiles(secrets: StoreSecrets): EncryptedFiles = AesGcmEncryptedFiles(secrets.fileKey)

    @Provides
    @Singleton
    fun identifierHasher(secrets: StoreSecrets): IdentifierHasher = HmacIdentifierHasher(secrets.hashSecret)

    /**
     * One wrapped file without the process cache. For tests that check the file rules; the app
     * uses [StoreSecrets].
     */
    internal fun wrappedSecret(
        context: Context,
        name: String,
        purpose: String,
        kek: KekProvider,
        health: StoreHealthSink,
    ): WrappedSecretFile = WrappedSecretFile(
        file = File(context.noBackupFilesDir, name),
        purpose = purpose,
        kek = kek,
        existingData = { databaseExists(context) },
        health = health,
    )

    /** True when the store database file exists. Checked without opening it. */
    internal fun databaseExists(context: Context): Boolean =
        context.getDatabasePath(StoreKeys.DATABASE_NAME).exists()
}
