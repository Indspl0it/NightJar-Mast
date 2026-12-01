package dev.nightjar.mast.enforcement.actions.network_hint_policy

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.core.api.action.ActionPlugin
import dev.nightjar.mast.enforcement.mechanisms.nettype.NetworkTypeController
import dev.nightjar.mast.enforcement.mechanisms.nettype.NetworkTypeMechanism
import kotlinx.coroutines.Dispatchers
import java.io.File
import javax.inject.Singleton

/**
 * Adds the network hint policy action to the action plug-ins, with its hints. The hints file is in
 * the no-backup folder; only its path is built here, the store creates the folder on its first write.
 */
@Module
@InstallIn(SingletonComponent::class)
object NetworkHintPolicyModule {
    @Provides
    @Singleton
    fun hints(@ApplicationContext context: Context): NetworkHints =
        NetworkHints(FileHintStore(File(File(context.dataDir, "no_backup"), "network-hints.txt"), Dispatchers.IO))

    @Provides
    @IntoSet
    @Singleton
    fun action(controller: NetworkTypeController, hints: NetworkHints): ActionPlugin =
        NetworkHintPolicyAction(NetworkTypeMechanism(controller, NetworkHintPolicyAction.FEATURE), hints)
}
