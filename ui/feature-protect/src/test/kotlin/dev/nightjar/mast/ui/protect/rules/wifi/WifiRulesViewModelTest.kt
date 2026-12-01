package dev.nightjar.mast.ui.protect.rules.wifi

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.trigger.Trigger
import dev.nightjar.mast.core.api.trigger.TriggerKind
import dev.nightjar.mast.core.api.trigger.TriggerState
import dev.nightjar.mast.dal.api.plugin.PluginMeta
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.ui.protect.RecordingPolicyEngine
import dev.nightjar.mast.ui.protect.rules.overrides.OverrideNotice
import dev.nightjar.mast.ui.protect.rules.overrides.RuleOverridesPort
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WifiRulesViewModelTest {
    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private class FakeTrigger(id: String, val state: MutableStateFlow<TriggerState>) : Trigger {
        override val meta = PluginMeta(
            id = id,
            version = 1,
            apiLevels = 1..1,
            requires = emptySet(),
            provides = emptySet(),
        )
        override val kind: TriggerKind = TriggerKind.WIFI

        override fun states(): Flow<TriggerState> = state
    }

    /** Overrides that follow each engine write, like the real store. */
    private class FakeOverrides : RuleOverridesPort {
        val state = MutableStateFlow<Map<String, String>>(emptyMap())
        override val overrides: Flow<Map<String, String>> = state
    }

    private fun state(active: Boolean, reason: String = "r") =
        TriggerState(active = active, overlay = null, reasonKey = reason, untilWallMs = null)

    private fun TestScope.model(
        triggers: Set<Trigger> = emptySet(),
        engine: RecordingPolicyEngine? = null,
        port: RuleOverridesPort? = null,
        counts: WifiCountsFeed? = null,
    ) = WifiRulesViewModel(triggers, engine, port, counts).also { vm ->
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.uiState.collect {} }
    }

    @Test
    fun `familiarity follows the trusted and untrusted triggers`() = runTest {
        val trusted = FakeTrigger(WIFI_TRUSTED_TRIGGER, MutableStateFlow(state(active = false)))
        val untrusted = FakeTrigger(WIFI_UNTRUSTED_TRIGGER, MutableStateFlow(state(active = false)))
        val vm = model(setOf(trusted, untrusted))
        assertThat(vm.uiState.first { it.now != WifiNow.UNKNOWN }.now).isEqualTo(WifiNow.OFF)
        trusted.state.value = state(active = true)
        assertThat(vm.uiState.value.now).isEqualTo(WifiNow.FAMILIAR)
        trusted.state.value = state(active = false)
        untrusted.state.value = state(active = true)
        assertThat(vm.uiState.value.now).isEqualTo(WifiNow.UNFAMILIAR)
        untrusted.state.value = state(active = true, reason = WIFI_UNKNOWN_REASON)
        assertThat(vm.uiState.value.now).isEqualTo(WifiNow.CANNOT_TELL)
    }

    @Test
    fun `no Wi-Fi trigger says not available`() = runTest {
        val vm = model()
        assertThat(vm.uiState.first { it.now != WifiNow.UNKNOWN }.now).isEqualTo(WifiNow.NOT_AVAILABLE)
    }

    @Test
    fun `a choice writes the Wi-Fi calling override for the whole phone`() = runTest {
        val engine = RecordingPolicyEngine()
        val port = FakeOverrides()
        val vm = model(engine = engine, port = port)
        vm.uiState.first { it.rules.rows.single().known }
        assertThat(vm.uiState.value.rules.rows.single().selected).isNull()
        vm.onChoice(VOWIFI_FEATURE, VOWIFI_FAMILIAR_ONLY)
        assertThat(engine.overrides).containsExactly(Triple(SimSlot.DEVICE, VOWIFI_FEATURE, VOWIFI_FAMILIAR_ONLY))
        assertThat(vm.uiState.value.rules.notice).isEqualTo(OverrideNotice.SAVED)
        port.state.value = mapOf(VOWIFI_FEATURE to VOWIFI_FAMILIAR_ONLY)
        assertThat(vm.uiState.value.rules.rows.single().selected).isEqualTo(VOWIFI_FAMILIAR_ONLY)
        vm.onChoice(VOWIFI_FEATURE, null)
        assertThat(engine.overrides.last()).isEqualTo(Triple(SimSlot.DEVICE, VOWIFI_FEATURE, null))
    }

    @Test
    fun `no engine changes nothing, a failed write says so, an unknown choice is ignored`() = runTest {
        val none = model()
        none.onChoice(VOWIFI_FEATURE, VOWIFI_OFF)
        assertThat(none.uiState.value.rules.notice).isEqualTo(OverrideNotice.NOT_AVAILABLE_YET)

        val engine = RecordingPolicyEngine().apply { failure = IllegalStateException("refused") }
        val vm = model(engine = engine, port = FakeOverrides())
        vm.onChoice(VOWIFI_FEATURE, "mode:made_up")
        assertThat(vm.uiState.value.rules.notice).isNull()
        vm.onChoice(VOWIFI_FEATURE, VOWIFI_OFF)
        assertThat(vm.uiState.value.rules.notice).isEqualTo(OverrideNotice.FAILED)
        assertThat(vm.uiState.value.rules.saving).isEmpty()
        assertThat(vm.uiState.value.rules.rows.single().selected).isNull()
    }

    @Test
    fun `the counts follow their source, and a failed source says not readable`() = runTest {
        val source = MutableStateFlow(WifiCounts(familiar = 2, seenNew = 5))
        val vm = model(counts = WifiCountsFeed { source })
        assertThat(vm.uiState.value.counts).isEqualTo(WifiCounts(2, 5))
        source.value = WifiCounts(3, 4)
        assertThat(vm.uiState.value.counts).isEqualTo(WifiCounts(3, 4))
        assertThat(vm.uiState.value.countsUnreadable).isFalse()

        val failed = model(counts = WifiCountsFeed { flow { throw IllegalStateException("db closed") } })
        assertThat(failed.uiState.value.counts).isNull()
        assertThat(failed.uiState.value.countsUnreadable).isTrue()

        val unbound = model()
        assertThat(unbound.uiState.value.counts).isNull()
        assertThat(unbound.uiState.value.countsUnreadable).isFalse()
    }
}
