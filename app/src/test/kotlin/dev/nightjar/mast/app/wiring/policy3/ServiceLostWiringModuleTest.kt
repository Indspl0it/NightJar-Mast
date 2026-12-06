package dev.nightjar.mast.app.wiring.policy3

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.app.wiring.towers.UntrustedMark
import dev.nightjar.mast.app.wiring.towers.UntrustedTowerMarks
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.enforcement.actions.support.ReactiveTrigger
import dev.nightjar.mast.enforcement.actions.support.ReactiveTriggerSource
import dev.nightjar.mast.policy.autoblock.AppBlock
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Test

// Synthetic test data only: test PLMN 001-01.

class ServiceLostWiringModuleTest {
    private val avoid = "avoid_suspect_cell"
    private val appBlock = AppBlock("lte:001-01:7:100", null, 1L)
    private val userMark = UntrustedMark(2, "gsm:001-01:1:2")

    private fun marks(user: List<UntrustedMark>, app: AppBlock?) =
        UntrustedTowerMarks(MutableStateFlow(user), MutableStateFlow(app))

    @Test
    fun `a change from the app block is ignored`() {
        val marks = marks(emptyList(), appBlock)

        assertThat(ServiceLostWiringModule.isAppBlockChange(marks, avoid, 0)).isTrue()
    }

    @Test
    fun `a change from the mark of the user is not ignored, also while an app block exists`() {
        // The mark of the user wins over the app block, so a loss that it caused gets its notice.
        val marks = marks(listOf(userMark), appBlock)

        assertThat(ServiceLostWiringModule.isAppBlockChange(marks, avoid, 0)).isFalse()
    }

    @Test
    fun `a change from the mark of the user alone is not ignored`() {
        val marks = marks(listOf(userMark), null)

        assertThat(ServiceLostWiringModule.isAppBlockChange(marks, avoid, 0)).isFalse()
    }

    @Test
    fun `a change with no trigger in use is not ignored`() {
        val marks = marks(emptyList(), null)

        assertThat(ServiceLostWiringModule.isAppBlockChange(marks, avoid, 0)).isFalse()
    }

    @Test
    fun `a change of another feature is not ignored`() {
        val marks = marks(emptyList(), appBlock)

        assertThat(ServiceLostWiringModule.isAppBlockChange(marks, "radio_kill_switch", 0)).isFalse()
    }

    @Test
    fun `the check reads the trigger of the SIM of the change`() {
        val seen = mutableListOf<SimSlot>()
        val source = ReactiveTriggerSource { _, sim ->
            seen += sim
            if (sim.index == 1) {
                ReactiveTrigger(
                    "${UntrustedTowerMarks.APP_BLOCK_ID_PREFIX}${appBlock.cellKey}",
                    appBlock.cellKey,
                )
            } else {
                ReactiveTrigger(
                    "${UntrustedTowerMarks.USER_MARK_ID_PREFIX}${userMark.cellKey}",
                    userMark.cellKey,
                )
            }
        }

        assertThat(ServiceLostWiringModule.isAppBlockChange(source, avoid, 1)).isTrue()
        assertThat(ServiceLostWiringModule.isAppBlockChange(source, avoid, 0)).isFalse()
        assertThat(seen).containsExactly(SimSlot(1), SimSlot(0)).inOrder()
    }
}
