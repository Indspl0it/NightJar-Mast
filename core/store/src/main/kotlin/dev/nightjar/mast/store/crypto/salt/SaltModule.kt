package dev.nightjar.mast.store.crypto.salt

import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.core.api.security.SaltProvider
import dev.nightjar.mast.store.crypto.StoreSecrets
import javax.inject.Singleton

/**
 * Binds the one [SaltProvider] of the app: the identifier hasher and the bridge client take it.
 *
 * The salt file is in device-protected storage, so the bridge client can read it before the first
 * unlock after a boot. The salt keys the identifier hashes in the store database, so while the
 * database file exists a lost or broken salt file is an error, never a silent new salt.
 *
 * The salt comes from the shared [StoreSecrets], so building the provider touches no disk and no
 * Keystore. The folder is found and the file is unwrapped at the first [SaltProvider.salt] call.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class SaltModule {
    @Binds
    abstract fun saltProvider(provider: KeystoreSaltProvider): SaltProvider

    companion object {
        @Provides
        @Singleton
        fun keystoreSaltProvider(secrets: StoreSecrets): KeystoreSaltProvider = KeystoreSaltProvider(secrets.salt)
    }
}
