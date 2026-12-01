package dev.nightjar.mast.enforcement.actions.nv_hardening

import android.content.Context
import dagger.BindsOptionalOf
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.ElementsIntoSet
import dev.nightjar.mast.core.api.action.ActionPlugin
import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.dal.api.provider.NvStore
import dev.nightjar.mast.enforcement.runtime.TxnIdSource
import kotlinx.coroutines.Dispatchers
import java.io.File
import java.util.Optional
import javax.inject.Singleton

/**
 * Adds one [NvHardeningAction] per modem hardening feature whose mechanism is a modem setting
 * file write ([NvHardeningAction.FEATURES]) to the action plug-ins.
 *
 * The modem setting store is optional: the app binds it. The feature map is optional too: without it, or on a device whose map does not name a
 * feature, that action is not supported and plans nothing. The memory files are in the no-backup
 * folder, so they never leave the phone in a backup.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class NvHardeningModule {
    @BindsOptionalOf
    abstract fun featureMap(): NvFeatureMapSource

    companion object {
        private const val DIR = "actions"
        private const val SUB_DIR = "nv-hardening"

        @Provides
        @Singleton
        fun memory(@ApplicationContext context: Context): NvHardeningMemoryStore =
            FileNvHardeningMemoryStore(File(File(context.noBackupFilesDir, DIR), SUB_DIR), Dispatchers.IO)

        /** One instance per feature for the whole app, so one lock guards each feature. */
        @Provides
        @Singleton
        @ElementsIntoSet
        @Suppress("LongParameterList")
        fun actions(
            store: Optional<NvStore>,
            features: Optional<NvFeatureMapSource>,
            memory: NvHardeningMemoryStore,
            clock: Clock,
        ): Set<ActionPlugin> = NvHardeningAction.FEATURES.mapTo(LinkedHashSet()) { featureId ->
            NvHardeningAction(
                featureId = featureId,
                store = store.orElse(null),
                features = features.orElse(null),
                memory = memory,
                newTxn = { TxnIdSource.PROCESS.next(clock.wallMs()) },
            )
        }
    }
}
