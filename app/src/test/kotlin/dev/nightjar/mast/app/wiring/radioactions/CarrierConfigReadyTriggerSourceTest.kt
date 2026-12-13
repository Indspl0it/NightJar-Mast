package dev.nightjar.mast.app.wiring.radioactions

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.reconcile.schedule.ReconcileTrigger
import dev.nightjar.mast.policy.reconcile.schedule.TriggerCause
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Test

class CarrierConfigReadyTriggerSourceTest {
    @Test
    fun eachCarrierConfigChangeOfASlotAsksForAPhoneReadyPassOfThatSim() = runTest {
        val source = CarrierConfigReadyTriggerSource(flowOf(1, 0, 1)) { 2 }

        assertThat(source.triggers().toList()).containsExactly(
            ReconcileTrigger(TriggerCause.PHONE_READY, SimSlot(1)),
            ReconcileTrigger(TriggerCause.PHONE_READY, SimSlot(0)),
            ReconcileTrigger(TriggerCause.PHONE_READY, SimSlot(1)),
        ).inOrder()
    }

    @Test
    fun aSlotThatThePhoneDoesNotHaveGivesNoPass() = runTest {
        // A change that names no slot comes as every slot that the root helper can address.
        val source = CarrierConfigReadyTriggerSource(flowOf(0, 1, 2, 3, 7, -1, 8)) { 2 }

        assertThat(source.triggers().toList().map { it.sim }).containsExactly(SimSlot(0), SimSlot(1)).inOrder()
    }

    @Test
    fun aSlotCountThatCannotBeReadNeverDropsThePassOfARealSlot() = runTest {
        val source = CarrierConfigReadyTriggerSource(flowOf(0, 7, 8)) { error("no telephony") }

        assertThat(source.triggers().toList().map { it.sim }).containsExactly(SimSlot(0), SimSlot(7)).inOrder()
    }
}
