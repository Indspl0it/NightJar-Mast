package dev.nightjar.mast.ui.onboarding.level

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.security.NjLog
import dev.nightjar.mast.core.api.service.control.PolicyEngineApi
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.ui.design.chart.core.ChartNetworkType
import dev.nightjar.mast.ui.design.chart.core.NetworkAccess
import java.util.Optional
import javax.inject.Inject
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * One level card.
 *
 * @property ladder the network types the level allows or blocks, from [LevelPolicies].
 * @property recommended true for the one level with the "Recommended" tag.
 */
data class LevelOption(
    val level: Level,
    val ladder: Map<ChartNetworkType, NetworkAccess>,
    val recommended: Boolean,
)

/**
 * The level screen.
 *
 * @property unknownTowersProven true when the pre-emptive block of unknown towers is proven. When
 *   false, the Lockdown cost line does not promise it.
 * @property saving true while the level is being written. The button is then disabled.
 * @property error the reason of the last failed write, or [UNKNOWN_ERROR] when it had none.
 * @property done true after a successful write. The flow then finishes onboarding.
 */
data class LevelUiState(
    val options: List<LevelOption>,
    val selected: Level,
    val unknownTowersProven: Boolean,
    val saving: Boolean = false,
    val error: String? = null,
    val done: Boolean = false,
) {
    companion object {
        /** The error value when the failed write gave no reason. */
        const val UNKNOWN_ERROR: String = ""
    }
}

/**
 * The network type policy of each level.
 *
 * The frozen policy API has no level model with network type rules yet, so the table lives here.
 * It follows the level definitions: Watch changes nothing, Guard blocks 2G, Lockdown blocks 3G
 * and 2G.
 */
object LevelPolicies {
    /** The ladder of [level]. */
    fun ladder(level: Level): Map<ChartNetworkType, NetworkAccess> {
        val blocked = when (level) {
            Level.WATCH -> emptySet()
            Level.GUARD -> setOf(ChartNetworkType.TwoG)
            Level.LOCKDOWN -> setOf(ChartNetworkType.TwoG, ChartNetworkType.ThreeG)
        }
        return ChartNetworkType.entries.associateWith {
            if (it in blocked) NetworkAccess.Blocked else NetworkAccess.Allowed
        }
    }

    /** The cards in the order weakest first. The order never pushes a stricter level. */
    fun options(): List<LevelOption> =
        Level.entries.map { LevelOption(it, ladder(it), recommended = it == RECOMMENDED) }

    /** The recommended level, selected on first run. */
    val RECOMMENDED: Level = Level.GUARD
}

/**
 * Picks the level and writes it through the policy engine.
 *
 * The policy engine binding is optional. When this build has none, "Start protecting" finishes
 * onboarding without a write: NightJar then only watches until the engine starts, and Protect
 * shows the level later.
 */
@HiltViewModel
class LevelViewModel internal constructor(
    private val policy: PolicyEngineApi?,
    unknownTowersProven: Boolean,
) : ViewModel() {

    @Inject
    constructor(policy: Optional<PolicyEngineApi>) : this(policy.orElse(null), unknownTowersProven = false)

    private val state = MutableStateFlow(
        LevelUiState(
            options = LevelPolicies.options(),
            selected = LevelPolicies.RECOMMENDED,
            unknownTowersProven = unknownTowersProven,
        ),
    )

    /** The screen state. */
    val uiState: StateFlow<LevelUiState> = state.asStateFlow()

    /** Selects [level]. Ignored while a write runs. */
    fun select(level: Level) {
        state.update { if (it.saving) it else it.copy(selected = level, error = null) }
    }

    /** Writes the selected level. On success the state is done. On failure the button comes back. */
    fun start() {
        val current = state.value
        if (current.saving || current.done) return
        state.value = current.copy(saving = true, error = null)
        viewModelScope.launch {
            val engine = policy
            if (engine == null) {
                state.update { it.copy(saving = false, done = true) }
                return@launch
            }
            try {
                engine.setLevel(SimSlot.DEVICE, current.selected)
                state.update { it.copy(saving = false, done = true) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Every failure, also a checked one from the engine (for example an I/O error),
                // brings the button back. None may end the view model scope.
                val reason = e.message?.takeIf(String::isNotBlank) ?: LevelUiState.UNKNOWN_ERROR
                // The screen shows one plain sentence. The cause goes to the log by its type only.
                NjLog.w(TAG, "The level was not saved: ${e.javaClass.simpleName}.")
                state.update { it.copy(saving = false, error = reason) }
            }
        }
    }
}

private const val TAG = "LevelViewModel"
