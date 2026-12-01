package dev.nightjar.mast.ui.protect.rules.attack

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.ui.protect.rules.overrides.OverrideRuleRow
import org.junit.Test

/** The switch rows of the attack rules: what reads as on, and what a switch sets. */
class AttackSwitchTest {
    private fun row(featureId: String, selected: String?, known: Boolean = true) =
        OverrideRuleRow(featureId, listOf(VALUE_ON, VALUE_OFF), selected = selected, known = known)

    @Test
    fun `a known value other than off is on`() {
        assertThat(row(LOCKDOWN_ON_ATTACK, VALUE_ON).isOn()).isTrue()
        assertThat(row(AIRPLANE_ON_ATTACK, VALUE_AUTO).isOn()).isTrue()
        assertThat(row(LOCKDOWN_ON_ATTACK, VALUE_OFF).isOn()).isFalse()
    }

    @Test
    fun `an unknown value never reads as on`() {
        assertThat(row(LOCKDOWN_ON_ATTACK, VALUE_ON, known = false).isOn()).isFalse()
        assertThat(row(LOCKDOWN_ON_ATTACK, null).isOn()).isFalse()
    }

    @Test
    fun `the airplane rule turns on with its automatic value`() {
        assertThat(onValueOf(AIRPLANE_ON_ATTACK)).isEqualTo(VALUE_AUTO)
        assertThat(onValueOf(LOCKDOWN_ON_ATTACK)).isEqualTo(VALUE_ON)
    }
}
