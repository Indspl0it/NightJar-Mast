package dev.nightjar.mast.store.lock

import android.content.Context
import android.os.SystemClock
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import javax.inject.Qualifier
import javax.inject.Singleton

/** Marks the long-lived scope that reads the stored lock settings. The app shell provides it. */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class AppLockScope

/** Marks the dispatcher for lock setting writes. The app shell provides it (an I/O dispatcher). */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class AppLockDispatcher

/**
 * Wires the app lock.
 *
 * The app shell must provide:
 * - an [Authenticator] that shows the system biometric prompt (it needs an Activity, so it
 *   cannot live in the store module),
 * - a [CoroutineScope] marked [AppLockScope] that lives as long as the process,
 * - a [CoroutineDispatcher] marked [AppLockDispatcher].
 *
 * The settings file sits in the no-backup directory. One instance exists per process because
 * DataStore allows only one per file.
 */
@Module
@InstallIn(SingletonComponent::class)
object AppLockModule {

    @Provides
    @Singleton
    fun appLockSettings(
        @ApplicationContext context: Context,
        @AppLockScope scope: CoroutineScope,
    ): AppLockSettings = DataStoreAppLockSettings.create(scope, context.noBackupFilesDir)

    @Provides
    @Singleton
    fun lockClock(): LockClock = LockClock { SystemClock.elapsedRealtime() }

    @Provides
    @Singleton
    fun appLockManager(
        settings: AppLockSettings,
        authenticator: Authenticator,
        clock: LockClock,
        @AppLockDispatcher ioDispatcher: CoroutineDispatcher,
        @AppLockScope scope: CoroutineScope,
    ): AppLockManager = AppLockManager(settings, authenticator, clock, ioDispatcher, scope)
}
