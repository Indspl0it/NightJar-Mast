package dev.nightjar.mast.app.wiring.store

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.BuildConfig
import dev.nightjar.mast.store.crypto.DatabaseEncryption
import javax.inject.Singleton

/**
 * Tells the store whether to encrypt the database. The answer is a build setting
 * ([BuildConfig.DB_ENCRYPTION]): a build that is not a debug build always encrypts, and a debug build
 * encrypts only with `nightjar.debugDbEncryption=true` (see `app/build.gradle.kts`).
 */
@Module
@InstallIn(SingletonComponent::class)
object DatabaseEncryptionModule {
    @Provides
    @Singleton
    fun databaseEncryption(): DatabaseEncryption = DatabaseEncryption(BuildConfig.DB_ENCRYPTION)
}
