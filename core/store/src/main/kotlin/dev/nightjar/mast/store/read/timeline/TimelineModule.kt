package dev.nightjar.mast.store.read.timeline

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.store.api.IncidentDao
import dev.nightjar.mast.store.api.SampleDao
import dev.nightjar.mast.store.api.TimelineDao
import java.time.ZoneId

/** Provides the [TimelineRepository] with the system clock and the device time zone. */
@Module
@InstallIn(SingletonComponent::class)
object TimelineModule {
    @Provides
    fun timelineRepository(timeline: TimelineDao, samples: SampleDao, incidents: IncidentDao): TimelineRepository =
        TimelineRepository(
            timeline = timeline,
            samples = samples,
            incidents = incidents,
            nowMs = System::currentTimeMillis,
            // Read at each query, so a time zone change applies at once.
            zone = ZoneId::systemDefault,
        )
}
