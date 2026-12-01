package dev.nightjar.mast.app.wiring.schedule

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.policy.triggers.schedule.FileScheduleStore
import dev.nightjar.mast.ui.protect.rules.schedule.ScheduleRulesPort
import javax.inject.Singleton

/** Binds the schedule rules screen to the schedule store that the schedule trigger reads. */
@Module
@InstallIn(SingletonComponent::class)
object ScheduleRulesWiringModule {
    @Provides
    @Singleton
    fun scheduleRulesPort(store: FileScheduleStore): ScheduleRulesPort = StoreScheduleRulesPort(store)
}
