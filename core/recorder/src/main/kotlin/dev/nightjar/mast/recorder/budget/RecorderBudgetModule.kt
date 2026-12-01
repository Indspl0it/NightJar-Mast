package dev.nightjar.mast.recorder.budget

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.nightjar.mast.recorder.runtime.RecorderComponent

/**
 * Adds the budget check and the pinned-data health report to the recorder components. The app
 * binds [RecorderStorage] and turns [RecorderRetention.rules] into store retention rules.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class RecorderBudgetModule {
    @Binds
    @IntoSet
    abstract fun recorderBudget(budget: RecorderBudget): RecorderComponent

    @Binds
    @IntoSet
    abstract fun pinnedDataHealth(health: PinnedDataHealth): RecorderComponent
}
