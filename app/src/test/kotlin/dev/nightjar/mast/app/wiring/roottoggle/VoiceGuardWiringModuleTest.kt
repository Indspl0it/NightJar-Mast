package dev.nightjar.mast.app.wiring.roottoggle

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.action.PreflightResult
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.enforcement.actions.block_2g.VoiceGuard
import dev.nightjar.mast.enforcement.actions.block_2g.VoiceGuardReason
import dev.nightjar.mast.enforcement.actions.block_2g.VolteChange
import dev.nightjar.mast.enforcement.actions.block_2g.VolteHeldOff
import dev.nightjar.mast.enforcement.actions.block_2g.VolteSwitch
import dev.nightjar.mast.ui.protect.shield.ShieldVoiceHold
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Test

class VoiceGuardWiringModuleTest {
    @Test
    fun `every reason of the guard has one line on the sheet`() {
        assertThat(VoiceGuardReason.entries.map { VoiceGuardWiringModule.holdOf(it) }.toSet())
            .containsExactlyElementsIn(ShieldVoiceHold.entries)
    }

    @Test
    fun `the sheet of 2G follows the reason of its SIM`() = runTest {
        val reasons = MutableStateFlow(mapOf(1 to VoiceGuardReason.WAITING_FOR_IMS))

        assertThat(VoiceGuardWiringModule.holdsOf(reasons, "block_2g", 1).first()).isEqualTo(ShieldVoiceHold.WAITING_FOR_IMS)
        assertThat(VoiceGuardWiringModule.holdsOf(reasons, "block_2g", 0).first()).isNull()
    }

    @Test
    fun `the sheet of the whole phone shows the reason of the first SIM that has one`() = runTest {
        val reasons = MutableStateFlow(
            mapOf(1 to VoiceGuardReason.VOLTE_NOT_READABLE, 0 to VoiceGuardReason.IMS_NOT_REGISTERED),
        )

        assertThat(VoiceGuardWiringModule.holdsOf(reasons, "block_2g", null).first())
            .isEqualTo(ShieldVoiceHold.IMS_NOT_REGISTERED)
    }

    @Test
    fun `the sheets of cell avoid and the network hints show why 2G stays on`() = runTest {
        val reasons = MutableStateFlow(mapOf(0 to VoiceGuardReason.VOLTE_OFF_BY_USER))

        assertThat(VoiceGuardWiringModule.holdsOf(reasons, "avoid_suspect_cell", 0).first())
            .isEqualTo(ShieldVoiceHold.VOLTE_OFF_BY_USER)
        assertThat(VoiceGuardWiringModule.holdsOf(reasons, "network_hint_policy", 0).first())
            .isEqualTo(ShieldVoiceHold.VOLTE_OFF_BY_USER)
    }

    @Test
    fun `the voice check of the controller asks the guard`() = runTest {
        val guard = VoiceGuard(
            volte = object : VolteSwitch {
                override suspend fun read(slot: Int): Boolean = false
                override suspend fun turnOn(slot: Int): VolteChange = VolteChange.CHANGED
                override suspend fun restore(slot: Int): Boolean = true
            },
            onReady = {},
            heldOff = VolteHeldOff { true },
        )
        val check = VoiceGuardWiringModule.voiceCheck(guard)
        // No IMS report: the guard reads VoLTE. It is off and the user holds it off, so the 2G
        // change is refused for voice, as with an IMS report that says not registered.
        assertThat(check.check(0)).isEqualTo(PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, "volte_off_by_user"))

        guard.onImsEvent(0, isRegistered = false)

        assertThat(check.check(0)).isEqualTo(PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, "volte_off_by_user"))
    }

    @Test
    fun `the sheet of another feature shows no reason`() = runTest {
        val reasons = MutableStateFlow(mapOf(0 to VoiceGuardReason.WAITING_FOR_IMS))

        assertThat(VoiceGuardWiringModule.holdsOf(reasons, "block_3g", 0).first()).isNull()
    }

    @Test
    fun `allowed 2G puts VoLTE back but never while the guard waits for IMS`() = runTest {
        val restored = mutableListOf<Int>()
        val guard = VoiceGuard(
            volte = object : VolteSwitch {
                override suspend fun read(slot: Int): Boolean = false
                override suspend fun turnOn(slot: Int): VolteChange = VolteChange.CHANGED
                override suspend fun restore(slot: Int): Boolean {
                    restored += slot
                    return true
                }
            },
            onReady = {},
        )
        val check = VoiceGuardWiringModule.voiceCheck(guard)

        check.twoGAllowed(0)
        assertThat(restored).containsExactly(0)

        // IMS is not registered, so the guard turns VoLTE on and waits.
        guard.onImsEvent(1, false)
        guard.check(1)
        assertThat(guard.isPending(1)).isTrue()
        check.twoGAllowed(1)
        assertThat(restored).containsExactly(0)
    }
}
