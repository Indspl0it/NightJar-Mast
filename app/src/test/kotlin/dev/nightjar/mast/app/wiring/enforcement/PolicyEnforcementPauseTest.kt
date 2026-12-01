package dev.nightjar.mast.app.wiring.enforcement

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.app.wiring.policy3.MemoryBus
import dev.nightjar.mast.app.wiring.policy3.MemoryPolicyStore
import dev.nightjar.mast.app.wiring.policy3.testClock
import dev.nightjar.mast.core.api.model.policy.DesiredStateEntry
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.model.policy.PolicyState
import dev.nightjar.mast.core.api.service.platform.PrefKey
import dev.nightjar.mast.core.api.service.platform.PreferenceStore
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.merge.PolicyStateRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Test

/** The paused state that restore everything sets before it reverts. */
class PolicyEnforcementPauseTest {
    private val sim0 = SimSlot(0)
    private val sim1 = SimSlot(1)

    private class MemoryPreferences : PreferenceStore {
        private val texts = MutableStateFlow<Map<String, String>>(emptyMap())
        var failWrites = false

        override fun <T> get(key: PrefKey<T>): Flow<T> = texts.map { key.read(it[key.name]) }.distinctUntilChanged()

        override suspend fun <T> set(key: PrefKey<T>, value: T) {
            if (failWrites) throw IllegalStateException("synthetic")
            texts.value = texts.value + (key.name to key.codec.encode(value))
        }
    }

    private class Rig(
        val pause: PolicyEnforcementPause,
        val store: MemoryPolicyStore,
        val prefs: MemoryPreferences,
        val repository: PolicyStateRepository,
    )

    private fun TestScope.rig(): Rig {
        val store = MemoryPolicyStore().apply {
            states[sim0] = PolicyState(sim0, Level.GUARD, null, 0L)
            states[sim1] = PolicyState(sim1, Level.GUARD, null, 0L)
            entries = listOf(
                DesiredStateEntry(sim0, "block_2g", "on", "level", 0L),
                DesiredStateEntry(sim1, "block_2g", "on", "level", 0L),
            )
        }
        val prefs = MemoryPreferences()
        val clock = testClock()
        val repository = PolicyStateRepository(store, MemoryBus(), clock)
        return Rig(PolicyEnforcementPause(prefs, repository, listOf(sim0, sim1), clock), store, prefs, repository)
    }

    @Test
    fun `the pause sets every SIM to Watch with no desired value and holds the protection`() = runTest {
        val rig = rig()

        assertThat(rig.pause.isPaused()).isFalse()
        assertThat(rig.pause.pause()).isTrue()

        assertThat(rig.store.states.values.map { it.level }).containsExactly(Level.WATCH, Level.WATCH)
        assertThat(rig.store.states.values.map { it.lockdown }).containsExactly(null, null)
        assertThat(rig.store.entries).isEmpty()
        assertThat(rig.pause.isPaused()).isTrue()
        assertThat(rig.prefs.get(PolicyEnforcementPause.PAUSED).first()).isTrue()
    }

    @Test
    fun `the pause ends when the user chooses a level again`() = runTest {
        val rig = rig()
        rig.pause.pause()

        val state = rig.repository.load(sim1).copy(level = Level.GUARD)
        rig.repository.commit(state, listOf(DesiredStateEntry(sim1, "block_2g", "on", "level", 0L)))

        assertThat(rig.pause.isPaused()).isFalse()
        assertThat(rig.prefs.get(PolicyEnforcementPause.PAUSED).first()).isFalse()
    }

    @Test
    fun `a user change ends the pause even when the level stays Watch`() = runTest {
        val rig = rig()
        rig.pause.pause()
        assertThat(rig.pause.isPaused()).isTrue()

        rig.pause.endPauseForUserChange()

        assertThat(rig.pause.isPaused()).isFalse()
        assertThat(rig.prefs.get(PolicyEnforcementPause.PAUSED).first()).isFalse()
    }

    @Test
    fun `a user change when the protection is not paused changes nothing`() = runTest {
        val rig = rig()

        rig.pause.endPauseForUserChange()

        assertThat(rig.pause.isPaused()).isFalse()
    }

    @Test
    fun `a pause that cannot store its mark reports a failure and changes no level`() = runTest {
        val rig = rig()
        rig.prefs.failWrites = true

        assertThat(rig.pause.pause()).isFalse()

        assertThat(rig.store.states.values.map { it.level }).containsExactly(Level.GUARD, Level.GUARD)
        assertThat(rig.pause.isPaused()).isFalse()
    }
}
