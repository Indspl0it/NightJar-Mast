package dev.nightjar.mast.enforcement.actions.apply_now_restart

import android.content.Context
import dagger.BindsOptionalOf
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.core.api.action.ActionPlugin
import dev.nightjar.mast.core.api.service.control.RestartActions
import dev.nightjar.mast.enforcement.actions.support.ActionFiles
import dev.nightjar.mast.enforcement.actions.support.JsonActionMemoryStore
import kotlinx.coroutines.Dispatchers
import java.util.Optional
import javax.inject.Singleton

/**
 * Adds the apply-now restart action to the action plug-ins. The [RestartActions] come from the
 * app; without them the action refuses every restart.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class ApplyNowRestartModule {
    @BindsOptionalOf
    abstract fun restartActions(): RestartActions

    companion object {
        @Provides
        @IntoSet
        @Singleton
        fun applyNowRestart(
            @ApplicationContext context: Context,
            restarts: Optional<RestartActions>,
        ): ActionPlugin = ApplyNowRestartAction(
            restarts = restarts.orElse(null),
            memory = JsonActionMemoryStore(
                file = ActionFiles.file(context, "apply-now-restart.json"),
                serializer = RestartMemory.serializer(),
                empty = RestartMemory(),
                io = Dispatchers.IO,
                tag = "NjRestartMemory",
            ),
        )
    }
}
