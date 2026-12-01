package dev.nightjar.mast.core.api.action

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.policy.DesiredStateEntry
import dev.nightjar.mast.dal.api.plugin.SimSlot
import org.junit.Test
import kotlin.test.assertFailsWith

class ActionStatesTest {

    private val target = Target("block_2g", SimSlot(0))

    @Test
    fun targetNeedsAFeatureId() {
        assertFailsWith<IllegalArgumentException> { Target("", SimSlot(0)) }
        assertFailsWith<IllegalArgumentException> { Target("  ", SimSlot.DEVICE) }
        assertThat(Target("airplane_mode", SimSlot.DEVICE).sim.isDevice).isTrue()
    }

    @Test
    fun actualStateHasThreeCases() {
        val present = ActualState(target, value = "on")
        val absent = ActualState(target, value = null, absent = true)
        val unknown = ActualState.unknown(target)

        assertThat(present.known).isTrue()
        assertThat(absent.known).isTrue()
        assertThat(unknown.known).isFalse()
        assertFailsWith<IllegalArgumentException> { ActualState(target, value = "on", absent = true) }
    }

    @Test
    fun emptyValueIsAPresentValue() {
        assertThat(ActualState(target, value = "").known).isTrue()
    }

    @Test
    fun desiredStateComesFromAPolicyEntry() {
        val entry = DesiredStateEntry(SimSlot(1), "block_2g", "on", "level", computedMs = 10L)

        assertThat(DesiredState.of(entry) { if (it == "on") "01" else "00" })
            .isEqualTo(DesiredState(Target("block_2g", SimSlot(1)), "01", "level"))
    }

    @Test
    fun planNeedsAKnownPreviousState() {
        assertFailsWith<IllegalArgumentException> {
            Plan(target, previousValue = null, previousAbsent = false, newValue = "on", mechanism = "setting")
        }
        assertFailsWith<IllegalArgumentException> {
            Plan(target, previousValue = "off", previousAbsent = true, newValue = "on", mechanism = "setting")
        }
    }

    @Test
    fun planMustChangeTheValueAndNameAMechanism() {
        assertFailsWith<IllegalArgumentException> {
            Plan(target, previousValue = "on", previousAbsent = false, newValue = "on", mechanism = "setting")
        }
        assertFailsWith<IllegalArgumentException> {
            Plan(target, previousValue = "off", previousAbsent = false, newValue = "on", mechanism = " ")
        }
        val create = Plan(target, previousValue = null, previousAbsent = true, newValue = "on", mechanism = "setting")
        assertThat(create.risky).isFalse()
    }

    @Test
    fun planExpectsOnlyItsPreviousState() {
        val plan = Plan(target, previousValue = "off", previousAbsent = false, newValue = "on", mechanism = "setting")
        val create = Plan(target, previousValue = null, previousAbsent = true, newValue = "on", mechanism = "setting")

        assertThat(plan.expects(ActualState(target, "off"))).isTrue()
        assertThat(plan.expects(ActualState(target, "on"))).isFalse()
        assertThat(plan.expects(ActualState(target, null, absent = true))).isFalse()
        assertThat(plan.expects(ActualState.unknown(target))).isFalse()
        assertThat(plan.expects(ActualState(Target("block_2g", SimSlot(1)), "off"))).isFalse()
        assertThat(create.expects(ActualState(target, null, absent = true))).isTrue()
        assertThat(create.expects(ActualState.unknown(target))).isFalse()
    }
}
