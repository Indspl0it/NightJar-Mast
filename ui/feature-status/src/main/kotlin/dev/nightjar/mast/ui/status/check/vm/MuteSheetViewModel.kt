package dev.nightjar.mast.ui.status.check.vm

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.nightjar.mast.core.api.read.CheckKind
import java.time.Instant
import java.time.ZoneId
import java.util.Optional
import javax.inject.Inject
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** How long a check is muted. */
enum class MuteChoice {
    ONE_HOUR,
    UNTIL_TOMORROW,
    UNTIL_UNMUTED,
}

/** Where the save is. [DONE] closes the sheet. [FAILED] keeps it open with a failure line. */
enum class MuteStep {
    IDLE,
    SAVING,
    DONE,
    FAILED,
}

/** The pure rules of the mute choices. */
object MuteRules {
    const val HOUR_MS: Long = 60L * 60 * 1000

    /** The end time of a choice, or null for "until I unmute". "Until tomorrow" ends at the next local midnight. */
    fun endsAt(choice: MuteChoice, nowMs: Long, zone: ZoneId): Long? = when (choice) {
        MuteChoice.ONE_HOUR -> nowMs + HOUR_MS
        MuteChoice.UNTIL_TOMORROW -> Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate().plusDays(1)
            .atStartOfDay(zone).toInstant().toEpochMilli()
        MuteChoice.UNTIL_UNMUTED -> null
    }
}

/** The state of the mute sheet. [available] is false when no mute store is bound. */
data class MuteSheetState(
    val kind: CheckKind?,
    val choice: MuteChoice,
    val step: MuteStep,
    val available: Boolean,
    val nowMs: Long,
    val zone: ZoneId,
)

@HiltViewModel
class MuteSheetViewModel internal constructor(
    private val control: CheckMuteControl?,
    private val clock: () -> Long,
    private val zone: () -> ZoneId,
) : ViewModel() {
    @Inject
    constructor(control: Optional<CheckMuteControl>) : this(
        control.orElse(null),
        System::currentTimeMillis,
        ZoneId::systemDefault,
    )

    private val mutable = MutableStateFlow(
        MuteSheetState(null, MuteChoice.ONE_HOUR, MuteStep.IDLE, control != null, clock(), zone()),
    )
    val uiState: StateFlow<MuteSheetState> = mutable.asStateFlow()

    /** Opens the sheet for the check with this key. The time reference is taken here. */
    fun show(checkId: String) {
        val kind = CheckKind.fromKey(checkId)
        mutable.value = mutable.value.copy(kind = kind, step = MuteStep.IDLE, nowMs = clock(), zone = zone())
    }

    fun choose(choice: MuteChoice) {
        if (mutable.value.step == MuteStep.SAVING) return
        mutable.value = mutable.value.copy(choice = choice, step = MuteStep.IDLE)
    }

    /** Saves the mute. It applies at once. A failed save is shown and nothing is retried. */
    fun save() {
        val state = mutable.value
        val kind = state.kind ?: return
        val port = control ?: return
        if (state.step == MuteStep.SAVING) return
        mutable.value = state.copy(step = MuteStep.SAVING)
        viewModelScope.launch {
            val saved = try {
                port.mute(kind, MuteRules.endsAt(state.choice, state.nowMs, state.zone))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            mutable.value = mutable.value.copy(step = if (saved) MuteStep.DONE else MuteStep.FAILED)
        }
    }
}
