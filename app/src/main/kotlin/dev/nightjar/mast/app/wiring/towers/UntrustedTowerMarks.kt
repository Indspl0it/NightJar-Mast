package dev.nightjar.mast.app.wiring.towers

import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.enforcement.actions.cell_avoid.CellAvoidFeatures
import dev.nightjar.mast.ui.map.tower.TowerTrustJson
import dev.nightjar.mast.enforcement.actions.support.ReactiveTrigger
import dev.nightjar.mast.enforcement.actions.support.ReactiveTriggerSource
import dev.nightjar.mast.policy.autoblock.AppBlock
import dev.nightjar.mast.policy.reconcile.schedule.ReconcileTrigger
import dev.nightjar.mast.policy.reconcile.schedule.ReconcileTriggerSource
import dev.nightjar.mast.policy.reconcile.schedule.TriggerCause
import dev.nightjar.mast.store.api.TowerRow
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

/**
 * One tower that the user marked as untrusted.
 *
 * @property id The id of the tower row. A higher id is a tower that the phone stored later.
 * @property cellKey The canonical cell key of the tower.
 */
data class UntrustedMark(val id: Long, val cellKey: String)

/**
 * The towers that the user marked as untrusted, now and after each change. Both the block source
 * ([UntrustedTowerMarks]) and the automatic block read it.
 *
 * @property marks The marks of the last read. Empty until the first read ends.
 * @property loaded True after the first read of the `towers` table ended. Before that, [marks] is a
 *   start value and says nothing: a reader that acts on it must wait for [loaded].
 */
class UserUntrustedMarks(
    val marks: StateFlow<List<UntrustedMark>>,
    val loaded: StateFlow<Boolean> = MutableStateFlow(true),
)

/**
 * The towers that the user marked as untrusted, for the cell avoidance. While a mark exists, the
 * `untrusted_tower` trigger sets "avoid suspect cell" to on, and this source names the cell that
 * the action avoids. When the user removes the mark, the trigger ends and the action ends the
 * avoidance.
 *
 * The action avoids one cell on each SIM at a time. With several marks it avoids the tower that the
 * phone stored last, and avoids the next one when that mark goes.
 *
 * A second source of blocks is the automatic block of the app ([appBlock]): a tower that the app
 * marked as untrusted from evidence. The user's own marks always come first. While the user marks
 * any tower, the app block is not used. The coordinator of the automatic block also follows that,
 * so it never lifts a block that the user's mark holds.
 *
 * The user's mark reaches every SIM. The app block reaches only a SIM that uses the operator of the
 * tower ([operators]): a block that turns 2G off for a tower of one operator must not change a SIM of
 * another operator. A SIM whose operator is not known yet and may still report it (the SIM is in
 * the phone and has not reported a registration state) holds its block as it is, so a start of the
 * app does not end a block that was in force before. The reconciler runs again when the operator
 * becomes known, or when the SIM reports with no operator, and a block that does not fit ends then.
 * A SIM that is not in the phone, or that has reported with no operator, does not hold. A tower with
 * no operator in its key (a local cell) has no operator to match, so the block reaches every SIM.
 *
 * **Hold until loaded.** [hasMarks] and [changes] emit nothing until [ready] is true: the user's marks,
 * the saved state and the marks of the app are all read. Until then a trigger that reads [hasMarks]
 * keeps its restored state, so the reconciler never ends a block that was in force before the app
 * stopped just because the start values are empty.
 *
 * @param marks The marks now, kept in step with the `towers` table.
 * @param appBlock The tower that the app blocks now, or null.
 * @param ready True when [marks] and [appBlock] hold real values, not start values.
 * @param operators The operators of the SIMs.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class UntrustedTowerMarks(
    private val marks: StateFlow<List<UntrustedMark>>,
    private val appBlock: StateFlow<AppBlock?> = MutableStateFlow(null),
    ready: Flow<Boolean> = flowOf(true),
    private val operators: SimOperators = SimOperators.ANY,
) : ReactiveTriggerSource {
    /**
     * True while at least one mark of the user or one block of the app exists. Emits nothing until
     * [ready] is true.
     */
    val hasMarks: Flow<Boolean> = ready.flatMapLatest { ok ->
        if (ok) combine(marks, appBlock) { user, app -> user.isNotEmpty() || app != null } else emptyFlow<Boolean>()
    }.distinctUntilChanged()

    /** The blocks, for a reconcile pass when they change. Emits nothing until [ready] is true. */
    val changes: Flow<ActiveBlocks> = ready.flatMapLatest { ok ->
        if (!ok) {
            emptyFlow<ActiveBlocks>()
        } else {
            combine(marks, appBlock, operators.operators, operators.pending) { user, app, ops, pending ->
                // The operators matter only while the app block is the one that is used.
                val appUsed = user.isEmpty() && app != null
                ActiveBlocks(
                    user,
                    app?.cellKey,
                    if (appUsed) ops else emptyMap(),
                    if (appUsed) pending else emptySet(),
                )
            }
        }
    }

    override fun active(featureId: String, sim: SimSlot): ReactiveTrigger? {
        if (featureId != CellAvoidFeatures.AVOID_SUSPECT_CELL_ID || sim.isDevice) return null
        val mark = marks.value.maxByOrNull { it.id }
        if (mark != null) return ReactiveTrigger(id = "$USER_MARK_ID_PREFIX${mark.cellKey}", cellKey = mark.cellKey)
        val app = appBlock.value ?: return null
        val plmn = plmnOf(app.cellKey)
        // The operator of a SIM is kept in memory only, so right after a start it can be unknown while
        // the SIM still uses the operator of a block that was in force before. While the operator is
        // pending, the block holds on this SIM. The reconciler runs again when the operator becomes
        // known (or when the SIM reports that it has none), so a block that does not fit ends then.
        if (plmn != null && !operators.uses(sim, plmn) && !operators.isPending(sim)) return null
        return ReactiveTrigger(id = "$APP_BLOCK_ID_PREFIX${app.cellKey}", cellKey = app.cellKey)
    }

    /**
     * The blocks at one moment.
     *
     * @property user The towers that the user marked as untrusted.
     * @property appCell The cell key that the app blocks, or null.
     * @property operators The operators of the SIMs while the app block is the one in use, else empty.
     * @property pending The SIMs (by SIM index) whose operator is still pending while the app block is
     *   the one in use, else empty.
     */
    data class ActiveBlocks(
        val user: List<UntrustedMark>,
        val appCell: String?,
        val operators: Map<Int, Set<String>> = emptyMap(),
        val pending: Set<Int> = emptySet(),
    )

    companion object {
        /** The start of the trigger id of a block that comes from a mark of the user. */
        const val USER_MARK_ID_PREFIX: String = "untrusted:"

        /** The start of the trigger id of a block that comes from the automatic block of the app. */
        const val APP_BLOCK_ID_PREFIX: String = "auto_block:"

        /** The PLMN text `<mcc>-<mnc>` of a cell key, or null for a cell with no global ID. */
        fun plmnOf(cellKey: String): String? {
            if (!CellKeys.isValid(cellKey)) return null
            val plmn = cellKey.substringAfter(':').substringBefore(':')
            return plmn.takeIf { it != "local" }
        }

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
