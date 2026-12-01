package dev.nightjar.mast.app.wiring.pins

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.recorder.pin.IncidentPinStore
import dev.nightjar.mast.store.api.EventDao
import dev.nightjar.mast.store.api.FindingDao
import dev.nightjar.mast.store.api.PinRepository
import javax.inject.Provider
import javax.inject.Singleton

/**
 * Binds the [IncidentPinStore] of the recorder pin manager to the pin repository of the store, so
 * the incident windows and the evidence events are pinned and retention keeps them. The store
 * parts are looked up at the first pin call, so building the pin manager does not open the
 * database.
 */
@Module
@InstallIn(SingletonComponent::class)
object PinWiringModule {

    @Provides
    @Singleton
    fun incidentPinStore(
        pins: Provider<PinRepository>,
        findings: Provider<FindingDao>,
        events: Provider<EventDao>,
    ): IncidentPinStore {
        val store by lazy { StoreIncidentPinStore(pins.get(), findings.get(), events.get()) }
        return object : IncidentPinStore {
            override suspend fun pinWindow(incidentId: Long, fromMs: Long, toMs: Long): Long =
                store.pinWindow(incidentId, fromMs, toMs)

            override suspend fun pinEvidence(incidentId: Long, eventSeqs: Collection<Long>) =
                store.pinEvidence(incidentId, eventSeqs)

            override suspend fun unpin(pinId: Long): Boolean = store.unpin(pinId)
        }
    }
}
