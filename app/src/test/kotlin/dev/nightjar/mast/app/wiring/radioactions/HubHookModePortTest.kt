package dev.nightjar.mast.app.wiring.radioactions

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.provider.extra.HookAction
import dev.nightjar.mast.dal.api.provider.extra.HookPolicyKind
import dev.nightjar.mast.dal.api.provider.extra.HookPolicyRule
import dev.nightjar.mast.dal.api.provider.extra.HookPolicyTable
import dev.nightjar.mast.dal.api.provider.extra.HookState
import dev.nightjar.mast.enforcement.actions.hook_mode.HookModeStatus
import nightjar.contract.v1.PipelineHealth
import org.junit.Test

class HubHookModePortTest {
    private val table = HookPolicyTable(
        version = 5,
        rules = listOf(
            HookPolicyRule(HookPolicyKind.ESIM, "download", HookAction.BLOCK),
            HookPolicyRule(HookPolicyKind.ESIM, "", HookAction.PROMPT),
        ),
        defaultAction = HookAction.ALLOW,
    )

    @Test
    fun `the mode of a kind is its first rule without a match key, else the default`() {
        assertThat(HubHookModePort.modeOf(table, HookPolicyKind.ESIM)).isEqualTo(HookAction.PROMPT)
        // A kind with no rule at all takes the default.
        val noRules = HookPolicyTable(version = 6, rules = emptyList(), defaultAction = HookAction.ALLOW)
        assertThat(HubHookModePort.modeOf(noRules, HookPolicyKind.ESIM)).isEqualTo(HookAction.ALLOW)
    }

    @Test
    fun `a mode change replaces only the entry of its kind`() {
        val next = HubHookModePort.withMode(table, HookPolicyKind.ESIM, HookAction.BLOCK)

        assertThat(HubHookModePort.modeOf(next, HookPolicyKind.ESIM)).isEqualTo(HookAction.BLOCK)
        assertThat(next.rules).contains(HookPolicyRule(HookPolicyKind.ESIM, "download", HookAction.BLOCK))
        assertThat(next.rules.count { it.kind == HookPolicyKind.ESIM && it.match.isEmpty() }).isEqualTo(1)
        assertThat(next.defaultAction).isEqualTo(HookAction.ALLOW)
    }

    @Test
    fun `a hook is ready when it reports OK, also while the phone process is not registered yet`() {
        val ok = PipelineHealth(state = PipelineHealth.State.STATE_OK)
        val down = PipelineHealth(state = PipelineHealth.State.STATE_DOWN)

        assertThat(HubHookModePort.statusOf(HookState.ACTIVE, ok)).isEqualTo(HookModeStatus.READY)
        assertThat(HubHookModePort.statusOf(HookState.ACTIVE, null)).isEqualTo(HookModeStatus.UNRESOLVED)
        assertThat(HubHookModePort.statusOf(HookState.DEGRADED, down)).isEqualTo(HookModeStatus.UNRESOLVED)
        assertThat(HubHookModePort.statusOf(HookState.LOADING, ok)).isEqualTo(HookModeStatus.READY)
        assertThat(HubHookModePort.statusOf(HookState.LOADING, null)).isEqualTo(HookModeStatus.STARTING)
        assertThat(HubHookModePort.statusOf(HookState.ABSENT, ok)).isEqualTo(HookModeStatus.ABSENT)
    }
}
