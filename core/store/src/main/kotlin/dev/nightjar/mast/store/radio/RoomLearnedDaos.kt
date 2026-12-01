package dev.nightjar.mast.store.radio

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert
import dev.nightjar.mast.store.api.TwoGPresenceDao
import dev.nightjar.mast.store.api.TwoGPresenceRow
import dev.nightjar.mast.store.api.WifiFamiliarDao
import dev.nightjar.mast.store.api.WifiFamiliarRow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** Room implementation of [TwoGPresenceDao]. */
@Dao
abstract class RoomTwoGPresenceDao : TwoGPresenceDao {

    @Upsert
    abstract suspend fun upsertEntity(entity: TwoGPresenceEntity)

    @Query("SELECT * FROM two_g_presence WHERE plmn = :plmn AND place_key = :placeKey")
    abstract suspend fun entity(plmn: String, placeKey: String): TwoGPresenceEntity?

    @Query("SELECT * FROM two_g_presence WHERE plmn = :plmn ORDER BY place_key")
    abstract suspend fun entitiesForPlmn(plmn: String): List<TwoGPresenceEntity>

    override suspend fun upsert(row: TwoGPresenceRow) = upsertEntity(row.toEntity())

    override suspend fun get(plmn: String, placeKey: String): TwoGPresenceRow? = entity(plmn, placeKey)?.toRow()

    override suspend fun forPlmn(plmn: String): List<TwoGPresenceRow> = entitiesForPlmn(plmn).map { it.toRow() }
}

/** Room implementation of [WifiFamiliarDao]. */
@Dao
abstract class RoomWifiFamiliarDao : WifiFamiliarDao {

    @Upsert
    abstract suspend fun upsertEntity(entity: WifiFamiliarEntity)

    @Query("SELECT * FROM wifi_familiar WHERE bssid_hash = :bssidHash")
    abstract suspend fun entity(bssidHash: String): WifiFamiliarEntity?

    @Query("SELECT * FROM wifi_familiar WHERE ssid_hash = :ssidHash ORDER BY bssid_hash")
    abstract suspend fun entitiesBySsid(ssidHash: String): List<WifiFamiliarEntity>

    @Query("SELECT * FROM wifi_familiar WHERE days_seen >= :minDays ORDER BY bssid_hash")
    abstract fun observeEntitiesSeenOnDays(minDays: Int): Flow<List<WifiFamiliarEntity>>

    override suspend fun upsert(row: WifiFamiliarRow) = upsertEntity(row.toEntity())

    override suspend fun get(bssidHash: String): WifiFamiliarRow? = entity(bssidHash)?.toRow()

    override suspend fun bySsid(ssidHash: String): List<WifiFamiliarRow> = entitiesBySsid(ssidHash).map { it.toRow() }

    override fun observeFamiliar(): Flow<List<WifiFamiliarRow>> =
        observeEntitiesSeenOnDays(WifiFamiliarRow.FAMILIAR_DAYS)
            .map { list -> list.map { it.toRow() } }
            .distinctUntilChanged()

    override fun observeAll(): Flow<List<WifiFamiliarRow>> =
        observeEntitiesSeenOnDays(0)
            .map { list -> list.map { it.toRow() } }
            .distinctUntilChanged()
}
