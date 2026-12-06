package dev.nightjar.mast.store.repo

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.nightjar.mast.core.api.store.ArrivalStore
import dev.nightjar.mast.core.api.store.CellStore
import dev.nightjar.mast.core.api.store.TowerStateStore
import dev.nightjar.mast.store.travel.RoomArrivalStore
import dev.nightjar.mast.core.api.store.EventStore
import dev.nightjar.mast.core.api.store.IncidentStore
import dev.nightjar.mast.core.api.store.SampleStore
import dev.nightjar.mast.core.api.store.PolicyStateStore
import dev.nightjar.mast.core.api.store.TowerStore

/**
 * Binds the Room-backed implementations of the shared core:api repository interfaces.
 *
 * Each implementation is a singleton over the one store database. The journal store is bound by
 * the enforcement journal module, not here.
 */
@Module
@InstallIn(SingletonComponent::class)
abstract class StoreRepositoryModule {
    @Binds
    abstract fun clock(clock: SystemStoreRepoClock): StoreRepoClock

    @Binds
    abstract fun incidentStore(store: RoomIncidentStore): IncidentStore

    @Binds
    abstract fun policyStateStore(store: RoomPolicyStateStore): PolicyStateStore

    @Binds
    abstract fun towerStore(store: RoomTowerStore): TowerStore

    @Binds
    abstract fun cellStore(store: RoomCellStore): CellStore

    @Binds
    abstract fun towerStateStore(store: RoomTowerStateStore): TowerStateStore

    @Binds
    abstract fun sampleStore(store: RoomSampleStore): SampleStore

    @Binds
    abstract fun eventStore(store: RoomEventStore): EventStore

    @Binds
    abstract fun arrivalStore(store: RoomArrivalStore): ArrivalStore
}
