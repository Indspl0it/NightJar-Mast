package dev.nightjar.mast.core.api.trigger

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.feature.PresetValue
import org.junit.Test
import kotlin.test.assertFailsWith

class TriggerStateTest {

    private val overlay = PolicyOverlay(mapOf("block_2g" to PresetValue.On))

    @Test
    fun overlayNeedsAtLeastOneNamedFeature() {
        assertFailsWith<IllegalArgumentException> { PolicyOverlay(emptyMap()) }
        assertFailsWith<IllegalArgumentException> { PolicyOverlay(mapOf("" to PresetValue.On)) }
        assertFailsWith<IllegalArgumentException> { PolicyOverlay(mapOf(" " to PresetValue.On)) }
    }

    @Test
    fun overlayKeepsTypedPresetValues() {
        val mixed = PolicyOverlay(mapOf("block_2g" to PresetValue.Block, "scan_mode" to PresetValue.Mode("strict")))

        assertThat(mixed.values["scan_mode"]).isEqualTo(PresetValue.Mode("strict"))
        assertThat(mixed.values["block_2g"]?.text).isEqualTo(PresetValue.Block.text)
    }

    @Test
    fun inactiveStateHasNoOverlayAndNoEndTime() {
        assertFailsWith<IllegalArgumentException> { TriggerState(false, overlay, "reason", null) }
        assertFailsWith<IllegalArgumentException> { TriggerState(false, null, "reason", 1_000L) }
        assertThat(TriggerState.inactive("reason")).isEqualTo(TriggerState(false, null, "reason", null))
    }

    @Test
    fun stateNeedsAReasonAndAValidEndTime() {
        assertFailsWith<IllegalArgumentException> { TriggerState(true, overlay, "", null) }
        assertFailsWith<IllegalArgumentException> { TriggerState.inactive(" ") }
        assertFailsWith<IllegalArgumentException> { TriggerState(true, overlay, "reason", -1L) }
        assertThat(TriggerState(true, overlay, "reason", 0L).untilWallMs).isEqualTo(0L)
    }

    @Test
    fun overlayAppliesOnlyWhileActiveAndBeforeTheEnd() {
        val open = TriggerState(true, overlay, "reason", untilWallMs = null)
        val timed = TriggerState(true, overlay, "reason", untilWallMs = 2_000L)

        assertThat(open.overlayAt(Long.MAX_VALUE)).isEqualTo(overlay)
        assertThat(timed.overlayAt(1_999L)).isEqualTo(overlay)
        assertThat(timed.overlayAt(2_000L)).isNull()
        assertThat(timed.overlayAt(Long.MAX_VALUE)).isNull()
        assertThat(TriggerState.inactive("reason").overlayAt(0L)).isNull()
    }

    @Test
    fun activeStateWithoutOverlayOnlyMarksTheCondition() {
        assertThat(TriggerState(true, null, "reason", null).overlayAt(0L)).isNull()
    }

    @Test
    fun triggerKindsAreTheFiveConditions() {
        assertThat(TriggerKind.entries.map { it.name })
            .containsExactly("SCHEDULE", "PLACE", "WIFI", "INCIDENT", "MANUAL").inOrder()
    }
}
