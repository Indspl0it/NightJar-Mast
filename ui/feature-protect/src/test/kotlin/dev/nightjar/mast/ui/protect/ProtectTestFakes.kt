package dev.nightjar.mast.ui.protect

import dev.nightjar.mast.core.api.model.policy.DesiredStateEntry
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.model.policy.LockdownEnd
import dev.nightjar.mast.core.api.model.policy.LockdownReport
import dev.nightjar.mast.core.api.model.policy.PolicyState
import dev.nightjar.mast.core.api.service.control.PolicyEngineApi
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** A policy engine that records each write. With [failure] set, every write throws it. */
class RecordingPolicyEngine : PolicyEngineApi {
    val levels = mutableListOf<Pair<SimSlot, Level>>()
    val overrides = mutableListOf<Triple<SimSlot, String, String?>>()
    val lockdowns = mutableListOf<Pair<SimSlot?, LockdownEnd>>()
    var endCalls: Int = 0
    var failure: Exception? = null
    var lockdownReports: List<LockdownReport> = emptyList()

    override val desired: StateFlow<List<DesiredStateEntry>> = MutableStateFlow(emptyList())

    override fun level(sim: SimSlot): StateFlow<PolicyState> =
        MutableStateFlow(PolicyState(sim, Level.GUARD, updatedMs = 0))

    override suspend fun setLevel(sim: SimSlot, level: Level) {
        failure?.let { throw it }
        levels += sim to level
    }

    override suspend fun setOverride(sim: SimSlot, featureId: String, value: String?) {
        failure?.let { throw it }
        overrides += Triple(sim, featureId, value)
    }

    override suspend fun lockdown(sim: SimSlot?, end: LockdownEnd): List<LockdownReport> {
        failure?.let { throw it }
        lockdowns += sim to end
        return lockdownReports
    }

    override suspend fun endLockdown(): List<LockdownReport> {
        failure?.let { throw it }
        endCalls++
        return emptyList()
    }
}
