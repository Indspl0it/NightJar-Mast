package dev.nightjar.mast.app.wiring.policy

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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * [PolicyStateStore] over the store's policy tables.
 *
 * The tables keep the desired state per SIM, so [desired] and [replaceDesired] work over [slots].
 * [replaceDesired] replaces the rows of each slot in its own step; a slot with no entry in the new
 * list gets an empty desired state.
 *
 * A row that cannot be read never reads as less protection: an unknown level reads as Guard, and
 * an active lockdown with a bad end condition reads as a lockdown until the user stops it.
 */
class DaoPolicyStateStore(
    private val dao: PolicyDao,
    private val slots: List<SimSlot>,
) : PolicyStateStore {

    override suspend fun get(sim: SimSlot): PolicyState? = dao.state(sim.index.toLong())?.let(::toState)

    override suspend fun put(state: PolicyState) {
        dao.upsertState(toRow(state))
    }

    override fun observe(): Flow<List<PolicyState>> = dao.observeStates().map { rows -> rows.mapNotNull(::toState) }

    override suspend fun desired(): List<DesiredStateEntry> = slots.flatMap { sim ->
        dao.desiredState(sim.index.toLong()).mapNotNull { row -> toEntry(sim, row) }
    }

    override suspend fun replaceDesired(entries: List<DesiredStateEntry>) {
        val keys = entries.map { it.sim to it.featureId }
        require(keys.toSet().size == keys.size) { "Two desired entries name the same SIM and feature" }
        val bySim = entries.groupBy { it.sim }
        for (sim in (slots + bySim.keys).distinct()) {
            val rows = bySim[sim].orEmpty().map {
                DesiredStateRow(sim.index.toLong(), it.featureId, it.value, it.source, it.computedMs)
            }
            dao.replaceDesiredState(sim.index.toLong(), rows)
        }
    }

    companion object {
        internal fun toRow(state: PolicyState): PolicyStateRow {
            val lockdown = state.lockdown
            return PolicyStateRow(
                simId = state.sim.index.toLong(),
                level = state.level.key,
                lockdownActive = lockdown != null,
                lockdownEndKind = lockdown?.end?.key,
                lockdownEndValue = when (lockdown?.end) {
                    LockdownEnd.ONE_HOUR -> lockdown?.untilMs?.toString()
                    LockdownEnd.HERE -> lockdown?.placeKey
                    LockdownEnd.UNTIL_STOPPED, null -> null
                },
                lockdownStartedMs = lockdown?.startedMs,
                updatedMs = state.updatedMs,
            )
        }

        internal fun toState(row: PolicyStateRow): PolicyState? {
            val sim = row.simId.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt()?.let(::SimSlot) ?: return null
            val level = Level.fromKey(row.level) ?: Level.GUARD
            val lockdown = if (row.lockdownActive) lockdownOf(row) else null
            return PolicyState(sim, level, lockdown, row.updatedMs)
        }

        private fun lockdownOf(row: PolicyStateRow): ActiveLockdown {
            val started = row.lockdownStartedMs ?: row.updatedMs
            val stopOnly = ActiveLockdown(LockdownEnd.UNTIL_STOPPED, started)
            return try {
                when (row.lockdownEndKind?.let(LockdownEnd::fromKey)) {
                    LockdownEnd.ONE_HOUR -> row.lockdownEndValue?.toLongOrNull()
                        ?.let { ActiveLockdown(LockdownEnd.ONE_HOUR, started, untilMs = it) } ?: stopOnly
                    LockdownEnd.HERE -> row.lockdownEndValue?.takeIf { it.isNotEmpty() }
                        ?.let { ActiveLockdown(LockdownEnd.HERE, started, placeKey = it) } ?: stopOnly
                    LockdownEnd.UNTIL_STOPPED, null -> stopOnly
                }
            } catch (_: IllegalArgumentException) {
                stopOnly
            }
        }

        private fun toEntry(sim: SimSlot, row: DesiredStateRow): DesiredStateEntry? =
            try {
                DesiredStateEntry(sim, row.featureId, row.value, row.source, row.computedMs)
            } catch (_: IllegalArgumentException) {
                null
            }
    }
}
