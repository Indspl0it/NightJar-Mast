package dev.nightjar.mast.app.wiring.policy5

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.policy.Level
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.policy.reconcile.schedule.ReconcileTrigger
import dev.nightjar.mast.policy.reconcile.schedule.TriggerCause
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.runTest
import okio.ByteString.Companion.toByteString
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class SimBindingCoordinatorTest {
    private val slot0 = SimSlot(0)
    private val slot1 = SimSlot(1)

    @Test
    fun `the old card's settings are never planned for the new card`() = runTest {
        val rig = SimBindingRig(this)
        rig.slots.value = listOf(present(0, 0x0A))
        rig.coordinator.onSlots(rig.slots.value)
        rig.setLevel(slot0, Level.LOCKDOWN)
        rig.lanes.run(slot0, setOf(TriggerCause.USER))
        assertThat(rig.passes).containsExactly(slot0 to Level.LOCKDOWN.key)
        rig.passes.clear()

        // Card B is in the slot, but the binder has not seen it yet: a pass (timer, a bus event that
        // came first) must not plan card A's settings.
        rig.slots.value = listOf(present(0, 0x0B))
        rig.lanes.run(slot0, setOf(TriggerCause.SIM_CHANGED))
        assertThat(rig.passes).isEmpty()

        // During the change, after the binder write, a pass is still held back.
        rig.duringRefresh = { rig.lanes.run(slot0, setOf(TriggerCause.DESIRED_STATE_CHANGED)) }
        rig.coordinator.onSlots(rig.slots.value)
        assertThat(rig.passes).isEmpty()

        // After the change, a pass sees only card B's policy: the default level, not Lockdown.
        rig.duringRefresh = {}
        rig.lanes.run(slot0, setOf(TriggerCause.SIM_CHANGED))
        assertThat(rig.passes).containsExactly(slot0 to Level.GUARD.key)
        assertThat(rig.passes.map { it.second }).doesNotContain(Level.LOCKDOWN.key)
    }

    @Test
    fun `a binding change asks for one SIM change pass after the write`() = runTest {
        val rig = SimBindingRig(this)
        rig.coordinator.triggers().test {
            rig.slots.value = listOf(present(0, 0x0A))
            rig.coordinator.onSlots(rig.slots.value)
            // First sight: the card is adopted and gets a pass.
            assertThat(awaitItem()).isEqualTo(ReconcileTrigger(TriggerCause.SIM_CHANGED, slot0))

            rig.slots.value = listOf(present(0, 0x0B))
            rig.coordinator.onSlots(rig.slots.value)
            // The binder's own request and the coordinator's request both name the slot.
            val asked = listOf(awaitItem(), awaitItem())
            assertThat(asked).containsExactly(
                ReconcileTrigger(TriggerCause.SIM_CHANGED, slot0),
                ReconcileTrigger(TriggerCause.SIM_CHANGED, slot0),
            )
            assertThat(rig.refreshes).isEqualTo(2)
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `slots loaded from the binding file at start get a pass`() = runTest {
        val first = SimBindingRig(this)
        first.slots.value = listOf(present(0, 0x0A))
        first.coordinator.onSlots(first.slots.value)

        val rig = SimBindingRig(this)
        rig.bindings.stored = first.bindings.stored
        rig.coordinator.triggers().test {
            rig.slots.value = listOf(present(0, 0x0A))
            rig.coordinator.onSlots(rig.slots.value)
            assertThat(awaitItem()).isEqualTo(ReconcileTrigger(TriggerCause.SIM_CHANGED, slot0))
            cancelAndIgnoreRemainingEvents()
        }
        assertThat(rig.coordinator.mayPlan(slot0)).isTrue()
    }

    @Test
    fun `an empty or unbound slot never plans and the device lane always may`() = runTest {
        val rig = SimBindingRig(this)
        assertThat(rig.coordinator.mayPlan(slot0)).isFalse()
        assertThat(rig.coordinator.mayPlan(SimSlot.DEVICE)).isTrue()

        rig.slots.value = listOf(present(0, 0x0A), empty(1))
        rig.coordinator.onSlots(rig.slots.value)
        assertThat(rig.coordinator.mayPlan(slot0)).isTrue()
        assertThat(rig.coordinator.mayPlan(slot1)).isFalse()

        rig.slots.value = listOf(empty(0), empty(1))
        rig.coordinator.onSlots(rig.slots.value)
        assertThat(rig.coordinator.mayPlan(slot0)).isFalse()
        rig.lanes.run(slot0, setOf(TriggerCause.USER))
        assertThat(rig.passes).isEmpty()
    }

    @Test
    fun `a card without a readable hash or a doubled slot report holds passes back`() = runTest {
        val rig = SimBindingRig(this)
        rig.slots.value = listOf(present(0, 0x0A))
        rig.coordinator.onSlots(rig.slots.value)

        rig.slots.value = listOf(present(0, 0x0A).copy(iccidHash = null))
        assertThat(rig.coordinator.mayPlan(slot0)).isFalse()

        rig.slots.value = listOf(present(0, 0x0A), present(0, 0x0A))
        assertThat(rig.coordinator.mayPlan(slot0)).isFalse()

        rig.slots.value = listOf(present(0, 0x0A))
        assertThat(rig.coordinator.mayPlan(slot0)).isTrue()
    }

    @Test
    fun `a present card without a readable hash plans when no card is bound`() = runTest {
        val rig = SimBindingRig(this)
        rig.slots.value = listOf(present(0, 0x0A).copy(iccidHash = null), empty(1))
        rig.coordinator.onSlots(rig.slots.value)
        assertThat(rig.coordinator.mayPlan(slot0)).isTrue()
        assertThat(rig.coordinator.mayPlan(slot1)).isFalse()
        assertThat(rig.coordinator.presentSlots()).containsExactly(slot0)
    }

    @Test
    fun `a slot whose new policy was not written stays blocked until a later write`() = runTest {
        val rig = SimBindingRig(this)
        rig.slots.value = listOf(present(0, 0x0A))
        rig.coordinator.onSlots(rig.slots.value)

        rig.store.onReplace = { throw IOException("disk full") }
        rig.slots.value = listOf(present(0, 0x0B))
        rig.coordinator.onSlots(rig.slots.value)
        assertThat(rig.coordinator.blockedSlots()).containsExactly(slot0)
        assertThat(rig.coordinator.mayPlan(slot0)).isFalse()

        // Card A comes back and its policy is written: the block ends.
        rig.store.onReplace = {}
        rig.slots.value = listOf(present(0, 0x0A))
        rig.coordinator.onSlots(rig.slots.value)
        assertThat(rig.coordinator.blockedSlots()).isEmpty()
        assertThat(rig.coordinator.mayPlan(slot0)).isTrue()
    }

    @Test
    fun `a merge failure is logged and the change still ends`() = runTest {
        val rig = SimBindingRig(this)
        rig.duringRefresh = { throw IllegalStateException("no presets") }
        rig.slots.value = listOf(present(0, 0x0A))
        rig.coordinator.onSlots(rig.slots.value)
        assertThat(rig.coordinator.mayPlan(slot0)).isTrue()
    }

    /**
     * Two threads: one runs a binding change whose merge blocks; the other takes the binding lock,
     * as a level tap or a Lockdown change does. The old code held the lock through the merge, so
     * the second thread waited until the merge ended and the latch timed out.
     */
    @Test
    fun `the binding lock is free while the merge of a binding change runs`() = runTest {
        val rig = SimBindingRig(this)
        val inMerge = CountDownLatch(1)
        val releaseMerge = CountDownLatch(1)
        rig.duringRefresh = {
            inMerge.countDown()
            releaseMerge.await(LATCH_SECONDS, TimeUnit.SECONDS)
        }
        rig.slots.value = listOf(present(0, 0x0A))
        val changeDone = CountDownLatch(1)
        thread {
            runBlocking { rig.coordinator.onSlots(rig.slots.value) }
            changeDone.countDown()
        }
        assertThat(inMerge.await(LATCH_SECONDS, TimeUnit.SECONDS)).isTrue()
        // During the merge the slot is still marked: no pass plans for it.
        assertThat(rig.coordinator.mayPlan(slot0)).isFalse()

        val tapDone = CountDownLatch(1)
        thread {
            runBlocking { rig.coordinator.bindingLock.withLock { } }
            tapDone.countDown()
        }
        val tapReturned = tapDone.await(TAP_SECONDS, TimeUnit.SECONDS)
        releaseMerge.countDown()
        assertThat(changeDone.await(LATCH_SECONDS, TimeUnit.SECONDS)).isTrue()
        assertThat(tapReturned).isTrue()
        assertThat(rig.coordinator.mayPlan(slot0)).isTrue()
    }

    /**
     * One slot asks for a pass, then the other slot changes its card many times before the
     * scheduler reads the triggers. The old lossy queue kept only the newest 16 requests and lost
     * the first slot's request.
     */
    @Test
    fun `a burst of changes of one slot never loses the pass request of another slot`() = runTest {
        val rig = SimBindingRig(this)
        rig.slots.value = listOf(present(1, 0x01))
        rig.coordinator.onSlots(rig.slots.value)
        repeat(BURST) { round ->
            rig.slots.value = listOf(present(0, if (round % 2 == 0) 0x0A else 0x0B), present(1, 0x01))
            rig.coordinator.onSlots(rig.slots.value)
        }
        rig.coordinator.triggers().test {
            // The old code never emits slot 1, so awaitItem times out and the test fails.
            val asked = mutableListOf<ReconcileTrigger>()
            while (asked.none { it.sim == slot1 }) asked += awaitItem()
            assertThat(asked).contains(ReconcileTrigger(TriggerCause.SIM_CHANGED, slot1))
            cancelAndIgnoreRemainingEvents()
        }
    }

    @Test
    fun `moving slots mark every slot whose card can differ`() {
        val bound = mapOf(slot0 to cardHex(0x0A), slot1 to cardHex(0x0B))
        assertThat(SimBindingCoordinator.movingSlots(bound, listOf(present(0, 0x0A), present(1, 0x0B)))).isEmpty()
        assertThat(SimBindingCoordinator.movingSlots(bound, listOf(present(0, 0x0C), present(1, 0x0B))))
            .containsExactly(slot0)
        // A slot that the list no longer reports, and an empty slot, both count.
        assertThat(SimBindingCoordinator.movingSlots(bound, listOf(empty(0)))).containsExactly(slot0, slot1)
        // A new card in an unbound slot counts; an empty unbound slot does not.
        assertThat(SimBindingCoordinator.movingSlots(emptyMap(), listOf(present(2, 0x0D), empty(3))))
            .containsExactly(SimSlot(2))
    }

    @Test
    fun `a hash of another size is not readable`() {
        assertThat(SimBindingCoordinator.hexOf(null)).isNull()
        assertThat(SimBindingCoordinator.hexOf(cardHash(0x0A))).isEqualTo(cardHex(0x0A))
        val short = cardHash(0x0A).copy(value_ = byteArrayOf(1, 2, 3).toByteString())
        assertThat(SimBindingCoordinator.hexOf(short)).isNull()
    }

    private companion object {
        const val LATCH_SECONDS = 10L
        const val TAP_SECONDS = 5L

        /** More than the 16 requests that the old queue kept. */
        const val BURST = 20
    }
}
