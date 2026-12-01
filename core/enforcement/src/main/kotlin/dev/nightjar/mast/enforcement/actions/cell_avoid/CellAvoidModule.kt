package dev.nightjar.mast.enforcement.actions.cell_avoid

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
import dev.nightjar.mast.enforcement.actions.support.ActionMemoryStore
import dev.nightjar.mast.enforcement.actions.support.JsonActionMemoryStore
import dev.nightjar.mast.enforcement.actions.support.ReactiveTriggerSource
import dev.nightjar.mast.enforcement.mechanisms.nettype.NetworkTypeController
import kotlinx.coroutines.Dispatchers
import java.util.Optional
import javax.inject.Singleton

/** The cell avoidance features. */
object CellAvoidFeatures {
    /** Avoid a cell that the user marked as untrusted. */
    const val AVOID_SUSPECT_CELL_ID: String = "avoid_suspect_cell"
}

/**
 * Adds the avoid suspect cell action to the action plug-ins. It is a contribution to the one
 * network-type controller for 2G and 3G cells. The [CellBarPort] is optional: the app binds it
 * where the phone has an OEM cell bar. The action has its own memory file in the no-backup folder.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class CellAvoidModule {
    @BindsOptionalOf
    abstract fun cellBarPort(): CellBarPort

    @BindsOptionalOf
    abstract fun modemRestartCount(): ModemRestartCount

    companion object {
        private const val TAG = "NjCellAvoidMemory"

        private fun memory(context: Context, featureId: String): ActionMemoryStore<CellAvoidMemory> = JsonActionMemoryStore(
            file = ActionFiles.file(context, "cell-avoid-$featureId.json"),
            serializer = CellAvoidMemory.serializer(),
            empty = CellAvoidMemory(),
            io = Dispatchers.IO,
            tag = TAG,
        )

        @Provides
        @IntoSet
        @Singleton
        fun avoidSuspectCell(
            @ApplicationContext context: Context,
            controller: NetworkTypeController,
            bars: Optional<CellBarPort>,
            triggers: Optional<ReactiveTriggerSource>,
            restarts: Optional<ModemRestartCount>,
        ): ActionPlugin = CellAvoidAction(
            featureId = CellAvoidFeatures.AVOID_SUSPECT_CELL_ID,
            controller = controller,
            bars = bars.orElse(null),
            triggers = triggers.orElse(ReactiveTriggerSource.NONE),
            memory = memory(context, CellAvoidFeatures.AVOID_SUSPECT_CELL_ID),
            restarts = restarts.orElse(ModemRestartCount.NONE),
        )
    }
}
