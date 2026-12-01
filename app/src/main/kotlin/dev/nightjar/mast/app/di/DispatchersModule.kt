package dev.nightjar.mast.app.di

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.service.dispatch.DefaultDispatcher
import dev.nightjar.mast.core.api.service.dispatch.IoDispatcher
import dev.nightjar.mast.store.lock.AppLockDispatcher
import dev.nightjar.mast.store.lock.AppLockScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import javax.inject.Qualifier
import javax.inject.Singleton

/** Marks the main-thread dispatcher (immediate). UI-bound shell code runs on it. */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class MainDispatcher

/**
 * Dispatchers and process-long scopes that the shell provides to other modules.
 *
 * The app lock scope lives as long as the process. A failure in one of its jobs is logged and
 * does not cancel the other jobs or crash the app. The lock manager starts locked and stays
 * locked until it reads the stored setting, so a failed read never opens the app.
 */
@Module
@InstallIn(SingletonComponent::class)
object DispatchersModule {

    @Provides
    @Singleton
    @AppLockScope
    fun appLockScope(): CoroutineScope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, error ->
            NjLog.e(TAG, "An app lock job failed.", error)
        },
    )

    @Provides
    @AppLockDispatcher
    fun appLockDispatcher(): CoroutineDispatcher = Dispatchers.IO

    @Provides
    @IoDispatcher
    fun ioDispatcher(): CoroutineDispatcher = Dispatchers.IO

    @Provides
    @DefaultDispatcher
    fun defaultDispatcher(): CoroutineDispatcher = Dispatchers.Default

    @Provides
    @MainDispatcher
    fun mainDispatcher(): CoroutineDispatcher = Dispatchers.Main.immediate

    private const val TAG = "NightJarShell"
}
