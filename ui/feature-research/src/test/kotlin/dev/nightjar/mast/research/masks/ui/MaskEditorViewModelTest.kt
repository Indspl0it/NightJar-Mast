package dev.nightjar.mast.research.masks.ui

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.research.masks.data.DiagMask
import dev.nightjar.mast.research.masks.data.LogCodeRange
import dev.nightjar.mast.research.masks.data.MaskTrial
import dev.nightjar.mast.research.masks.data.MaskTrialResult
import dev.nightjar.mast.research.masks.data.ProfileMaskSets
import dev.nightjar.mast.research.masks.data.MaskLibrary
import dev.nightjar.mast.research.masks.data.ObservedRates
import dev.nightjar.mast.research.masks.data.SsidRange
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.util.Optional

@OptIn(ExperimentalCoroutinesApi::class)
class MaskEditorViewModelTest {
    private val rates = object : ObservedRates {
        override suspend fun perLogCode() = mapOf(0xB0C0 to 20.0)
    }

    @Before
    fun main() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun reset() = Dispatchers.resetMain()

    private fun vm(withRates: Boolean = false) = MaskEditorViewModel(
        MaskLibrary(Optional.empty(), Optional.empty(), if (withRates) Optional.of(rates) else Optional.empty()),
    )

    @Test
    fun theDraftStartsFromTheFirstPresetAndApplyIsNotAvailable() = runTest {
        vm().uiState.test {
            val state = expectMostRecentItem()
            assertThat(state.loading).isFalse()
            assertThat(state.selectedPresetId).isEqualTo("builtin:security")
            assertThat(state.draft.hasLogCode(0xB0C0)).isTrue()
            assertThat(state.applyAvailable).isFalse()
            assertThat(state.templatesAvailable).isFalse()
        }
    }

    @Test
    fun rangesAddAndRemoveAndBadInputChangesNothing() = runTest {
        val viewModel = vm()
        viewModel.uiState.test {
            viewModel.selectPreset("builtin:rrc")
            val before = expectMostRecentItem().draft

            assertThat(viewModel.addRange(RangeKind.LOG_CODE, "0xBFFF-0xC000")).isFalse()
            assertThat(expectMostRecentItem().inputProblem).isEqualTo(InputProblem.OUT_OF_BOUNDS)
            assertThat(viewModel.addRange(RangeKind.LOG_CODE, "nope")).isFalse()
            assertThat(viewModel.addRange(RangeKind.SSID, "3000-3013", levels = 0)).isFalse()
            assertThat(expectMostRecentItem().draft).isEqualTo(before)

            assertThat(viewModel.addRange(RangeKind.LOG_CODE, "0xB193")).isTrue()
            assertThat(viewModel.addRange(RangeKind.SSID, "3000-3013", levels = SsidRange.HIGH)).isTrue()
            val after = expectMostRecentItem()
            assertThat(after.inputProblem).isNull()
            assertThat(after.selectedPresetId).isNull()
            assertThat(after.draft.hasLogCode(0xB193)).isTrue()
            assertThat(after.draft.ssids).containsExactly(SsidRange(3000, 3013, SsidRange.HIGH))

            viewModel.removeLogRange(LogCodeRange.single(0xB193))
            assertThat(expectMostRecentItem().draft.hasLogCode(0xB193)).isFalse()
        }
    }

    @Test
    fun theEstimateFollowsTheDraft() = runTest {
        val viewModel = vm(withRates = true)
        viewModel.uiState.test {
            viewModel.selectPreset("builtin:rrc")
            val estimate = expectMostRecentItem().estimate
            assertThat(estimate?.framesPerSecond).isEqualTo(20.0)
            assertThat(estimate?.unknownCodes).isEqualTo(3)
        }
    }

    @Test
    fun rangeTextParses() {
        assertThat(MaskEditorViewModel.parseRange("0xB0C0")).isEqualTo(0xB0C0 to 0xB0C0)
        assertThat(MaskEditorViewModel.parseRange(" 3000 - 3013 ")).isEqualTo(3000 to 3013)
        assertThat(MaskEditorViewModel.parseRange("10-5")).isNull()
        assertThat(MaskEditorViewModel.parseRange("1-2-3")).isNull()
        assertThat(MaskEditorViewModel.parseRange("-")).isNull()
    }

    private val profile = object : ProfileMaskSets {
        override suspend fun maskSets() = mapOf(
            "standard" to DiagMask("standard", logCodes = listOf(LogCodeRange(0xB0C0, 0xB0C0))),
        )
    }

    private class RecordingTrial(private val result: MaskTrialResult) : MaskTrial {
        val runs = mutableListOf<String>()
        var putBacks = 0
        override val setNames = setOf("minimal", "standard", "research")
        override suspend fun apply(setName: String): MaskTrialResult {
            runs += setName
            return result
        }

        override suspend fun putBack(): MaskTrialResult {
            putBacks++
            return MaskTrialResult.PUT_BACK
        }
    }

    private fun trialVm(trial: MaskTrial) = MaskEditorViewModel(
        MaskLibrary(Optional.of(profile), Optional.empty(), Optional.empty()),
        Optional.of(trial),
    )

    @Test
    fun anUnchangedProfileSetCanBeAppliedAndPutBackByTheUser() = runTest {
        val trial = RecordingTrial(MaskTrialResult.APPLIED)
        val vm = trialVm(trial)
        vm.uiState.test {
            val ready = expectMostRecentItem()
            assertThat(ready.selectedPresetId).isEqualTo("profile:standard")
            assertThat(ready.applyAvailable).isTrue()
            assertThat(ready.trialBlock).isNull()

            vm.tryMask()

            val done = expectMostRecentItem()
            assertThat(trial.runs).containsExactly("standard")
            assertThat(done.trialRunning).isFalse()
            assertThat(done.trialResult).isEqualTo(MaskTrialResult.APPLIED)
            assertThat(done.maskApplied).isTrue()
            assertThat(trial.putBacks).isEqualTo(0)

            vm.putBackMask()

            val back = expectMostRecentItem()
            assertThat(trial.putBacks).isEqualTo(1)
            assertThat(back.trialResult).isEqualTo(MaskTrialResult.PUT_BACK)
            assertThat(back.maskApplied).isFalse()
        }
    }

    @Test
    fun anEditedDraftOrABuiltInPresetCannotBeTried() = runTest {
        val trial = RecordingTrial(MaskTrialResult.APPLIED)
        val vm = trialVm(trial)
        vm.uiState.test {
            expectMostRecentItem()
            vm.addRange(RangeKind.LOG_CODE, "0xB0C1")
            val edited = expectMostRecentItem()
            assertThat(edited.applyAvailable).isFalse()
            assertThat(edited.trialBlock).isEqualTo(TrialBlock.NOT_A_PROFILE_SET)

            vm.selectPreset("builtin:security")
            assertThat(expectMostRecentItem().trialBlock).isEqualTo(TrialBlock.NOT_A_PROFILE_SET)

            vm.tryMask()
            assertThat(trial.runs).isEmpty()
        }
    }

    @Test
    fun withoutATrialBindingTheButtonSaysNotAvailable() = runTest {
        vm().uiState.test {
            assertThat(expectMostRecentItem().trialBlock).isEqualTo(TrialBlock.NOT_AVAILABLE)
        }
    }
}
