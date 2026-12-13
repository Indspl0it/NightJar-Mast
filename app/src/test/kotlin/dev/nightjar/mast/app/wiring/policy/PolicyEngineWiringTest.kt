package dev.nightjar.mast.app.wiring.policy

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.policy.ActiveLockdown
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.model.policy.LockdownEnd
import dev.nightjar.mast.core.api.model.policy.PolicyState
import dev.nightjar.mast.dal.api.capability.InstallLevel
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.merge.PolicyClock
import dev.nightjar.mast.store.api.DesiredStateRow
import dev.nightjar.mast.store.api.PolicyDao
import dev.nightjar.mast.store.api.PolicyOverrideRow
import dev.nightjar.mast.store.api.PolicyStateRow
import dev.nightjar.mast.store.api.PolicyTriggerRow
import java.io.File
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.runTest
import org.junit.Test

/** The policy engine through the providers of [PolicyEngineWiringModule], with in-memory fakes. */
class PolicyEngineWiringTest {

    private val sims = listOf(SimSlot(0), SimSlot(1))
    private val dao = MemoryPolicyDao()
    private val clock = object : PolicyClock {
        override fun wallMs(): Long = 1_767_225_600_000L
        override fun elapsedNs(): Long = 1_000L
    }

    // The presets come from the policy module, as the app packs them.
    private val presets = AssetPresetSource { path -> File("../core/policy/src/main/assets/$path").readText() }

    @Test
    fun theBundledPresetsLoad() {
        assertThat(presets.presets()).isNotNull()
        assertThat(presets.lastError).isNull()
    }

    @Test
    fun theStoreKeepsTheLevelAndTheLockdown() = runTest {
        val store = DaoPolicyStateStore(dao, sims)
        val locked = PolicyState(SimSlot(1), Level.WATCH, ActiveLockdown.oneHour(5_000L), 6_000L)
        val here = PolicyState(SimSlot(0), Level.LOCKDOWN, ActiveLockdown(LockdownEnd.HERE, 7_000L, placeKey = "place-1"), 8_000L)

        store.put(locked)
        store.put(here)

        assertThat(store.get(SimSlot(1))).isEqualTo(locked)
        assertThat(store.get(SimSlot(0))).isEqualTo(here)
    }

    @Test
    fun aBadRowNeverReadsAsLessProtection() {
        val badLevel = PolicyStateRow(simId = 0, level = "max", updatedMs = 1L)
        assertThat(DaoPolicyStateStore.toState(badLevel)!!.level).isEqualTo(Level.GUARD)

        val badEnd = PolicyStateRow(
            simId = 0,
            level = "watch",
            lockdownActive = true,
            lockdownEndKind = "one_hour",
            lockdownEndValue = "soon",
            lockdownStartedMs = 3L,
            updatedMs = 4L,
        )
        assertThat(DaoPolicyStateStore.toState(badEnd)!!.lockdown!!.end).isEqualTo(LockdownEnd.UNTIL_STOPPED)
        assertThat(DaoPolicyStateStore.toState(badEnd)!!.effectiveLevel).isEqualTo(Level.LOCKDOWN)
    }

    @Test
    fun replacingTheDesiredStateClearsASimWithoutEntries() = runTest {
        val store = DaoPolicyStateStore(dao, sims)
        dao.replaceDesiredState(1, listOf(DesiredStateRow(1, "block_2g", "on", "preset", 1L)))

        store.replaceDesired(emptyList())

        assertThat(store.desired()).isEmpty()
    }

    @Test
    fun installLevelsCountOnlyWhatWasDetected() {
        assertThat(PolicyMergeInputsAssembler.levelsOf(null)).isEmpty()
        assertThat(PolicyMergeInputsAssembler.levelsOf(InstallLevel.L1)).containsExactly(InstallLevel.L1)
        // L3 is detected only with the boot module active, so it holds L2. Before the fix a feature that needs L2
        // (the SUPL setting) was unavailable at L3 in the merge, while the shield service took it.
        assertThat(PolicyMergeInputsAssembler.levelsOf(InstallLevel.L2)).containsExactly(InstallLevel.L1, InstallLevel.L2)
        assertThat(PolicyMergeInputsAssembler.levelsOf(InstallLevel.L3))
            .containsExactly(InstallLevel.L1, InstallLevel.L2, InstallLevel.L3)
    }

    @Test
    fun aMissingPresetFileGivesNoPresets() {
        val missing = AssetPresetSource { path -> if (path.endsWith("guard.json")) null else "{}" }

        assertThat(missing.presets()).isNull()
        assertThat(missing.lastError).isNotNull()
    }

    /** An in-memory [PolicyDao]. */
    private class MemoryPolicyDao : PolicyDao {
        private val states = MutableStateFlow<Map<Long, PolicyStateRow>>(emptyMap())
        private val overrides = MutableStateFlow<Map<Pair<Long, String>, PolicyOverrideRow>>(emptyMap())
        private val triggers = MutableStateFlow<Map<Long, PolicyTriggerRow>>(emptyMap())
        private val desired = MutableStateFlow<Map<Long, List<DesiredStateRow>>>(emptyMap())
        private var nextTrigger = 1L

        override suspend fun upsertState(row: PolicyStateRow) {
            states.value = states.value + (row.simId to row)
        }

        override suspend fun state(simId: Long): PolicyStateRow? = states.value[simId]

        override fun observeStates(): Flow<List<PolicyStateRow>> = states.map { m -> m.values.sortedBy { it.simId } }

        override suspend fun upsertOverride(row: PolicyOverrideRow) {
            overrides.value = overrides.value + ((row.simId to row.featureId) to row)
        }

        override suspend fun deleteOverride(simId: Long, featureId: String): Boolean {
            val had = (simId to featureId) in overrides.value
            overrides.value = overrides.value - (simId to featureId)
            return had
        }

        override fun observeOverrides(): Flow<List<PolicyOverrideRow>> =
            overrides.map { m -> m.values.sortedWith(compareBy({ it.simId }, { it.featureId })) }

        override suspend fun insertTrigger(row: PolicyTriggerRow): Long {
            val id = nextTrigger++
            triggers.value = triggers.value + (id to row.copy(id = id))
            return id
        }

        override suspend fun updateTrigger(row: PolicyTriggerRow): Boolean {
            if (row.id !in triggers.value) return false
            triggers.value = triggers.value + (row.id to row)
            return true
        }

        override suspend fun deleteTrigger(id: Long): Boolean {
            val had = id in triggers.value
            triggers.value = triggers.value - id
            return had
        }

        override fun observeTriggers(): Flow<List<PolicyTriggerRow>> = triggers.map { m -> m.values.sortedBy { it.id } }

        override suspend fun replaceDesiredState(simId: Long, rows: List<DesiredStateRow>) {
            desired.value = desired.value + (simId to rows.sortedBy { it.featureId })
        }

        override suspend fun desiredState(simId: Long): List<DesiredStateRow> = desired.value[simId].orEmpty()

        override fun observeDesiredState(simId: Long): Flow<List<DesiredStateRow>> = desired.map { it[simId].orEmpty() }
    }
}
