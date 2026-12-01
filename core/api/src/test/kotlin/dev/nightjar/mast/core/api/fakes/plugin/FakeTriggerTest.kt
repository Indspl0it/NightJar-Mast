package dev.nightjar.mast.core.api.fakes.plugin

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.feature.PresetValue
import dev.nightjar.mast.core.api.trigger.PolicyOverlay
import dev.nightjar.mast.core.api.trigger.TriggerKind
import dev.nightjar.mast.core.api.trigger.TriggerState
import dev.nightjar.mast.dal.api.plugin.CORE_API_LEVEL
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertFailsWith

class FakeTriggerTest {

    private val overlay = PolicyOverlay(mapOf("block_2g" to PresetValue.On))

    @Test
    fun statesEmitTheCurrentStateFirstAndThenEachChange() = runTest {
        val trigger = FakeTrigger(kind = TriggerKind.SCHEDULE)

        trigger.states().test {
            assertThat(awaitItem()).isEqualTo(TriggerState.inactive(FakeTrigger.INACTIVE_REASON))
            trigger.activate(overlay, reasonKey = "trigger_night", untilWallMs = 1_000L)
            assertThat(awaitItem()).isEqualTo(TriggerState(true, overlay, "trigger_night", 1_000L))
            trigger.deactivate("trigger_day")
            assertThat(awaitItem()).isEqualTo(TriggerState.inactive("trigger_day"))
            expectNoEvents()
        }
        assertThat(trigger.kind).isEqualTo(TriggerKind.SCHEDULE)
    }

    @Test
    fun anEqualStateIsNotEmittedAgain() = runTest {
        val trigger = FakeTrigger()

        trigger.states().test {
            awaitItem()
            trigger.deactivate()
            expectNoEvents()
        }
    }

    @Test
    fun aLateCollectorGetsOnlyTheCurrentState() = runTest {
        val trigger = FakeTrigger()
        trigger.activate(overlay)
        trigger.activate(null, reasonKey = "trigger_marker")

        trigger.states().test {
            assertThat(awaitItem()).isEqualTo(TriggerState(true, null, "trigger_marker", null))
            expectNoEvents()
        }
        assertThat(trigger.state.value.active).isTrue()
    }

    @Test
    fun anInvalidStateIsRefusedAndNotRecorded() {
        val trigger = FakeTrigger()

        assertFailsWith<IllegalArgumentException> { trigger.activate(overlay, reasonKey = " ") }
        assertFailsWith<IllegalArgumentException> { trigger.activate(overlay, untilWallMs = -1L) }
        assertFailsWith<IllegalArgumentException> { trigger.deactivate("") }

        assertThat(trigger.callLog.calls).isEmpty()
        assertThat(trigger.state.value).isEqualTo(TriggerState.inactive(FakeTrigger.INACTIVE_REASON))
    }

    @Test
    fun everyCallIsRecorded() {
        val trigger = FakeTrigger()
        val active = TriggerState(true, overlay, "trigger_place", null)

        trigger.states()
        trigger.set(active)
        trigger.deactivate()

        assertThat(trigger.callLog.methods()).containsExactly("states", "set", "set").inOrder()
        assertThat(trigger.callLog.callsTo("set").first().args).containsExactly(active)
    }

    @Test
    fun metaSupportsTheCurrentApiLevel() {
        val meta = FakeTrigger().meta

        assertThat(meta.id).isEqualTo("fake_trigger")
        assertThat(CORE_API_LEVEL in meta.apiLevels).isTrue()
    }
}
