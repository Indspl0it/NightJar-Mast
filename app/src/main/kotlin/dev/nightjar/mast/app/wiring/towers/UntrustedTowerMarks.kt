package dev.nightjar.mast.app.wiring.towers

import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.enforcement.actions.cell_avoid.CellAvoidFeatures
import dev.nightjar.mast.ui.map.tower.TowerTrustJson
import dev.nightjar.mast.enforcement.actions.support.ReactiveTrigger
import dev.nightjar.mast.enforcement.actions.support.ReactiveTriggerSource
import dev.nightjar.mast.policy.reconcile.schedule.ReconcileTrigger
import dev.nightjar.mast.policy.reconcile.schedule.ReconcileTriggerSource
import dev.nightjar.mast.policy.reconcile.schedule.TriggerCause
import dev.nightjar.mast.store.api.TowerRow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map

/**
 * One tower that the user marked as untrusted.
 *
 * @property id The id of the tower row. A higher id is a tower that the phone stored later.
 * @property cellKey The canonical cell key of the tower.
 */
data class UntrustedMark(val id: Long, val cellKey: String)

/**
 * The towers that the user marked as untrusted, for the cell avoidance. While a mark exists, the
 * `untrusted_tower` trigger sets "avoid suspect cell" to on, and this source names the cell that
 * the action avoids. When the user removes the mark, the trigger ends and the action ends the
 * avoidance.
 *
 * The action avoids one cell on each SIM at a time. With several marks it avoids the tower that the
 * phone stored last, and avoids the next one when that mark goes.
 *
 * @param marks The marks now, kept in step with the `towers` table.
 */
class UntrustedTowerMarks(private val marks: StateFlow<List<UntrustedMark>>) : ReactiveTriggerSource {
    /** True while at least one mark exists. */
    val hasMarks: Flow<Boolean> = marks.map { it.isNotEmpty() }.distinctUntilChanged()

    /** The marks, for a reconcile pass when they change. */
    val changes: Flow<List<UntrustedMark>> = marks

    override fun active(featureId: String, sim: SimSlot): ReactiveTrigger? {
        if (featureId != CellAvoidFeatures.AVOID_SUSPECT_CELL_ID || sim.isDevice) return null
        val mark = marks.value.maxByOrNull { it.id } ?: return null
        return ReactiveTrigger(id = "untrusted:${mark.cellKey}", cellKey = mark.cellKey)
    }

    companion object {
        /**
         * The marks in [rows]. A row whose cell key is not valid is left out. The MNC keeps its own
         * digit count: the one stored with the mark, else 3 digits for a number of 100 or more and 2
         * digits below that.
         */
        fun marksOf(rows: List<TowerRow>): List<UntrustedMark> = rows.mapNotNull { row ->
            val key = try {
                CellKeys.global(row.radio, "%03d".format(row.mcc), mncOf(row), row.area, row.cid)
            } catch (e: IllegalArgumentException) {
                return@mapNotNull null
            }
            UntrustedMark(row.id, key)
        }

        private fun mncOf(row: TowerRow): String {
            val digits = TowerTrustJson.mncDigits(row.trust) ?: if (row.mnc >= 100) 3 else 2
            return row.mnc.toString().padStart(digits, '0')
        }
    }
}

/**
 * Asks the reconciler for a pass when the user adds or removes an untrusted mark, because the cell
 * that the avoidance names can change while the trigger stays on. The value when collection starts
 * asks for nothing: the boot source covers the start.
 */
class UntrustedMarkReconcileSource(private val marks: UntrustedTowerMarks) : ReconcileTriggerSource {
    override val name: String = NAME

    override fun triggers(): Flow<ReconcileTrigger> =
        marks.changes.distinctUntilChanged().drop(1).map { ReconcileTrigger(TriggerCause.TRIGGER) }

    companion object {
        const val NAME: String = "untrusted_tower_marks"
    }
}
