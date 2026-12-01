package dev.nightjar.mast.enforcement.actions.supl_xtra_control

import android.content.Context
import dagger.BindsOptionalOf
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.core.api.action.ActionPlugin
import dev.nightjar.mast.enforcement.actions.support.ActionFiles
import dev.nightjar.mast.enforcement.actions.support.JsonActionMemoryStore
import dev.nightjar.mast.enforcement.mechanisms.module.ModuleOverlayPort
import kotlinx.coroutines.Dispatchers
import java.util.Optional
import javax.inject.Singleton

/**
 * Adds the SUPL action on the A-GPS setting, the XTRA overlay, the network-initiated GNSS lock and
 * the SET ID hold. The app binds the [AgpsSettingPort], the [ModuleOverlayPort], the
 * [GnssLockPort] and the [SetIdHoldPort]; a missing port leaves its part out.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class SuplAgpsModule {
    @BindsOptionalOf
    abstract fun agpsSettingPort(): AgpsSettingPort

    @BindsOptionalOf
    abstract fun moduleOverlayPort(): ModuleOverlayPort

    @BindsOptionalOf
    abstract fun gnssLockPort(): GnssLockPort

    @BindsOptionalOf
    abstract fun setIdHoldPort(): SetIdHoldPort

    companion object {
        @Provides
        @IntoSet
        @Singleton
        @Suppress("LongParameterList")
        fun suplAgps(
            @ApplicationContext context: Context,
            port: Optional<AgpsSettingPort>,
            overlay: Optional<ModuleOverlayPort>,
            niLock: Optional<GnssLockPort>,
            setId: Optional<SetIdHoldPort>,
        ): ActionPlugin = SuplAgpsAction(
            port = port.orElse(null),
            memory = JsonActionMemoryStore(
                file = ActionFiles.file(context, "supl-agps.json"),
                serializer = AgpsMemory.serializer(),
                empty = AgpsMemory(),
                io = Dispatchers.IO,
                tag = "NjSuplAgpsMemory",
            ),
            overlay = overlay.orElse(null),
            niLock = niLock.orElse(null),
            setId = setId.orElse(null),
        )
    }
}
