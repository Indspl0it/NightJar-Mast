package dev.nightjar.mast.store.repo

import dev.nightjar.mast.core.api.model.AreaKey
import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.core.api.model.tower.TowerState
import dev.nightjar.mast.core.api.model.tower.TowerStateMark
import dev.nightjar.mast.core.api.model.tower.TowerStateSetter
import dev.nightjar.mast.core.api.store.TowerStateStore
import dev.nightjar.mast.store.db.NightJarDatabase
import dev.nightjar.mast.store.towers.RoomTowerStateDao
import dev.nightjar.mast.store.towers.TowerStateEntity
import dev.nightjar.mast.store.towers.toEntity
import dev.nightjar.mast.store.towers.toMark
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/**
 * The tower states over the `tower_states` table of the encrypted store.
 *
 * An app mark is written once. [markUntrustedByApp] is one insert that keeps an existing app mark,
 * so two writers that race for the same tower leave one mark, and the first one wins with its area
 * and time. It replaces the row of a user decision with one update that only touches a user row. The
 * row survives a process kill, because each write commits at once. [recordUserDecision] writes the
 * decision row of the user over any row. Only [remove] deletes a row, and only a user action calls
 * it. A row that is not valid (an unknown state, an unknown setter or a cell key that is not
 * canonical) is left out of every read.
 */
@Singleton
class RoomTowerStateStore internal constructor(
    private val dao: RoomTowerStateDao,
) : TowerStateStore {
    @Inject
    constructor(db: NightJarDatabase) : this(db.towerStateDao())

    override suspend fun markUntrustedByApp(cellKey: String, areaKey: AreaKey?, nowMs: Long): Boolean {
        require(CellKeys.isValid(cellKey)) { "A tower state needs a canonical cell key: $cellKey" }
        val mark = TowerStateMark(cellKey, TowerState.UNTRUSTED, TowerStateSetter.APP, areaKey, nowMs.coerceAtLeast(0L))
        val entity = mark.toEntity()
        if (dao.insertIfAbsent(entity) != NOT_INSERTED) return true
        // A row is there. A user decision row gives way to the app mark, an app mark stays as it is.
        return dao.replaceRowOf(
            cellKey = cellKey,
            oldSetBy = TowerStateSetter.USER.key,
            state = entity.state,
            setBy = entity.setBy,
            areaKey = entity.areaKey,
            setMs = entity.setMs,
        ) > 0
    }

    override suspend fun recordUserDecision(cellKey: String, nowMs: Long) {
        require(CellKeys.isValid(cellKey)) { "A tower state needs a canonical cell key: $cellKey" }
        val mark = TowerStateMark(cellKey, TowerState.KNOWN, TowerStateSetter.USER, null, nowMs.coerceAtLeast(0L))
        dao.replace(mark.toEntity())
    }

    override suspend fun mark(cellKey: String): TowerStateMark? = dao.entity(cellKey)?.toMark()

    override suspend fun marks(cellKeys: Collection<String>): Map<String, TowerStateMark> {
        val out = LinkedHashMap<String, TowerStateMark>()
        // SQLite limits the number of bound parameters, so many keys go in chunks.
        for (chunk in cellKeys.distinct().chunked(MAX_KEYS_PER_STATEMENT)) {
            for (entity in dao.entities(chunk)) entity.toMark()?.let { out[entity.cellKey] = it }
        }
        return out
    }

    override suspend fun allMarks(): List<TowerStateMark> = dao.allEntities().mapNotNull(TowerStateEntity::toMark)

    override fun observeMarks(): Flow<List<TowerStateMark>> =
        dao.observeEntities().map { rows -> rows.mapNotNull(TowerStateEntity::toMark) }.distinctUntilChanged()

    override suspend fun remove(cellKey: String): Boolean = dao.delete(cellKey) > 0

    private companion object {
        const val NOT_INSERTED: Long = -1L

        /** Below the SQLite default limit of 999 bound parameters. */
        const val MAX_KEYS_PER_STATEMENT = 900
    }
}
