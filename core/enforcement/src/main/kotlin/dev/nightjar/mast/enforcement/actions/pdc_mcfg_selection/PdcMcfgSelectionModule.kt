package dev.nightjar.mast.enforcement.actions.pdc_mcfg_selection

import android.content.Context
import dagger.BindsOptionalOf
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.core.api.action.ActionPlugin
import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.dal.api.provider.extra.ModemConfigProvider
import dev.nightjar.mast.enforcement.actions.support.ActionFiles
import dev.nightjar.mast.enforcement.actions.support.JsonActionMemoryStore
import dev.nightjar.mast.enforcement.runtime.TxnIdSource
import kotlinx.coroutines.Dispatchers
import java.util.Optional
import javax.inject.Singleton

/**
 * Adds the modem configuration selection to the action plug-ins. The configuration provider comes
 * from the app; without it the action is not supported and plans nothing. The memory file is in the no-backup folder.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class PdcMcfgSelectionModule {
    @BindsOptionalOf
    abstract fun modemConfigs(): ModemConfigProvider

    companion object {
        @Provides
        @IntoSet
        @Singleton
        fun pdcMcfgSelection(
            @ApplicationContext context: Context,
            configs: Optional<ModemConfigProvider>,
            clock: Clock,
        ): ActionPlugin = PdcMcfgSelectionAction(
            configs = configs.orElse(null),
            memory = JsonActionMemoryStore(
                file = ActionFiles.file(context, "pdc-mcfg-selection.json"),
                serializer = PdcSelectionMemory.serializer(),
                empty = PdcSelectionMemory(),
                io = Dispatchers.IO,
                tag = "NjPdcSelectionMemory",
            ),
            newTxn = { TxnIdSource.PROCESS.next(clock.wallMs()) },
        )
    }
}
