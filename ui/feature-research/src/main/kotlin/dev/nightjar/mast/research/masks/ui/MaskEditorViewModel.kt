package dev.nightjar.mast.research.masks.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.nightjar.mast.research.masks.data.DiagMask
import dev.nightjar.mast.research.masks.data.EventRange
import dev.nightjar.mast.research.masks.data.ImportResult
import dev.nightjar.mast.research.masks.data.LogCodeRange
import dev.nightjar.mast.research.masks.data.MaskLibrary
import dev.nightjar.mast.research.masks.data.MaskPreset
import dev.nightjar.mast.research.masks.data.MaskTrial
import dev.nightjar.mast.research.masks.data.MaskTrialResult
import dev.nightjar.mast.research.masks.data.PresetOrigin
import dev.nightjar.mast.research.masks.data.RateEstimate
import dev.nightjar.mast.research.masks.data.SsidRange
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.Optional
import javax.inject.Inject

/** Which part of the mask a range input edits. */
enum class RangeKind { LOG_CODE, SSID, EVENT }

/** Why a range input was refused. */
enum class InputProblem { NOT_A_RANGE, OUT_OF_BOUNDS, NO_LEVELS }

/** Why the mask trial is off. */
enum class TrialBlock {
    /** This build has no mask trial. */
    NOT_AVAILABLE,

    /** The draft is not an unchanged mask set of the device profile. The bridge tries only those. */
    NOT_A_PROFILE_SET,

    /** A trial runs now. */
    RUNNING,
}

/**
 * The state of the mask editor.
 *
 * @property estimate The rate estimate, or null when no observed rates are in this build.
 * @property applyAvailable True when the draft can be tried on the modem: a trial is bound, the
 *   draft is an unchanged profile mask set, and no trial runs.
 * @property trialBlock Why the trial is off, or null when [applyAvailable] is true.
 * @property trialResult The result of the last apply or put-back, or null.
 * @property maskApplied True when a mask set is on and the user did not put the original back yet.
 */
data class MaskEditorUiState(
    val loading: Boolean = true,
    val presets: List<MaskPreset> = emptyList(),
    val selectedPresetId: String? = null,
    val draft: DiagMask = DiagMask("draft"),
    val estimate: RateEstimate? = null,
    val ratesAvailable: Boolean = false,
    val templatesAvailable: Boolean = false,
    val templates: List<String> = emptyList(),
    val importResult: ImportResult? = null,
    val inputProblem: InputProblem? = null,
    val applyAvailable: Boolean = false,
    val trialBlock: TrialBlock? = TrialBlock.NOT_AVAILABLE,
    val trialRunning: Boolean = false,
    val trialResult: MaskTrialResult? = null,
    val maskApplied: Boolean = false,
)

/**
 * The DIAG log mask editor. It edits a draft. [tryMask] applies an unchanged profile mask set on
 * the modem through [MaskTrial]. [putBackMask] puts the original mask back. No timer does it.
 */
@HiltViewModel
class MaskEditorViewModel @Inject constructor(
    private val library: MaskLibrary,
    private val trial: Optional<MaskTrial> = Optional.empty(),
) : ViewModel() {
    private val state = MutableStateFlow(
        withTrial(MaskEditorUiState(ratesAvailable = library.hasRates, templatesAvailable = library.hasTemplates)),
    )
    private var estimateJob: Job? = null

    val uiState: StateFlow<MaskEditorUiState> = state.asStateFlow()
        .onStart { if (state.value.loading) load() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), state.value)

    private fun load() {
        viewModelScope.launch {
            val presets = library.presets()
            val templates = library.templatePaths()
            val first = presets.firstOrNull()
            update {
                it.copy(
                    loading = false,
                    presets = presets,
                    templates = templates,
                    selectedPresetId = it.selectedPresetId ?: first?.id,
                    draft = if (it.selectedPresetId == null && first != null) first.mask.copy(name = "draft") else it.draft,
                )
            }
            refreshEstimate()
        }
    }

    /** Starts the draft from the preset with [id]. */
    fun selectPreset(id: String) {
        val preset = state.value.presets.firstOrNull { it.id == id } ?: return
        update { it.copy(selectedPresetId = id, draft = preset.mask.copy(name = "draft"), inputProblem = null) }
        refreshEstimate()
    }

    /**
     * Adds a range from text: one value or `first-last`, in hex (`0xB0C0`) or decimal. [levels] is
     * used for SSID ranges only. A bad input sets [MaskEditorUiState.inputProblem] and changes nothing.
     */
    fun addRange(kind: RangeKind, text: String, levels: Int = SsidRange.ALL_LEVELS): Boolean {
        val range = parseRange(text)
        if (range == null) {
            update { it.copy(inputProblem = InputProblem.NOT_A_RANGE) }
            return false
        }
        if (kind == RangeKind.SSID && levels == 0) {
            update { it.copy(inputProblem = InputProblem.NO_LEVELS) }
            return false
        }
        val (first, last) = range
        val added = try {
            val draft = state.value.draft
            when (kind) {
                RangeKind.LOG_CODE -> draft.copy(logCodes = draft.logCodes + LogCodeRange(first, last))
                RangeKind.SSID -> draft.copy(ssids = draft.ssids + SsidRange(first, last, levels))
                RangeKind.EVENT -> draft.copy(events = draft.events + EventRange(first, last))
            }.normalized()
        } catch (_: IllegalArgumentException) {
            null
        }
        if (added == null) {
            update { it.copy(inputProblem = InputProblem.OUT_OF_BOUNDS) }
            return false
        }
        update { it.copy(draft = added, inputProblem = null, selectedPresetId = null) }
        refreshEstimate()
        return true
    }

    fun removeLogRange(range: LogCodeRange) = edit { it.copy(logCodes = it.logCodes - range) }

    fun removeSsidRange(range: SsidRange) = edit { it.copy(ssids = it.ssids - range) }

    fun removeEventRange(range: EventRange) = edit { it.copy(events = it.events - range) }

    fun clearInputProblem() {
        update { it.copy(inputProblem = null) }
    }

    /** Imports the template at [path] as a preset and starts the draft from it. */
    fun importTemplate(path: String) {
        viewModelScope.launch {
            val result = try {
                library.import(path)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                ImportResult.ReadFailed
            }
            update { current ->
                if (result is ImportResult.Imported) {
                    current.copy(
                        presets = current.presets.filterNot { it.id == result.preset.id } + result.preset,
                        selectedPresetId = result.preset.id,
                        draft = result.preset.mask.copy(name = "draft"),
                        importResult = result,
                    )
                } else {
                    current.copy(importResult = result)
                }
            }
            refreshEstimate()
        }
    }

    /**
     * Applies the selected profile mask set on the modem. The mask stays on, with no timer, until
     * [putBackMask] runs or the bridge session ends. Does nothing while
     * [MaskEditorUiState.applyAvailable] is false.
     */
    fun tryMask() {
        val current = state.value
        val port = trial.orElse(null) ?: return
        val setName = profileSetName(current, port) ?: return
        if (current.trialRunning) return
        update { it.copy(trialRunning = true, trialResult = null) }
        viewModelScope.launch {
            val result = try {
                port.apply(setName)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                MaskTrialResult.FAILED
            }
            update {
                it.copy(
                    trialRunning = false,
                    trialResult = result,
                    maskApplied = result == MaskTrialResult.APPLIED || it.maskApplied,
                )
            }
        }
    }

    /** Puts the original mask back after [tryMask]. Does nothing when no mask was applied. */
    fun putBackMask() {
        val current = state.value
        val port = trial.orElse(null) ?: return
        if (!current.maskApplied || current.trialRunning) return
        update { it.copy(trialRunning = true, trialResult = null) }
        viewModelScope.launch {
            val result = try {
                port.putBack()
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                MaskTrialResult.PUT_BACK_FAILED
            }
            update {
                it.copy(
                    trialRunning = false,
                    trialResult = result,
                    maskApplied = result != MaskTrialResult.PUT_BACK,
                )
            }
        }
    }

    private fun update(change: (MaskEditorUiState) -> MaskEditorUiState) {
        state.update { withTrial(change(it)) }
    }

    private fun withTrial(value: MaskEditorUiState): MaskEditorUiState {
        val port = trial.orElse(null)
        val block = when {
            port == null -> TrialBlock.NOT_AVAILABLE
            value.trialRunning -> TrialBlock.RUNNING
            profileSetName(value, port) == null -> TrialBlock.NOT_A_PROFILE_SET
            else -> null
        }
        return value.copy(applyAvailable = block == null, trialBlock = block)
    }

    private fun profileSetName(value: MaskEditorUiState, port: MaskTrial): String? {
        val id = value.selectedPresetId ?: return null
        val preset = value.presets.firstOrNull { it.id == id } ?: return null
        if (preset.origin != PresetOrigin.PROFILE) return null
        val name = preset.mask.name
        return name.takeIf { it in port.setNames }
    }

    private fun edit(change: (DiagMask) -> DiagMask) {
        update { it.copy(draft = change(it.draft), selectedPresetId = null) }
        refreshEstimate()
    }

    private fun refreshEstimate() {
        if (!library.hasRates) return
        estimateJob?.cancel()
        val draft = state.value.draft
        estimateJob = viewModelScope.launch {
            val estimate = library.estimate(draft)
            update { if (it.draft == draft) it.copy(estimate = estimate) else it }
        }
    }

    internal companion object {
        const val STOP_TIMEOUT_MS: Long = 5_000

        private const val HEX = 16

        /** One value or `first-last`, each in hex with `0x` or in decimal. Null for bad text. */
        fun parseRange(text: String): Pair<Int, Int>? {
            val parts = text.trim().split('-').map { it.trim() }
            if (parts.isEmpty() || parts.size > 2 || parts.any { it.isEmpty() }) return null
            val values = parts.map { parseValue(it) ?: return null }
            val first = values.first()
            val last = values.last()
            return if (first <= last) first to last else null
        }

        private fun parseValue(text: String): Int? =
            if (text.startsWith("0x", ignoreCase = true)) text.drop(2).toIntOrNull(HEX) else text.toIntOrNull()
    }
}
