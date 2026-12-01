package dev.nightjar.mast.enforcement.actions.radio_kill_switch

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
import kotlinx.coroutines.Dispatchers
import java.util.Optional
import javax.inject.Singleton

/**
 * Adds [RadioKillSwitchAction] to the action plug-ins. The [AirplaneModePort] is optional: the app
 * binds it. Without it the action is not supported. The memory file is in the no-backup folder.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class RadioKillSwitchModule {
    @BindsOptionalOf
    abstract fun airplaneModePort(): AirplaneModePort

    companion object {
        private const val FILE = "radio-kill-switch.json"
        private const val TAG = "NjKillSwitchMemory"

        @Provides
        @IntoSet
        @Singleton
        fun action(
            @ApplicationContext context: Context,
            port: Optional<AirplaneModePort>,
        ): ActionPlugin = RadioKillSwitchAction(
            port = port.orElse(null),
            memory = JsonActionMemoryStore(
                file = ActionFiles.file(context, FILE),
                serializer = KillSwitchMemory.serializer(),
                empty = KillSwitchMemory(),
                io = Dispatchers.IO,
                tag = TAG,
            ),
        )
    }
}
