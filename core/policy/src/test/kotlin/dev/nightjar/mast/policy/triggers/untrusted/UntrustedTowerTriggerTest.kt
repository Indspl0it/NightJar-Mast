package dev.nightjar.mast.policy.triggers.untrusted

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.feature.PresetValue
import dev.nightjar.mast.core.api.trigger.TriggerKind
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Test

class UntrustedTowerTriggerTest {
    @Test
    fun `a mark makes the trigger active and sets avoid suspect cell to on with no end time`() {
        val state = UntrustedTowerTrigger.stateOf(true)

        assertThat(state.active).isTrue()
        assertThat(state.untilWallMs).isNull()
        assertThat(state.reasonKey).isEqualTo(UntrustedTowerTrigger.REASON)
        assertThat(state.overlay?.values).containsExactly("avoid_suspect_cell", PresetValue.On)
    }

    @Test
    fun `no mark gives an inactive state with no overlay`() {
        val state = UntrustedTowerTrigger.stateOf(false)

        assertThat(state.active).isFalse()
        assertThat(state.overlay).isNull()
        assertThat(state.reasonKey).isEqualTo(UntrustedTowerTrigger.REASON_INACTIVE)
    }

    @Test
    fun `the trigger follows the marks and ends when the last mark goes`() = runTest {
        val marked = MutableStateFlow(false)
        val trigger = UntrustedTowerTrigger(marked)

        assertThat(trigger.kind).isEqualTo(TriggerKind.MANUAL)
        trigger.states().test {
            assertThat(awaitItem().active).isFalse()
            marked.value = true
            assertThat(awaitItem().active).isTrue()
            marked.value = false
            assertThat(awaitItem().active).isFalse()
            cancelAndIgnoreRemainingEvents()
        }
    }
}
