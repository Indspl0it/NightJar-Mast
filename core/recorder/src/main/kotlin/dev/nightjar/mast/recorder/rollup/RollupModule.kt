package dev.nightjar.mast.recorder.rollup

import android.content.Context
import androidx.work.WorkManager
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.recorder.runtime.RecorderComponent
import javax.inject.Inject

/** Queues the periodic rollup work. */
fun interface RollupScheduler {
    fun schedule()
}

/**
 * The recorder component that queues the rollup work when the recorder starts, then returns, so
 * the controller does not start it again in the session. The work is unique with KEEP, so a start
 * after a restart never adds a second copy. A failed queue call throws, and the controller starts
 * the component again after a back-off.
 */
class RollupScheduleComponent @Inject constructor(private val scheduler: RollupScheduler) : RecorderComponent {
    override val name: String = "rollup_schedule"

    override suspend fun run() {
        scheduler.schedule()
    }
}

/**
 * Adds the rollup to the recorder. The app binds the [RollupStore] to the store and gives
 * WorkManager the Hilt worker factory.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class RollupModule {
    @Binds
    @IntoSet
    abstract fun rollupScheduleComponent(component: RollupScheduleComponent): RecorderComponent

    companion object {
        @Provides
        fun rollupScheduler(@ApplicationContext context: Context): RollupScheduler =
            RollupScheduler { RollupWorker.schedule(WorkManager.getInstance(context)) }
    }
}
