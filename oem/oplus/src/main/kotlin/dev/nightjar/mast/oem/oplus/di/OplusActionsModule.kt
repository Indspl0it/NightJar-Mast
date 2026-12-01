package dev.nightjar.mast.oem.oplus.di

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.core.api.action.ActionPlugin
import dev.nightjar.mast.oem.oplus.ril.OplusRilPrimitives
import dev.nightjar.mast.oem.oplus.samode.FileSaModeMemoryStore
import dev.nightjar.mast.oem.oplus.scene.IgnoreLegacyRedirectAction
import dev.nightjar.mast.oem.oplus.scene.OplusSceneSource
import dev.nightjar.mast.oem.oplus.scene.OplusScenePort
import dev.nightjar.mast.oem.oplus.scene.RilOplusScenePort
import kotlinx.coroutines.Dispatchers
import java.io.File
import javax.inject.Singleton

/**
 * The OPLUS actions that need only OEM types and the application context: the redirect skip
 * ([IgnoreLegacyRedirectAction]) and its port. The app binds the inputs that read the device
 * profile ([OplusSceneSource]) and the RIL calls ([OplusRilPrimitives]). Leaving this module out of
 * the graph removes the action and changes no core feature.
 */
@Module
@InstallIn(SingletonComponent::class)
object OplusActionsModule {
    @Provides
    @Singleton
    fun oplusScenePort(primitives: OplusRilPrimitives, source: OplusSceneSource): OplusScenePort =
        RilOplusScenePort(primitives, source)

    @Provides
    @IntoSet
    @Singleton
    fun ignoreLegacyRedirectAction(
        @ApplicationContext context: Context,
        port: OplusScenePort,
    ): ActionPlugin = IgnoreLegacyRedirectAction(
        port = port,
        // Only the path is built here; the store creates the folder at its first write.
        memory = FileSaModeMemoryStore(File(File(context.dataDir, "no_backup"), "oplus-redirect-scene.txt"), Dispatchers.IO),
    )
}
