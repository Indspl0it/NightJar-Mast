package dev.nightjar.mast.ui.protect.rules.attack

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.nightjar.mast.core.api.service.control.PolicyEngineApi
import dev.nightjar.mast.ui.protect.rules.overrides.OverrideRuleSpec
import dev.nightjar.mast.ui.protect.rules.overrides.OverrideRules
import dev.nightjar.mast.ui.protect.rules.overrides.OverrideRulesState
import dev.nightjar.mast.ui.protect.rules.overrides.RuleOverridesPort
import dev.nightjar.mast.ui.protect.rules.overrides.overrideRulesStart
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import java.util.Optional
import javax.inject.Inject

/** The feature ID of "Lock down on attack". */
const val LOCKDOWN_ON_ATTACK: String = "lockdown_on_attack"

/** The feature ID of "Airplane mode on attack". */
const val AIRPLANE_ON_ATTACK: String = "radio_kill_switch"

/** The override value that turns a switch on. */
const val VALUE_ON: String = "on"

/** The override value that turns a switch or an automatic reaction off. */
const val VALUE_OFF: String = "off"

/** The override value of a reaction that starts on its own on a likely attack. */
const val VALUE_AUTO: String = "auto:likely_attack"

/**
 * The rules of the attack rules screen. "Lock down on attack" is off unless the user turns it on.
 * "Airplane mode on attack" starts only after the user's opt-in (an automatic override), and then
 * only in Lockdown on a likely attack. Both read as off while no override is stored.
 */
val ATTACK_RULES: List<OverrideRuleSpec> = listOf(
    OverrideRuleSpec(LOCKDOWN_ON_ATTACK, listOf(VALUE_ON, VALUE_OFF), whenUnset = VALUE_OFF),
    OverrideRuleSpec(AIRPLANE_ON_ATTACK, listOf(VALUE_AUTO, VALUE_OFF), whenUnset = VALUE_OFF),
)

/**
 * The attack rules screen state.
 *
 * @property rules The rules the user sets, and their write state.
 */
data class AttackRulesUiState(
    val rules: OverrideRulesState = overrideRulesStart(ATTACK_RULES),
)

/**
 * The attack rules model. The user turns "Lock down on attack" on or off and opts in or out of
 * airplane mode on attack. A choice writes straight to the policy engine for the whole phone, and
 * the screen shows the stored value back. NightJar starts no other reaction by itself: it avoids a
 * tower only when the user marks the tower as untrusted, and the screen says so.
 */
@HiltViewModel
class AttackRulesViewModel internal constructor(
    engine: PolicyEngineApi?,
    port: RuleOverridesPort?,
) : ViewModel() {
    @Inject
    internal constructor(
        engine: Optional<PolicyEngineApi>,
        port: Optional<RuleOverridesPort>,
    ) : this(engine.orElse(null), port.orElse(null))

    private val rules = OverrideRules(ATTACK_RULES, engine, port, viewModelScope)

    /** The single screen state. */
    val uiState: StateFlow<AttackRulesUiState> = rules.state
        .map { AttackRulesUiState(rules = it) }
        .stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS),
            AttackRulesUiState(rules = rules.initial),
        )

    /** The user chose [value] for the rule [featureId]. */
    fun onChoice(featureId: String, value: String?) = rules.onChoice(featureId, value)

    /** The screen showed the notice. */
    fun onNoticeShown() = rules.onNoticeShown()

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
    }
}
