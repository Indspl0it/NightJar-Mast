package dev.nightjar.mast.ui.protect.rules.wifi

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.service.control.PolicyEngineApi
import dev.nightjar.mast.core.api.trigger.Trigger
import dev.nightjar.mast.core.api.trigger.TriggerKind
import dev.nightjar.mast.core.api.trigger.TriggerState
import dev.nightjar.mast.ui.protect.rules.overrides.OverrideRuleSpec
import dev.nightjar.mast.ui.protect.rules.overrides.OverrideRules
import dev.nightjar.mast.ui.protect.rules.overrides.OverrideRulesState
import dev.nightjar.mast.ui.protect.rules.overrides.RuleOverridesPort
import dev.nightjar.mast.ui.protect.rules.overrides.overrideRulesStart
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import java.util.Optional
import javax.inject.Inject

/** How familiar the Wi-Fi network is now, as the Wi-Fi triggers report it. */
enum class WifiNow {
    /** No Wi-Fi trigger is installed. */
    NOT_AVAILABLE,

    /** The triggers report no state yet. */
    UNKNOWN,

    /** The phone has no Wi-Fi connection. */
    OFF,

    /** The phone used this network on at least 3 separate days. */
    FAMILIAR,

    /** The phone is on a network that is not familiar. */
    UNFAMILIAR,

    /** NightJar cannot tell if the network is familiar. It counts as not familiar. */
    CANNOT_TELL,
}

/**
 * The Wi-Fi rules screen state.
 *
 * @property now How familiar the current network is.
 * @property rules The Wi-Fi calling rule and its write state.
 * @property counts How many familiar and new networks NightJar keeps, or null when no source is bound or
 *   it has not answered.
 * @property countsUnreadable True when the counts source failed. The screen says "not readable".
 */
data class WifiRulesUiState(
    val now: WifiNow = WifiNow.UNKNOWN,
    val rules: OverrideRulesState = overrideRulesStart(WIFI_RULES),
    val counts: WifiCounts? = null,
    val countsUnreadable: Boolean = false,
)

/** The feature ID of the Wi-Fi calling and VoLTE rule. */
const val VOWIFI_FEATURE: String = "volte_vowifi_kill"

/** Wi-Fi calling is not changed by NightJar. */
const val VOWIFI_ALLOWED: String = "off"

/** Wi-Fi calling is on only on a familiar Wi-Fi network. */
const val VOWIFI_FAMILIAR_ONLY: String = "mode:vowifi_trusted_only"

/** Wi-Fi calling is off on every network. VoLTE stays as it is. */
const val VOWIFI_OFF: String = "mode:vowifi_off"

/** The rules of the Wi-Fi rules screen. Null is the level value. */
val WIFI_RULES: List<OverrideRuleSpec> = listOf(
    OverrideRuleSpec(VOWIFI_FEATURE, listOf(null, VOWIFI_FAMILIAR_ONLY, VOWIFI_ALLOWED, VOWIFI_OFF)),
)

/** The ID of the trigger that is active on a familiar Wi-Fi network. */
const val WIFI_TRUSTED_TRIGGER: String = "wifi_trusted"

/** The ID of the trigger that is active on a Wi-Fi network that is not familiar. */
const val WIFI_UNTRUSTED_TRIGGER: String = "wifi_untrusted"

/** The reason key of the untrusted trigger when NightJar cannot tell. */
const val WIFI_UNKNOWN_REASON: String = "policy_wifi_unknown_reason"

/** How familiar the network is, from the states of the trusted and the untrusted trigger. */
fun wifiNow(installed: Boolean, trusted: TriggerState?, untrusted: TriggerState?): WifiNow = when {
    !installed -> WifiNow.NOT_AVAILABLE
    trusted?.active == true -> WifiNow.FAMILIAR
    untrusted?.active == true ->
        if (untrusted.reasonKey == WIFI_UNKNOWN_REASON) WifiNow.CANNOT_TELL else WifiNow.UNFAMILIAR
    trusted == null && untrusted == null -> WifiNow.UNKNOWN
    else -> WifiNow.OFF
}

/**
 * The Wi-Fi rules model. NightJar learns which networks are familiar: the user never marks one. The
 * screen shows how familiar the current network is and sets what Wi-Fi calling does: follow the
 * level, only on familiar Wi-Fi, always allowed, or off. A choice writes straight to the policy
 * engine for the whole phone.
 */
@HiltViewModel
class WifiRulesViewModel internal constructor(
    triggers: Set<@JvmSuppressWildcards Trigger>,
    engine: PolicyEngineApi?,
    port: RuleOverridesPort?,
    countsFeed: WifiCountsFeed? = null,
) : ViewModel() {
    @Inject
    internal constructor(
        triggers: Set<@JvmSuppressWildcards Trigger>,
        engine: Optional<PolicyEngineApi>,
        port: Optional<RuleOverridesPort>,
        countsFeed: Optional<WifiCountsFeed>,
    ) : this(triggers, engine.orElse(null), port.orElse(null), countsFeed.orElse(null))

    private val rules = OverrideRules(WIFI_RULES, engine, port, viewModelScope)

    private val wifiTriggers = triggers.filter { it.kind == TriggerKind.WIFI }
    private val trusted = wifiTriggers.firstOrNull { it.meta.id == WIFI_TRUSTED_TRIGGER }
    private val untrusted = wifiTriggers.firstOrNull { it.meta.id == WIFI_UNTRUSTED_TRIGGER }

    private val now: Flow<WifiNow> = combine(stateOf(trusted), stateOf(untrusted)) { t, u ->
        wifiNow(trusted != null || untrusted != null, t, u)
    }

    /** The counts: a value, null before the first answer, or a failure. */
    private val counts: Flow<CountsRead> = countsFeed?.counts()
        ?.map<WifiCounts, CountsRead> { CountsRead.Value(it) }
        ?.onStart { emit(CountsRead.Pending) }
        ?.catch { error ->
            if (error is CancellationException) throw error
            NjLog.w(TAG, "Wi-Fi counts not readable: ${error.javaClass.simpleName}")
            emit(CountsRead.Failed)
        }
        ?: flowOf(CountsRead.Pending)

    private sealed interface CountsRead {
        data object Pending : CountsRead

        data object Failed : CountsRead

        data class Value(val counts: WifiCounts) : CountsRead
    }

    /** The single screen state. */
    val uiState: StateFlow<WifiRulesUiState> = combine(now, rules.state, counts) { now, rules, read ->
        WifiRulesUiState(
            now = now,
            rules = rules,
            counts = (read as? CountsRead.Value)?.counts,
            countsUnreadable = read == CountsRead.Failed,
        )
    }.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS),
        WifiRulesUiState(rules = rules.initial),
    )

    /** The user chose [value] for the rule [featureId]. */
    fun onChoice(featureId: String, value: String?) = rules.onChoice(featureId, value)

    /** The screen showed the notice. */
    fun onNoticeShown() = rules.onNoticeShown()

    private fun stateOf(trigger: Trigger?): Flow<TriggerState?> = trigger?.states()
        ?.map<TriggerState, TriggerState?> { it }
        ?.onStart { emit(null) }
        ?.catch { error ->
            if (error is CancellationException) throw error
            // A failed trigger reads as unknown: the screen says it cannot tell, which is neutral.
            NjLog.w(TAG, "Wi-Fi trigger state not readable: ${error.javaClass.simpleName}")
            emit(null)
        }
        ?: flowOf(null)

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
        const val TAG = "NjPolicy"
    }
}
