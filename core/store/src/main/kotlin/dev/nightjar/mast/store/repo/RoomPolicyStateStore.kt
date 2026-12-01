package dev.nightjar.mast.store.repo

import androidx.room.withTransaction
import dev.nightjar.mast.core.api.model.policy.ActiveLockdown
import dev.nightjar.mast.core.api.model.policy.DesiredStateEntry
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.model.policy.LockdownEnd
import dev.nightjar.mast.core.api.model.policy.PolicyState
import dev.nightjar.mast.core.api.store.PolicyStateStore
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.store.api.DesiredStateRow
import dev.nightjar.mast.store.api.PolicyDao
import dev.nightjar.mast.store.api.PolicyStateRow
import dev.nightjar.mast.store.db.NightJarDatabase
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The policy state and the desired values over the `policy_state` and `desired_state` tables of the
 * encrypted store.
 *
 * The `sim_id` column of both tables holds the slot index; [SimSlot.DEVICE] is -1.
 *
 * Lockdown columns: `lockdown_end_value` holds the end time in milliseconds for a one-hour
 * lockdown and the place key for a lockdown at one place. An active lockdown always comes back
 * after a restart: a row whose end kind or end value cannot be read comes back as a lockdown until
 * the user stops it, so a broken row never drops a protection that the user turned on. A one-hour
 * lockdown with a missing or unreadable end time ends one hour after its start.
 *
 * Ordering: [observe] lists the states by slot index. [desired] lists the entries by slot index,
 * then by feature ID.
 *
 * Durability: every write commits before the call returns.
 */
@Singleton
class RoomPolicyStateStore internal constructor(
    private val db: NightJarDatabase,
    private val policy: PolicyDao,
) : PolicyStateStore {
    @Inject
    constructor(db: NightJarDatabase) : this(db, db.policyDao())

    override suspend fun get(sim: SimSlot): PolicyState? = policy.state(sim.index.toLong())?.toModel()

    override suspend fun put(state: PolicyState) {
        policy.upsertState(state.toRow())
    }

    override fun observe(): Flow<List<PolicyState>> = policy.observeStates()
        .map { rows -> rows.mapNotNull { it.toModel() }.sortedBy { it.sim.index } }
        .distinctUntilChanged()

    override suspend fun desired(): List<DesiredStateEntry> = db.withTransaction {
        simIdsWithDesired().flatMap { simId -> policy.desiredState(simId).mapNotNull { it.toModel() } }
            .sortedWith(compareBy<DesiredStateEntry> { it.sim.index }.thenBy { it.featureId })
    }

    /** @throws IllegalArgumentException when two entries name the same SIM and feature. Nothing changes then. */
    override suspend fun replaceDesired(entries: List<DesiredStateEntry>) {
        val keys = entries.map { it.sim to it.featureId }
        require(keys.toSet().size == keys.size) { "Two desired entries name the same SIM and feature" }
        db.withTransaction {
            db.openHelper.writableDatabase.compileStatement(DELETE_ALL_DESIRED).use { it.executeUpdateDelete() }
            for ((sim, group) in entries.groupBy { it.sim }) {
                val simId = sim.index.toLong()
                policy.replaceDesiredState(simId, group.map { it.toRow() })
            }
        }
    }

    private fun simIdsWithDesired(): List<Long> {
        val ids = ArrayList<Long>()
        db.openHelper.writableDatabase.query(SIMS_WITH_DESIRED).use { cursor ->
            while (cursor.moveToNext()) ids += cursor.getLong(0)
        }
        return ids
    }

    internal companion object {
        const val DELETE_ALL_DESIRED: String = "DELETE FROM desired_state"
        const val SIMS_WITH_DESIRED: String = "SELECT DISTINCT sim_id FROM desired_state ORDER BY sim_id"

        fun PolicyState.toRow(): PolicyStateRow = PolicyStateRow(
            simId = sim.index.toLong(),
            level = level.key,
            lockdownActive = lockdown != null,
            lockdownEndKind = lockdown?.end?.key,
            lockdownEndValue = lockdown?.let { it.untilMs?.toString() ?: it.placeKey },
            lockdownStartedMs = lockdown?.startedMs,
            updatedMs = updatedMs,
        )

        /** The state of this row, or null when the slot or the level cannot be read. */
        fun PolicyStateRow.toModel(): PolicyState? {
            val sim = slotOf(simId) ?: return null
            val level = Level.fromKey(level) ?: return null
            return PolicyState(sim = sim, level = level, lockdown = lockdownOf(this), updatedMs = updatedMs)
        }

        private fun lockdownOf(row: PolicyStateRow): ActiveLockdown? {
            if (!row.lockdownActive) return null
            val startedMs = row.lockdownStartedMs ?: row.updatedMs
            val untilStopped = ActiveLockdown(LockdownEnd.UNTIL_STOPPED, startedMs)
            return when (LockdownEnd.fromKey(row.lockdownEndKind.orEmpty())) {
                LockdownEnd.ONE_HOUR -> {
                    val fallback = saturatingAdd(startedMs, LockdownEnd.ONE_HOUR_MS)
                    val untilMs = row.lockdownEndValue?.toLongOrNull()?.takeIf { it >= startedMs } ?: fallback
                    ActiveLockdown(LockdownEnd.ONE_HOUR, startedMs, untilMs = untilMs)
                }
                LockdownEnd.HERE -> {
                    val place = row.lockdownEndValue
                    if (place.isNullOrEmpty()) {
                        untilStopped
                    } else {
                        ActiveLockdown(LockdownEnd.HERE, startedMs, placeKey = place)
                    }
                }
                LockdownEnd.UNTIL_STOPPED, null -> untilStopped
            }
        }

        fun DesiredStateEntry.toRow(): DesiredStateRow = DesiredStateRow(
            simId = sim.index.toLong(),
            featureId = featureId,
            value = value,
            source = source,
            computedMs = computedMs,
        )

        /** The entry of this row, or null when the slot cannot be read or the feature ID is empty. */
        fun DesiredStateRow.toModel(): DesiredStateEntry? {
            val sim = slotOf(simId) ?: return null
            if (featureId.isEmpty()) return null
            return DesiredStateEntry(
                sim = sim,
                featureId = featureId,
                value = value,
                source = source,
                computedMs = computedMs,
            )
        }

        /** The slot of a `sim_id` value, or null when it is below -1 or above the integer range. */
        fun slotOf(simId: Long): SimSlot? =
            if (simId < SimSlot.DEVICE.index || simId > Int.MAX_VALUE) null else SimSlot(simId.toInt())
    }
}
