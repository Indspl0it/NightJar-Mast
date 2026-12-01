package dev.nightjar.mast.app.wiring.recorder

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.app.wiring.startup.AppStartOrder
import dev.nightjar.mast.app.wiring.startup.AppStartScope
import dev.nightjar.mast.app.wiring.startup.AppStartTask
import kotlinx.coroutines.CoroutineScope
import javax.inject.Provider

/**
 * Adds the recorder start to the app-start list, the capability wiring
 * and the journal resolver.
 *
 * The task takes the recorder wiring as a [Provider], so the recorder, its components and their
 * dependencies are built in [AppStartTask.start], not when the task set is built.
 */
@Module
@InstallIn(SingletonComponent::class)
object RecorderStartModule {

    /** The name of the recorder task in the startup log. */
    const val TASK_NAME: String = "recorder_wiring"

    @Provides
    @IntoSet
    fun recorderStartTask(
        wiring: Provider<RecorderWiring>,
        @AppStartScope scope: CoroutineScope,
    ): AppStartTask = RecorderStartTask(wiring::get, scope)
}

/**
 * Starts the recorder wiring in [scope]. The wiring is looked up only in [start]. A second start
 * does nothing, because the wiring starts once.
 */
internal class RecorderStartTask(
    private val wiring: () -> RecorderWiring,
    private val scope: CoroutineScope,
) : AppStartTask {
    override val name: String = RecorderStartModule.TASK_NAME
    override val order: Int = AppStartOrder.RECORDER

    override fun start() {
        wiring().start(scope)
    }
}
