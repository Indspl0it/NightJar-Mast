package dev.nightjar.mast.ui.health.state.lsposed

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.feature.FeatureDescriptorYaml
import dev.nightjar.mast.dal.api.provider.extra.HookState
import org.junit.Test

class LsposedStateTest {
    private fun descriptor(id: String, level: String) = FeatureDescriptorYaml.decode(
        """
        id: $id
        kind: enforcement
        category: net_type_cipher_policy
        title: "@string/test_title"
        summary: "@string/test_summary"
        requires:
          all: [ctl.net_type.disable_2g]
          any: [sys.root]
        min_install_level: $level
        tiers: [T1]
        status: proven
        per_sim: false
        cost:
          text: "@string/test_cost"
          impact: coverage_loss
        revert:
          type: automatic
          text: "@string/test_revert"
        restart_required: false
        presets:
          watch: suggest
          guard: on_where_available
          lockdown: "on"
        shield:
          visible: true
          group: common
          order: 10
        action_ids: [$id]
        """.trimIndent(),
    )

    @Test
    fun `unknown or absent plug-in reads not active`() {
        assertThat(lsposedRowState(null)).isEqualTo(LsposedRowState.NOT_ACTIVE)
        assertThat(lsposedRowState(HookState.ABSENT)).isEqualTo(LsposedRowState.NOT_ACTIVE)
        assertThat(lsposedRowState(HookState.LOADING)).isEqualTo(LsposedRowState.STARTING)
        assertThat(lsposedRowState(HookState.DEGRADED)).isEqualTo(LsposedRowState.DEGRADED)
        assertThat(lsposedRowState(HookState.ACTIVE)).isEqualTo(LsposedRowState.ACTIVE)
    }

    @Test
    fun `the guide lists only the install level 3 features`() {
        val list = lsposedFeatures(
            listOf(descriptor("b_hook", "L3"), descriptor("plain", "L1"), descriptor("a_hook", "L3")),
        )
        assertThat(list.map { it.id }).containsExactly("a_hook", "b_hook").inOrder()
    }

    @Test
    fun `a feature that two descriptors name shows once`() {
        val list = lsposedFeatures(listOf(descriptor("a_hook", "L3"), descriptor("a_hook", "L3")))
        assertThat(list).hasSize(1)
    }
}
