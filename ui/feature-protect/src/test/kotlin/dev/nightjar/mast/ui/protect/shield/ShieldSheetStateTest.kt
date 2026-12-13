package dev.nightjar.mast.ui.protect.shield

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.feature.FeatureDescriptorYaml
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.core.api.model.policy.DesiredStateEntry
import dev.nightjar.mast.core.api.model.policy.PolicyState
import dev.nightjar.mast.core.api.read.AllowedNow
import dev.nightjar.mast.core.api.read.ChangeEntry
import dev.nightjar.mast.core.api.read.ChangeLog
import dev.nightjar.mast.core.api.read.JournalReadModel
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.core.api.service.control.PolicyEngineApi
import dev.nightjar.mast.core.api.read.AppliedRow
import dev.nightjar.mast.core.api.read.AppliedState
import dev.nightjar.mast.core.api.read.ProtectionState
import dev.nightjar.mast.core.api.read.ProtectionStateReader
import dev.nightjar.mast.core.api.read.ShieldState
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.ui.protect.RecordingPolicyEngine
import dev.nightjar.mast.ui.protect.home.vm.ShieldAvailability
import dev.nightjar.mast.ui.protect.home.vm.ShieldKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ShieldSheetStateTest {
    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private fun state(
        vararg shields: ShieldState,
    ) = ProtectionState(
        // Two SIMs, so a sheet opened for SIM 2 is for that SIM.
        policies = listOf(SimSlot.DEVICE, SimSlot(0), SimSlot(1)).map { PolicyState(it, Level.GUARD, updatedMs = 1) },
        shields = shields.toList(),
        updatedMs = 1,
    )

    private fun descriptor(
        id: String,
        group: String,
        restart: Boolean,
        capability: String = "ctl.net_type.disable_2g",
    ) = FeatureDescriptorYaml.decode(
        """
        id: $id
        kind: enforcement
        category: net_type_cipher_policy
        title: "@string/test_title"
        summary: "@string/test_summary"
        requires:
          all: [$capability]
          any: [sys.root]
        min_install_level: L1
        tiers: [T1]
        status: proven
        per_sim: false
        cost:
          text: "@string/test_cost"
          impact: coverage_loss
        revert:
          type: automatic
          text: "@string/test_revert"
        restart_required: $restart
        presets:
          watch: suggest
          guard: on_where_available
          lockdown: "on"
        shield:
          visible: true
          group: $group
          order: 10
        action_ids: [$id]
        safety_radio_write: true
        """.trimIndent(),
    )

    @Test
    fun `a modem hardening feature that writes a persistent value has its switch in the sheet`() {
        val built = shieldSheetState(
            "nv_hardening",
            listOf(descriptor("nv_hardening", "modem_hardening", restart = true, capability = "ctl.nv.write")),
            state(shields = arrayOf(ShieldState("nv_hardening", enabled = false, available = true))),
            simIndex = null,
        ) as ShieldSheetUiState.Ready
        // The modem settings group on Protect lists the setting and opens this sheet. No other screen has a
        // switch for it, so the sheet is the one place that changes it.
        assertThat(built.home).isNull()
        assertThat(built.restartRequired).isTrue()
        assertThat(built.title?.key).isEqualTo("test_title")
        assertThat(built.cost?.key).isEqualTo("test_cost")
    }

    @Test
    fun `a modem hardening feature that touches no persistent value has its home in the sheet`() {
        val built = shieldSheetState(
            "nv_hardening",
            listOf(descriptor("nv_hardening", "modem_hardening", restart = true)),
            state(shields = arrayOf(ShieldState("nv_hardening", enabled = false, available = true))),
            simIndex = null,
        ) as ShieldSheetUiState.Ready
        assertThat(built.home).isNull()
    }

    @Test
    fun `the attack and Wi-Fi features have their home on their rules screens`() {
        fun home(id: String) = (shieldSheetState(id, listOf(descriptor(id, "common", false)), null, null) as ShieldSheetUiState.Ready).home
        assertThat(home("lockdown_on_attack")).isEqualTo(ShieldHome.ATTACK_RULES)
        assertThat(home("radio_kill_switch")).isEqualTo(ShieldHome.ATTACK_RULES)
        assertThat(home("volte_vowifi_kill")).isEqualTo(ShieldHome.WIFI_RULES)
    }

    @Test
    fun `a toggle of a feature with its home on a rules screen writes nothing`() = runTest {
        val engine = RecordingPolicyEngine()
        val vm = ShieldSheetViewModel(
            reader(ShieldState("lockdown_on_attack", enabled = false, available = true)),
            null,
            engine = engine,
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        vm.show("lockdown_on_attack", null)
        vm.uiState.first { it is ShieldSheetUiState.Ready && it.availability == ShieldAvailability.AVAILABLE }
        vm.onToggle()
        assertThat(engine.overrides).isEmpty()
    }

    @Test
    fun `common descriptor with a radio write has its home in the sheet`() {
        val built = shieldSheetState(
            "common_write",
            listOf(descriptor("common_write", "common", restart = false)),
            null,
            simIndex = null,
        ) as ShieldSheetUiState.Ready
        assertThat(built.home).isNull()
        assertThat(built.key).isNull()
    }

    @Test
    fun `block 2G shows the ladder, the emergency option and the week count`() {
        val built = shieldSheetState(
            "block_2g",
            emptyList(),
            state(shields = arrayOf(ShieldState("block_2g", enabled = true, available = true, blockedThisWeek = 1))),
            simIndex = null,
        ) as ShieldSheetUiState.Ready
        assertThat(built.key).isEqualTo(ShieldKey.BLOCK_2G)
        assertThat(built.showLadder).isTrue()
        assertThat(built.on).isTrue()
        assertThat(built.blockedThisWeek).isEqualTo(1)
        assertThat(built.home).isNull()
    }

    @Test
    fun `no reported state is not available yet and off`() {
        val built = shieldSheetState("block_2g", emptyList(), null, null) as ShieldSheetUiState.Ready
        assertThat(built.availability).isEqualTo(ShieldAvailability.NOT_AVAILABLE_YET)
        assertThat(built.on).isFalse()
        assertThat(built.blockedThisWeek).isNull()
    }

    @Test
    fun `unknown feature is unknown`() {
        assertThat(shieldSheetState("no_such_feature", emptyList(), null, null))
            .isEqualTo(ShieldSheetUiState.Unknown("no_such_feature"))
    }

    @Test
    fun `descriptors still loading is loading`() {
        assertThat(shieldSheetState("block_2g", null, null, null)).isEqualTo(ShieldSheetUiState.Loading)
    }

    @Test
    fun `per-SIM state wins over the all-SIM state`() {
        val built = shieldSheetState(
            "block_2g",
            emptyList(),
            state(
                shields = arrayOf(
                    ShieldState("block_2g", enabled = false, available = true),
                    ShieldState("block_2g", sim = SimSlot(1), enabled = true, available = true),
                ),
            ),
            simIndex = 1,
        ) as ShieldSheetUiState.Ready
        assertThat(built.on).isTrue()
    }

    @Test
    fun `toggle without a policy engine writes nothing and says why`() = runTest {
        val reader = object : ProtectionStateReader {
            override fun state(): Flow<ProtectionState> =
                flowOf(state(shields = arrayOf(ShieldState("block_2g", enabled = true, available = true))))
        }
        val vm = ShieldSheetViewModel(reader, null)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        vm.show("block_2g", null)
        vm.uiState.first { it is ShieldSheetUiState.Ready }
        vm.onToggle()
        val ready = vm.uiState.value as ShieldSheetUiState.Ready
        assertThat(ready.notice).isEqualTo(ShieldNotice.NOT_AVAILABLE_YET)
        assertThat(ready.on).isTrue()
    }

    @Test
    fun `showing the sheet again clears the note of the earlier opening`() = runTest {
        val vm = ShieldSheetViewModel(reader(ShieldState("block_2g", enabled = true, available = true)), null)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        vm.show("block_2g", null)
        vm.uiState.first { it is ShieldSheetUiState.Ready }
        vm.onToggle()
        assertThat((vm.uiState.value as ShieldSheetUiState.Ready).notice).isEqualTo(ShieldNotice.NOT_AVAILABLE_YET)

        vm.show("block_2g", null)

        assertThat((vm.uiState.value as ShieldSheetUiState.Ready).notice).isNull()
    }

    private fun reader(vararg shields: ShieldState) =
        object : ProtectionStateReader {
            override fun state(): Flow<ProtectionState> = flowOf(state(*shields))
        }

    @Test
    fun `toggle stores the opposite value for the SIM of the sheet`() = runTest {
        val engine = RecordingPolicyEngine()
        val vm = ShieldSheetViewModel(reader(ShieldState("block_2g", enabled = true, available = true)), null, engine = engine)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        vm.show("block_2g", 1)
        vm.uiState.first { it is ShieldSheetUiState.Ready && it.availability == ShieldAvailability.AVAILABLE }
        vm.onToggle()
        assertThat(engine.overrides).containsExactly(Triple(SimSlot(1), "block_2g", "off"))
        val ready = vm.uiState.value as ShieldSheetUiState.Ready
        assertThat(ready.notice).isNull()
        assertThat(ready.saving).isFalse()
    }

    /** Drift holds in memory. */
    private class FakeDriftHolds(initial: Set<HeldFeature>) : ShieldDriftHolds {
        val state = MutableStateFlow(initial)
        val resumed = mutableListOf<String>()

        override val held: Flow<Set<HeldFeature>> = state

        override suspend fun resume(featureId: String) {
            resumed += featureId
            state.value = state.value.filterTo(HashSet()) { it.featureId != featureId }
        }

        override suspend fun release(featureId: String, sim: SimSlot?): Int {
            val before = state.value
            state.value = before.filterTo(HashSet()) {
                !(it.featureId == featureId && (sim == null || it.sim == sim || it.sim == SimSlot.DEVICE))
            }
            return before.size - state.value.size
        }
    }

    @Test
    fun `a paused feature shows the pause and resume ends it`() = runTest {
        val holds = FakeDriftHolds(setOf(HeldFeature("block_2g", SimSlot(0)), HeldFeature("other", SimSlot(1))))
        val vm = ShieldSheetViewModel(
            reader(ShieldState("block_2g", enabled = true, available = true)),
            null,
            RecordingPolicyEngine(),
            holds,
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        vm.show("block_2g", 1)
        vm.uiState.first { it is ShieldSheetUiState.Ready && it.paused }

        vm.onResume()

        assertThat(holds.resumed).containsExactly("block_2g")
        val ready = vm.uiState.value as ShieldSheetUiState.Ready
        assertThat(ready.paused).isFalse()
        assertThat(ready.resuming).isFalse()
    }

    @Test
    fun `Apply again ends a pause`() = runTest {
        val holds = FakeDriftHolds(setOf(HeldFeature("block_2g", SimSlot(0))))
        val vm = ShieldSheetViewModel(reader(ShieldState("block_2g", enabled = true, available = true)), null, null, holds)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        vm.show("block_2g", null)
        val ready = vm.uiState.first { it is ShieldSheetUiState.Ready && it.paused } as ShieldSheetUiState.Ready

        vm.onResume()
        assertThat(holds.resumed).containsExactly("block_2g")
        assertThat((vm.uiState.value as ShieldSheetUiState.Ready).paused).isFalse()
    }

    @Test
    fun `the sheet warns when the voice path check says calls may fail`() = runTest {
        val vm = ShieldSheetViewModel(
            reader(ShieldState("block_2g", enabled = true, available = true)),
            null,
            null,
            null,
            ShieldVoicePath { featureId, _ -> featureId == "block_2g" },
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        vm.show("block_2g", null)

        val ready = vm.uiState.first { it is ShieldSheetUiState.Ready && it.voiceWarning } as ShieldSheetUiState.Ready

        assertThat(ready.voiceWarning).isTrue()
    }

    @Test
    fun `the sheet shows no warning when the check fails`() = runTest {
        val failing = ShieldVoicePath { _, _ -> error("synthetic") }
        val vm = ShieldSheetViewModel(reader(ShieldState("block_2g", enabled = true, available = true)), null, null, null, failing)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        vm.show("block_2g", null)

        val ready = vm.uiState.first { it is ShieldSheetUiState.Ready } as ShieldSheetUiState.Ready

        assertThat(ready.voiceWarning).isFalse()
    }

    @Test
    fun `the sheet shows why 2G stays on and follows the changes of the voice guard`() = runTest {
        val hold = MutableStateFlow<ShieldVoiceHold?>(ShieldVoiceHold.WAITING_FOR_IMS)
        val vm = ShieldSheetViewModel(
            reader(ShieldState("block_2g", enabled = true, available = true)),
            null,
            null,
            null,
            null,
            ShieldVoiceHolds { featureId, simIndex -> if (featureId == "block_2g" && simIndex == 0) hold else flowOf(null) },
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        vm.show("block_2g", 0)

        val waiting = vm.uiState.first { it is ShieldSheetUiState.Ready && it.voiceHold != null } as ShieldSheetUiState.Ready
        assertThat(waiting.voiceHold).isEqualTo(ShieldVoiceHold.WAITING_FOR_IMS)

        hold.value = ShieldVoiceHold.IMS_NOT_REGISTERED
        val refused = vm.uiState.first {
            it is ShieldSheetUiState.Ready && it.voiceHold == ShieldVoiceHold.IMS_NOT_REGISTERED
        } as ShieldSheetUiState.Ready
        assertThat(refused.voiceHold).isEqualTo(ShieldVoiceHold.IMS_NOT_REGISTERED)

        hold.value = null
        val cleared = vm.uiState.first { it is ShieldSheetUiState.Ready && it.voiceHold == null }
        assertThat(cleared).isInstanceOf(ShieldSheetUiState.Ready::class.java)
    }

    @Test
    fun `the sheet shows no hold line when the voice guard source fails`() = runTest {
        val failing = ShieldVoiceHolds { _, _ -> flow { error("synthetic") } }
        val vm = ShieldSheetViewModel(
            reader(ShieldState("block_2g", enabled = true, available = true)),
            null,
            null,
            null,
            null,
            failing,
        )
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        vm.show("block_2g", 0)

        val ready = vm.uiState.first { it is ShieldSheetUiState.Ready } as ShieldSheetUiState.Ready

        assertThat(ready.voiceHold).isNull()
    }

    @Test
    fun `a feature that is not paused shows no pause`() = runTest {
        val holds = FakeDriftHolds(setOf(HeldFeature("other", SimSlot.DEVICE)))
        val vm = ShieldSheetViewModel(reader(ShieldState("block_2g", enabled = true, available = true)), null, null, holds)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        vm.show("block_2g", null)
        val ready = vm.uiState.first { it is ShieldSheetUiState.Ready } as ShieldSheetUiState.Ready

        assertThat(ready.paused).isFalse()
        vm.onResume()
        assertThat(holds.resumed).isEmpty()
    }

    @Test
    fun `toggle without a SIM is for the whole phone and turns an off shield on`() = runTest {
        val engine = RecordingPolicyEngine()
        val vm = ShieldSheetViewModel(reader(ShieldState("block_2g", enabled = false, available = true)), null, engine = engine)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        vm.show("block_2g", null)
        vm.uiState.first { it is ShieldSheetUiState.Ready && it.availability == ShieldAvailability.AVAILABLE }
        vm.onToggle()
        assertThat(engine.overrides).containsExactly(Triple(SimSlot.DEVICE, "block_2g", "on"))
    }

    @Test
    fun `a failed toggle says so and keeps the old value`() = runTest {
        val engine = RecordingPolicyEngine().apply { failure = IllegalStateException("refused") }
        val on = reader(ShieldState("block_2g", enabled = true, available = true))
        val vm = ShieldSheetViewModel(on, null, engine = engine)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        vm.show("block_2g", null)
        vm.uiState.first { it is ShieldSheetUiState.Ready && it.availability == ShieldAvailability.AVAILABLE }
        vm.onToggle()
        val failed = vm.uiState.value as ShieldSheetUiState.Ready
        assertThat(failed.notice).isEqualTo(ShieldNotice.FAILED)
        assertThat(failed.saving).isFalse()
        assertThat(failed.on).isTrue()
    }

    @Test
    fun `shield not on this phone ignores toggles`() = runTest {
        val reader = object : ProtectionStateReader {
            override fun state(): Flow<ProtectionState> =
                flowOf(state(shields = arrayOf(ShieldState("hide_sim_id", enabled = false, available = false))))
        }
        val vm = ShieldSheetViewModel(reader, null)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        vm.show("hide_sim_id", null)
        vm.uiState.first { it is ShieldSheetUiState.Ready && it.availability == ShieldAvailability.NOT_ON_THIS_PHONE }
        vm.onToggle()
        assertThat((vm.uiState.value as ShieldSheetUiState.Ready).notice).isNull()
    }

    @Test
    fun `an absent shield with a change still applied takes off only`() = runTest {
        val reader = object : ProtectionStateReader {
            override fun state(): Flow<ProtectionState> =
                flowOf(state(shields = arrayOf(ShieldState("hide_sim_id", enabled = false, available = false))))
        }
        val vm = ShieldSheetViewModel(reader, null)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        vm.show("hide_sim_id", null)
        val absent = vm.uiState.first {
            it is ShieldSheetUiState.Ready && it.availability == ShieldAvailability.NOT_ON_THIS_PHONE
        } as ShieldSheetUiState.Ready
        val applied = AppliedRow(featureId = "hide_sim_id", state = AppliedState.APPLIED, sinceMs = 1_000L, readbackMs = 1_000L)

        // An update dropped the feature for this phone while its change is applied: Off must stay possible.
        assertThat(absent.takesOffOnly()).isFalse()
        assertThat(absent.copy(applied = listOf(applied)).takesOffOnly()).isTrue()
        assertThat(absent.copy(applied = listOf(applied.copy(state = AppliedState.FAILED, failureReason = "apply_failed"))).takesOffOnly()).isFalse()
        assertThat(absent.copy(applied = listOf(applied)).takesChange()).isFalse()
    }

    @Test
    fun `the off-only button sends off, also when off is already stored and the change is still applied`() = runTest {
        val reader = object : ProtectionStateReader {
            override fun state(): Flow<ProtectionState> =
                flowOf(state(shields = arrayOf(ShieldState("hide_sim_id", enabled = false, available = false))))
        }
        val applied = AppliedRow(featureId = "hide_sim_id", state = AppliedState.APPLIED, sinceMs = 1_000L, readbackMs = 1_000L)
        val journal = object : JournalReadModel {
            override fun appliedNow(): Flow<List<AppliedRow>> = flowOf(listOf(applied))
            override fun allowedNow(): Flow<AllowedNow> = flowOf(AllowedNow(rows = emptyList()))
            override fun changeLog(limit: Int): Flow<ChangeLog> = flowOf(ChangeLog(entries = emptyList()))
            override fun changesIn(span: TimeSpan): Flow<List<ChangeEntry>> = flowOf(emptyList())
            override fun lastChangesOf(featureId: String, limit: Int): Flow<List<ChangeEntry>> = flowOf(emptyList())
        }
        val recording = RecordingPolicyEngine()
        // The user already chose Off for the whole phone, and the revert has not happened yet.
        val engine = object : PolicyEngineApi by recording {
            override val desired = MutableStateFlow(listOf(DesiredStateEntry(SimSlot.DEVICE, "hide_sim_id", "off", "override", 0L)))
        }
        val vm = ShieldSheetViewModel(reader, null, engine = engine, journal = journal)
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
        vm.show("hide_sim_id", null)
        val ready = vm.uiState.first {
            it is ShieldSheetUiState.Ready && it.takesOffOnly() && it.choice == ShieldChoice.OFF
        } as ShieldSheetUiState.Ready
        assertThat(ready.takesChange()).isFalse()

        // Before the fix the stored Off made the tap a no-op, so the button was a dead control.
        vm.onChoose(ShieldChoice.OFF)
        vm.uiState.first { it is ShieldSheetUiState.Ready && !it.saving }
        // On and the level default take no change in this state.
        vm.onChoose(ShieldChoice.ON)
        vm.onChoose(ShieldChoice.LEVEL_DEFAULT)

        assertThat(recording.overrides).containsExactly(Triple(SimSlot.DEVICE, "hide_sim_id", "off"))
    }
}
