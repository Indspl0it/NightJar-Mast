package dev.nightjar.mast.core.api.fakes.store

import dev.nightjar.mast.core.api.model.AreaKey
import dev.nightjar.mast.core.api.model.tower.TowerState
import dev.nightjar.mast.core.api.model.tower.TowerStateMark
import dev.nightjar.mast.core.api.model.tower.TowerStateSetter
import dev.nightjar.mast.core.api.store.TowerStateStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

/**
 * An in-memory [TowerStateStore]. It keeps the rules of the real store: an app mark is stored once,
 * an earlier app mark stays, a user decision row is replaced by an app mark and replaces any row,
 * and only [remove] deletes one.
 */
public class FakeTowerStateStore : TowerStateStore {
    private val state = MutableStateFlow<Map<String, TowerStateMark>>(emptyMap())

    override suspend fun markUntrustedByApp(cellKey: String, areaKey: AreaKey?, nowMs: Long): Boolean {
        var stored = false
        state.update { current ->
            if (current[cellKey]?.setBy == TowerStateSetter.APP) {
                stored = false
                current
            } else {
                stored = true
                current + (
                    cellKey to TowerStateMark(
                        cellKey,
                        TowerState.UNTRUSTED,
                        TowerStateSetter.APP,
                        areaKey,
                        nowMs.coerceAtLeast(0L),
                    )
                    )
            }
        }
        return stored
    }

    override suspend fun recordUserDecision(cellKey: String, nowMs: Long) {
        state.update { current ->
            current + (
                cellKey to TowerStateMark(cellKey, TowerState.KNOWN, TowerStateSetter.USER, null, nowMs.coerceAtLeast(0L))
                )
        }
    }

    override suspend fun mark(cellKey: String): TowerStateMark? = state.value[cellKey]

    override suspend fun marks(cellKeys: Collection<String>): Map<String, TowerStateMark> {
        val current = state.value
        return cellKeys.distinct().mapNotNull { key -> current[key]?.let { key to it } }.toMap()
    }

    override suspend fun allMarks(): List<TowerStateMark> = newestFirst(state.value)

    override fun observeMarks(): Flow<List<TowerStateMark>> = state.map { newestFirst(it) }

    override suspend fun remove(cellKey: String): Boolean {
        var removed = false
        state.update { current ->
            removed = cellKey in current
            if (removed) current - cellKey else current
        }
        return removed
    }

    private fun newestFirst(marks: Map<String, TowerStateMark>): List<TowerStateMark> =
        marks.values.sortedWith(compareByDescending<TowerStateMark> { it.setAtMs }.thenBy { it.cellKey })
}
