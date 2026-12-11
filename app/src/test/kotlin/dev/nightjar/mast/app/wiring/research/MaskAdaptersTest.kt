package dev.nightjar.mast.app.wiring.research

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.model.CommandOutcome
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.registry.profile.ProfileMaskSet
import dev.nightjar.mast.dal.registry.profile.SsidEntry
import dev.nightjar.mast.research.masks.data.LogCodeRange
import dev.nightjar.mast.research.masks.data.MaskTrialResult
import dev.nightjar.mast.research.masks.data.SsidRange
import dev.nightjar.mast.store.api.ModemRateRow
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.MaskSet
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import dev.nightjar.mast.dal.registry.profile.LogCodeRange as ProfileLogCodeRange
import dev.nightjar.mast.dal.registry.profile.ProfileMaskSets as DeviceMaskSets
import dev.nightjar.mast.dal.registry.profile.SsidRange as ProfileSsidRange

@OptIn(ExperimentalCoroutinesApi::class)
class MaskAdaptersTest {

    @get:Rule
    val folder = TemporaryFolder()

    private fun set(
        base: String? = null,
        logs: List<ProfileLogCodeRange> = emptyList(),
        ssidRanges: List<ProfileSsidRange> = emptyList(),
        ssids: List<SsidEntry> = emptyList(),
    ) = ProfileMaskSet(base = base, ssidRanges = ssidRanges, ssids = ssids, logCodes = logs)

    @Test
    fun profileSetsBecomeEditorMasksWithSplitsLevelsAndBase() = runTest {
        val sets = DeviceMaskSets(
            minimal = set(logs = listOf(ProfileLogCodeRange(0xB0C0, 0xB0C0))),
            standard = set(
                base = "minimal",
                logs = listOf(ProfileLogCodeRange(0x1FFE, 0x2001), ProfileLogCodeRange(0x20000, 0x20001)),
                ssidRanges = listOf(ProfileSsidRange(0, 5_000, 0x3L)),
                ssids = listOf(SsidEntry(9_000, null)),
            ),
            research = set(ssids = listOf(SsidEntry(10, 0L))),
        )
        val masks = DeviceProfileMaskSets(StandardTestDispatcher(testScheduler)) { sets }.maskSets()

        assertThat(masks.keys).containsExactly("minimal", "standard", "research")
        val standard = masks.getValue("standard")
        // The base set is merged in; the range across 0x1FFF/0x2000 is split; the bad range is left out.
        assertThat(standard.logCodes).containsExactly(
            LogCodeRange(0x1FFE, 0x1FFF),
            LogCodeRange(0x2000, 0x2001),
            LogCodeRange(0xB0C0, 0xB0C0),
        )
        assertThat(standard.ssids).containsExactly(
            SsidRange(0, 4_095, 0x3),
            SsidRange(4_096, 5_000, 0x3),
            SsidRange(9_000, 9_000, SsidRange.ALL_LEVELS),
        )
        // A level mask with no level bits enables nothing.
        assertThat(masks.getValue("research").isEmpty).isTrue()
    }

    @Test
    fun noMatchedProfileGivesNoSets() = runTest {
        assertThat(DeviceProfileMaskSets(StandardTestDispatcher(testScheduler)) { null }.maskSets()).isEmpty()
    }

    @Test
    fun templatesListOnlyCfgFilesUnderTheRootsAndReadBounded() = runTest {
        val root = folder.newFolder("odm", "etc")
        val diag = java.io.File(root, "diag").apply { mkdirs() }
        java.io.File(diag, "a.cfg").writeBytes(ByteArray(100) { 1 })
        java.io.File(diag, "notes.txt").writeText("x")
        val outside = folder.newFile("outside.cfg").apply { writeText("y") }
        val templates = PartitionMaskTemplates(listOf(root), StandardTestDispatcher(testScheduler))

        val paths = templates.list()

        assertThat(paths).containsExactly(java.io.File(diag, "a.cfg").canonicalPath)
        assertThat(templates.read(paths.single(), 10)).hasLength(10)
        assertThat(templates.read(outside.canonicalPath, 10)).isNull()
        assertThat(templates.read(java.io.File(diag, "notes.txt").canonicalPath, 10)).isNull()
        assertThat(templates.read(java.io.File(diag, "../diag/a.cfg").path, 200)).hasLength(100)
    }

    @Test
    fun observedRatesAreModemWideMetaCountsPerSecond() = runTest {
        val rows = listOf(
            ModemRateRow(tsMs = 1L, msgClass = "meta_0xb0c0", count = 300, bytes = 0L),
            ModemRateRow(tsMs = 2L, msgClass = "meta_0xb0c0", count = 300, bytes = 0L),
            ModemRateRow(tsMs = 3L, msgClass = "f3_total", count = 999, bytes = 0L),
            ModemRateRow(tsMs = 4L, simId = 0L, msgClass = "meta_0xb0c1", count = 999, bytes = 0L),
        )
        val rates = StoredLogCodeRates({ _, _ -> rows }, { 1_000_000L }).perLogCode()

        assertThat(rates).containsExactly(0xB0C0, 2.0)
        assertThat(StoredLogCodeRates.codeOf("meta_other")).isNull()
    }

    private class FakeMaskBridge(var applyResult: CommandOutcome = CommandOutcome.Success(ByteArray(0))) {
        val calls = mutableListOf<String>()
        var restoreResult: CommandOutcome = CommandOutcome.Success(ByteArray(0))
        var sessionApplyFails = false

        suspend fun apply(set: MaskSet): CommandOutcome {
            calls += "apply:$set"
            if (set == MaskSet.MASK_SET_MINIMAL && sessionApplyFails) return CommandOutcome.Timeout
            return if (set == MaskSet.MASK_SET_MINIMAL) CommandOutcome.Success(ByteArray(0)) else applyResult
        }

        suspend fun restore(): CommandOutcome {
            calls += "restore"
            return restoreResult
        }
    }

    private fun trial(
        bridge: FakeMaskBridge,
        scope: kotlinx.coroutines.CoroutineScope,
        applied: MutableList<String> = mutableListOf(),
    ) = BridgeMaskTrial(
        sendApply = bridge::apply,
        restore = bridge::restore,
        sessionSet = { MaskSet.MASK_SET_MINIMAL },
        scope = scope,
        onApplied = { applied += "applied:$it" },
        onPutBack = { applied += "put_back" },
    )

    @Test
    fun anAppliedSetIsKeptForTheNextSessionUntilPutBack() = runTest {
        val bridge = FakeMaskBridge()
        val kept = mutableListOf<String>()
        val trial = trial(bridge, backgroundScope, kept)

        trial.apply("research")
        assertThat(kept).containsExactly("applied:MASK_SET_RESEARCH")

        trial.putBack()
        assertThat(kept).containsExactly("applied:MASK_SET_RESEARCH", "put_back").inOrder()
    }

    @Test
    fun aRefusedOrFailedApplyAndAFailedPutBackKeepNothingNew() = runTest {
        val kept = mutableListOf<String>()
        trial(FakeMaskBridge(CommandOutcome.Refused(RefuseReason.entries.first(), "x")), backgroundScope, kept).apply("standard")
        trial(FakeMaskBridge(CommandOutcome.Timeout), backgroundScope, kept).apply("standard")
        val stuck = FakeMaskBridge().apply {
            sessionApplyFails = true
            restoreResult = CommandOutcome.Timeout
        }
        trial(stuck, backgroundScope, kept).putBack()

        assertThat(kept).isEmpty()
    }

    @Test
    fun applyKeepsTheMaskOnWithNoTimerAndPutBackAppliesTheSessionSet() = runTest {
        val bridge = FakeMaskBridge()
        val trial = trial(bridge, backgroundScope)

        assertThat(trial.apply("research")).isEqualTo(MaskTrialResult.APPLIED)
        assertThat(bridge.calls).containsExactly("apply:MASK_SET_RESEARCH")
        assertThat(testScheduler.currentTime).isEqualTo(0L)

        assertThat(trial.putBack()).isEqualTo(MaskTrialResult.PUT_BACK)
        assertThat(bridge.calls).containsExactly("apply:MASK_SET_RESEARCH", "apply:MASK_SET_MINIMAL").inOrder()
    }

    @Test
    fun aRefusedMaskChangesNothing() = runTest {
        val bridge = FakeMaskBridge(CommandOutcome.Refused(RefuseReason.entries.first(), "mask_set_invalid"))

        assertThat(trial(bridge, backgroundScope).apply("standard")).isEqualTo(MaskTrialResult.REFUSED)
        assertThat(bridge.calls).containsExactly("apply:MASK_SET_STANDARD")
    }

    @Test
    fun aTimedOutApplyIsReportedAndNothingIsPutBackByItself() = runTest {
        val bridge = FakeMaskBridge(CommandOutcome.Timeout)

        assertThat(trial(bridge, backgroundScope).apply("standard")).isEqualTo(MaskTrialResult.FAILED)
        assertThat(bridge.calls).containsExactly("apply:MASK_SET_STANDARD")
    }

    @Test
    fun whenTheSessionSetFailsPutBackRestoresTheOriginalMaskOrReports() = runTest {
        val bridge = FakeMaskBridge().apply { sessionApplyFails = true }
        assertThat(trial(bridge, backgroundScope).putBack()).isEqualTo(MaskTrialResult.PUT_BACK)
        assertThat(bridge.calls.last()).isEqualTo("restore")

        bridge.restoreResult = CommandOutcome.Timeout
        assertThat(trial(bridge, backgroundScope).putBack()).isEqualTo(MaskTrialResult.PUT_BACK_FAILED)
    }

    @Test
    fun anUnknownSetNameIsRefusedWithoutACall() = runTest {
        val bridge = FakeMaskBridge()
        assertThat(trial(bridge, backgroundScope).apply("custom")).isEqualTo(MaskTrialResult.REFUSED)
        assertThat(bridge.calls).isEmpty()
    }
}
