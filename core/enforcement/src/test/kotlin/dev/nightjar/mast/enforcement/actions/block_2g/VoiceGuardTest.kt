package dev.nightjar.mast.enforcement.actions.block_2g

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.action.PreflightResult
import kotlinx.coroutines.test.runTest
import org.junit.Test

class VoiceGuardTest {
    private val toggles = FakeVolteSwitch(mapOf(0 to false, 1 to false))
    private var ready = 0
    private var userKeepsVolteOff = false
    private val guard = VoiceGuard(toggles, { ready++ }) { userKeepsVolteOff }

    @Test
    fun `registered voice lets the change go on and writes nothing`() = runTest {
        guard.onImsEvent(0, true)

        assertThat(guard.check(0)).isEqualTo(PreflightResult.Ready)
        assertThat(toggles.writes).isEmpty()
        assertThat(guard.reasons.value).isEmpty()
    }

    @Test
    fun `VoLTE off and voice not registered turns VoLTE on and waits for the event`() = runTest {
        guard.onImsEvent(0, false)

        assertThat(guard.check(0)).isInstanceOf(PreflightResult.Refused::class.java)

        assertThat(toggles.writes).containsExactly(0 to true)
        assertThat(guard.reasons.value).containsExactly(0, VoiceGuardReason.WAITING_FOR_IMS)
        assertThat(guard.isPending(0)).isTrue()
        assertThat(toggles.open).containsExactly(0, false)
    }

    @Test
    fun `the registration event ends the wait and runs the change again`() = runTest {
        guard.onImsEvent(0, false)
        guard.check(0)

        guard.onImsEvent(0, true)

        assertThat(ready).isEqualTo(1)
        assertThat(guard.isPending(0)).isFalse()
        assertThat(guard.reasons.value).isEmpty()
        assertThat(guard.check(0)).isEqualTo(PreflightResult.Ready)
        // VoLTE stays on, and the old value stays in the journal for the revert.
        assertThat(toggles.volte[0]).isTrue()
        assertThat(toggles.open).containsExactly(0, false)
    }

    @Test
    fun `a report of no registration after VoLTE was turned on puts VoLTE back and keeps 2G on`() = runTest {
        guard.onImsEvent(0, false)
        guard.check(0)

        guard.onImsEvent(0, false)

        assertThat(toggles.volte[0]).isFalse()
        assertThat(toggles.writes).containsExactly(0 to true, 0 to false).inOrder()
        assertThat(guard.reasons.value).containsExactly(0, VoiceGuardReason.IMS_NOT_REGISTERED)
        assertThat(guard.isPending(0)).isFalse()
        assertThat(toggles.open).isEmpty()
        assertThat(ready).isEqualTo(0)
    }

    @Test
    fun `VoLTE already on with no registration changes nothing and says why`() = runTest {
        toggles.volte[0] = true
        guard.onImsEvent(0, false)

        assertThat(guard.check(0)).isInstanceOf(PreflightResult.Refused::class.java)

        assertThat(toggles.writes).isEmpty()
        assertThat(guard.reasons.value).containsExactly(0, VoiceGuardReason.IMS_NOT_REGISTERED)
        assertThat(toggles.open).isEmpty()
    }

    @Test
    fun `a SIM with no registration report and VoLTE on lets the 2G change go on and writes nothing`() = runTest {
        toggles.volte[0] = true

        assertThat(guard.check(0)).isEqualTo(PreflightResult.Ready)

        assertThat(toggles.writes).isEmpty()
        assertThat(guard.reasons.value).isEmpty()
    }

    @Test
    fun `a SIM with no registration report and VoLTE off turns VoLTE on and waits for the event`() = runTest {
        assertThat(guard.check(0)).isInstanceOf(PreflightResult.Refused::class.java)

        assertThat(toggles.writes).containsExactly(0 to true)
        assertThat(guard.reasons.value).containsExactly(0, VoiceGuardReason.WAITING_FOR_IMS)
        assertThat(toggles.open).containsExactly(0, false)
    }

    @Test
    fun `a SIM with no registration report and a VoLTE switch that cannot be read lets the change go on`() = runTest {
        assertThat(guard.check(2)).isEqualTo(PreflightResult.Ready)

        assertThat(toggles.writes).isEmpty()
    }

    @Test
    fun `a SIM with no registration report and the user VoLTE off setting is not fought`() = runTest {
        userKeepsVolteOff = true

        assertThat(guard.check(0)).isInstanceOf(PreflightResult.Refused::class.java)

        assertThat(toggles.writes).isEmpty()
        assertThat(guard.reasons.value).containsExactly(0, VoiceGuardReason.VOLTE_OFF_BY_USER)
    }

    @Test
    fun `a VoLTE value that cannot be read refuses and changes nothing`() = runTest {
        toggles.volte.remove(0)
        guard.onImsEvent(0, false)

        assertThat(guard.check(0)).isInstanceOf(PreflightResult.Refused::class.java)

        assertThat(toggles.writes).isEmpty()
        assertThat(guard.reasons.value).containsExactly(0, VoiceGuardReason.VOLTE_NOT_READABLE)
    }

    @Test
    fun `an old value that cannot be kept stops before the phone changes`() = runTest {
        toggles.cannotKeepOldValue = true
        guard.onImsEvent(0, false)

        assertThat(guard.check(0)).isInstanceOf(PreflightResult.Refused::class.java)

        assertThat(toggles.writes).isEmpty()
        assertThat(guard.reasons.value).containsExactly(0, VoiceGuardReason.VOLTE_NOT_READABLE)
    }

    @Test
    fun `a switch that the phone refuses leaves no open change`() = runTest {
        toggles.refuseWrite = true
        guard.onImsEvent(0, false)

        assertThat(guard.check(0)).isInstanceOf(PreflightResult.Refused::class.java)

        assertThat(toggles.open).isEmpty()
        assertThat(guard.reasons.value).containsExactly(0, VoiceGuardReason.VOLTE_NOT_WRITTEN)
    }

    @Test
    fun `a second check while waiting does not write again and keeps the first old value`() = runTest {
        guard.onImsEvent(0, false)
        guard.check(0)
        guard.check(0)

        assertThat(toggles.writes).containsExactly(0 to true)
        guard.restore(0)
        assertThat(toggles.volte[0]).isFalse()
    }

    @Test
    fun `each SIM has its own state`() = runTest {
        guard.onImsEvent(0, false)
        guard.onImsEvent(1, true)

        assertThat(guard.check(1)).isEqualTo(PreflightResult.Ready)
        assertThat(guard.check(0)).isInstanceOf(PreflightResult.Refused::class.java)

        assertThat(toggles.writes).containsExactly(0 to true)
        assertThat(toggles.volte[1]).isFalse()
        assertThat(guard.reasons.value.keys).containsExactly(0)
    }

    @Test
    fun `restore puts VoLTE back to the old value and a second restore writes nothing`() = runTest {
        guard.onImsEvent(0, false)
        guard.check(0)
        guard.onImsEvent(0, true)

        guard.restore(0)
        guard.restore(0)

        assertThat(toggles.volte[0]).isFalse()
        assertThat(toggles.writes).containsExactly(0 to true, 0 to false).inOrder()
        assertThat(toggles.open).isEmpty()
    }

    @Test
    fun `a restore that the phone refuses keeps the old value for the next restore`() = runTest {
        guard.onImsEvent(0, false)
        guard.check(0)
        toggles.refuseWrite = true

        guard.restore(0)
        assertThat(toggles.volte[0]).isTrue()
        assertThat(toggles.open).isNotEmpty()

        toggles.refuseWrite = false
        guard.restore(0)
        assertThat(toggles.volte[0]).isFalse()
    }

    @Test
    fun `a restore of a SIM that the guard never changed writes nothing`() = runTest {
        guard.restore(1)

        assertThat(toggles.writes).isEmpty()
    }

    @Test
    fun `a registration report ends an open no registration reason and runs the change again`() = runTest {
        toggles.volte[0] = true
        guard.onImsEvent(0, false)
        guard.check(0)

        guard.onImsEvent(0, true)

        assertThat(guard.reasons.value).isEmpty()
        assertThat(ready).isEqualTo(1)
    }

    @Test
    fun `the own VoLTE off setting of the user is never fought`() = runTest {
        userKeepsVolteOff = true
        guard.onImsEvent(0, false)

        assertThat(guard.check(0)).isInstanceOf(PreflightResult.Refused::class.java)

        assertThat(toggles.writes).isEmpty()
        assertThat(guard.reasons.value).containsExactly(0, VoiceGuardReason.VOLTE_OFF_BY_USER)
    }

    @Test
    fun `registered voice goes on even when the user keeps VoLTE off`() = runTest {
        userKeepsVolteOff = true
        guard.onImsEvent(0, true)

        assertThat(guard.check(0)).isEqualTo(PreflightResult.Ready)
    }
}
