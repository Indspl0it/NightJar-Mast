package dev.nightjar.mast.app.wiring.applock

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.store.lock.AppLockManager
import dev.nightjar.mast.store.lock.AppLockSettings
import dev.nightjar.mast.store.lock.RelockDelay
import dev.nightjar.mast.ui.settings.applock.AppLockControl
import dev.nightjar.mast.ui.settings.applock.AppLockDelay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import javax.inject.Provider

/**
 * The "App lock" sheet of Settings over the lock manager that the main activity follows. The
 * switch reads the stored choice; turning the lock off asks for a fresh authentication.
 */
class ManagerAppLockControl(
    private val manager: () -> AppLockManager,
    private val settings: () -> AppLockSettings,
) : AppLockControl {

    override val enabled: Flow<Boolean>
        get() = settings().enabled.distinctUntilChanged()

    override val relockDelay: Flow<AppLockDelay>
        get() = manager().relockDelay.map(::delayOf).distinctUntilChanged()

    override suspend fun enable() = manager().enable()

    override suspend fun disable(): Boolean = manager().disable()

    override suspend fun setRelockDelay(delay: AppLockDelay) = manager().setRelockDelay(relockOf(delay))

    internal companion object {
        fun delayOf(delay: RelockDelay): AppLockDelay = when (delay) {
            RelockDelay.IMMEDIATELY -> AppLockDelay.AT_ONCE
            RelockDelay.ONE_MINUTE -> AppLockDelay.ONE_MINUTE
            RelockDelay.FIVE_MINUTES -> AppLockDelay.FIVE_MINUTES
        }

        fun relockOf(delay: AppLockDelay): RelockDelay = when (delay) {
            AppLockDelay.AT_ONCE -> RelockDelay.IMMEDIATELY
            AppLockDelay.ONE_MINUTE -> RelockDelay.ONE_MINUTE
            AppLockDelay.FIVE_MINUTES -> RelockDelay.FIVE_MINUTES
        }
    }
}

/** Binds the Settings app lock sheet to the lock manager. */
@Module
@InstallIn(SingletonComponent::class)
object AppLockControlWiringModule {
    @Provides
    fun appLockControl(manager: Provider<AppLockManager>, settings: Provider<AppLockSettings>): AppLockControl =
        ManagerAppLockControl(manager::get, settings::get)
}
