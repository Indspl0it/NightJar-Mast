package dev.nightjar.mast.enforcement.mechanisms.nettype

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.action.DesiredState
import dev.nightjar.mast.core.api.action.Plan
import dev.nightjar.mast.core.api.action.PlanOutcome
import dev.nightjar.mast.core.api.action.PreflightResult
import dev.nightjar.mast.core.api.action.RevertResult
import dev.nightjar.mast.core.api.action.Target
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.dal.api.plugin.RefuseReason
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.mechanisms.PhoneReadiness
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootBinderReasons
import dev.nightjar.mast.enforcement.runtime.EnforcementRequest
import dev.nightjar.mast.enforcement.runtime.EnforcementRuntime
import dev.nightjar.mast.enforcement.runtime.RefusalCause
import dev.nightjar.mast.enforcement.runtime.TransactionOutcome
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertThrows
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class NetworkTypeControllerTest {
    private val net = NetRig()
    private val block2g = net.action("block_2g", NetworkTypeBits.TWO_G)
    private val block3g = net.action("block_3g", NetworkTypeBits.THREE_G)

    // ---------------------------------------------------------------------------------------------
    // Composite mask

    @Test
    fun `one feature writes baseline AND NOT its bits and the journal holds its blocked bits`() = runTest {
        val outcome = net.rig.runtime.execute(block2g.block(NetworkTypeBits.TWO_G))

        assertThat(outcome).isInstanceOf(TransactionOutcome.Committed::class.java)
        assertThat(net.port.writes).containsExactly(0 to Masks.NO_2G)
        assertThat(net.mask()).isEqualTo(Masks.NO_2G)
        val record = net.recordOf(block2g)
        assertThat(record.state).isEqualTo(JournalState.COMMITTED)
        assertThat(record.mechanism).isEqualTo("user_reason_mask")
        assertThat(record.prevValue).isEqualTo(Masks.OFF)
        assertThat(record.newValue).isEqualTo(NetworkTypeBits.toHex(NetworkTypeBits.TWO_G))
        assertThat(record.trigger).isEqualTo("level:guard")
        assertThat(record.risky).isTrue()
    }

    @Test
    fun `two features give one composite mask with both bit sets cleared`() = runTest {
        net.rig.runtime.execute(block2g.block(NetworkTypeBits.TWO_G))
        val outcome = net.rig.runtime.execute(block3g.block(NetworkTypeBits.THREE_G))

        assertThat(outcome).isInstanceOf(TransactionOutcome.Committed::class.java)
        assertThat(net.mask()).isEqualTo(Masks.NO_2G_NO_3G)
        // Each change writes the whole composite mask once.
        assertThat(net.port.writes).containsExactly(0 to Masks.NO_2G, 0 to Masks.NO_2G_NO_3G).inOrder()
        assertThat(net.store.state.slot(0).contributions)
            .containsExactly("block_2g", NetworkTypeBits.TWO_G, "block_3g", NetworkTypeBits.THREE_G)
    }

    @Test
    fun `removing one contribution recomputes from the baseline and keeps the other bits blocked`() = runTest {
        net.rig.runtime.execute(block2g.block(NetworkTypeBits.TWO_G))
        net.rig.runtime.execute(block3g.block(NetworkTypeBits.THREE_G))

        val result = block3g.revert(net.recordOf(block3g))

        assertThat(result).isInstanceOf(RevertResult.Reverted::class.java)
        assertThat(net.mask()).isEqualTo(Masks.NO_2G)
        assertThat(net.store.state.slot(0).contributions).containsExactly("block_2g", NetworkTypeBits.TWO_G)
        assertThat(block2g.observe(block2g.target()).value).isEqualTo(NetworkTypeBits.toHex(NetworkTypeBits.TWO_G))
        assertThat(block3g.observe(block3g.target()).value).isEqualTo(Masks.OFF)
    }

    @Test
    fun `turning a feature off through the runtime also recomputes from the baseline`() = runTest {
        net.rig.runtime.execute(block2g.block(NetworkTypeBits.TWO_G))
        net.rig.runtime.execute(block3g.block(NetworkTypeBits.THREE_G))

        val outcome = net.rig.runtime.execute(block2g.block(0L, trigger = "user"))

        assertThat(outcome).isInstanceOf(TransactionOutcome.Committed::class.java)
        assertThat(net.mask()).isEqualTo(Masks.NO_3G)
    }

    @Test
    fun `the baseline is the observed mask, and it is dropped when the last contribution is gone`() = runTest {
        val custom = Masks.BASELINE and NetworkTypeBits.NR.inv()
        net.port.masks[1] = custom

        net.rig.runtime.execute(block2g.block(NetworkTypeBits.TWO_G, slot = 1))
        assertThat(net.store.state.slot(1).baseline).isEqualTo(custom)
        assertThat(net.mask(1)).isEqualTo(custom and NetworkTypeBits.TWO_G.inv())
        // The other slot is not touched.
        assertThat(net.mask(0)).isEqualTo(Masks.BASELINE)

        block2g.revert(net.recordOf(block2g))

        assertThat(net.mask(1)).isEqualTo(custom)
        assertThat(net.store.state.slots).doesNotContainKey(1)
    }

    @Test
    fun `a mask that the user changed after our write is kept when another feature adds its bits`() = runTest {
        val custom = Masks.BASELINE and NetworkTypeBits.NR.inv()
        net.port.masks[0] = custom
        net.rig.runtime.execute(block2g.block(NetworkTypeBits.TWO_G))
        // The user allows NR again while our 2G block stays.
        net.port.masks[0] = net.mask(0) or NetworkTypeBits.NR

        net.rig.runtime.execute(block3g.block(NetworkTypeBits.THREE_G))

        val expected = (custom or NetworkTypeBits.NR) and (NetworkTypeBits.TWO_G or NetworkTypeBits.THREE_G).inv()
        assertThat(net.mask(0)).isEqualTo(expected)
    }

    @Test
    fun `the last contribution ends on the new mask of the user, not on the old baseline`() = runTest {
        val custom = Masks.BASELINE and NetworkTypeBits.NR.inv()
        net.port.masks[0] = custom
        net.rig.runtime.execute(block2g.block(NetworkTypeBits.TWO_G))
        net.port.masks[0] = net.mask(0) or NetworkTypeBits.NR

        val result = block2g.revert(net.recordOf(block2g))

        assertThat(result).isInstanceOf(RevertResult.Reverted::class.java)
        assertThat(net.mask(0)).isEqualTo(custom or NetworkTypeBits.NR)
    }

    @Test
    fun `a bit that the user blocked is not given back when our block ends`() = runTest {
        net.rig.runtime.execute(block2g.block(NetworkTypeBits.TWO_G))
        // The user turns 3G off while our 2G block stays.
        net.port.masks[0] = net.mask(0) and NetworkTypeBits.THREE_G.inv()

        block2g.revert(net.recordOf(block2g))

        assertThat(net.mask(0)).isEqualTo(Masks.BASELINE and NetworkTypeBits.THREE_G.inv())
    }

    @Test
    fun `a desired value already in effect makes no change`() = runTest {
        net.rig.runtime.execute(block2g.block(NetworkTypeBits.TWO_G))
        net.port.writes.clear()

        val outcome = net.rig.runtime.execute(block2g.block(NetworkTypeBits.TWO_G))

        assertThat(outcome).isEqualTo(TransactionOutcome.NoChange)
        assertThat(net.port.writes).isEmpty()
    }

    @Test
    fun `features with overlapping bits keep the shared bit blocked until both are gone`() = runTest {
        val hints = net.action("network_hint_policy", NetworkTypeBits.GSM or NetworkTypeBits.UMTS)
        net.rig.runtime.execute(block2g.block(NetworkTypeBits.TWO_G))
        net.rig.runtime.execute(hints.block(NetworkTypeBits.GSM or NetworkTypeBits.UMTS))

        block2g.revert(net.recordOf(block2g))

        val expected = Masks.BASELINE and (NetworkTypeBits.GSM or NetworkTypeBits.UMTS).inv()
        assertThat(net.mask()).isEqualTo(expected)
        assertThat(block2g.observe(block2g.target()).value).isEqualTo(Masks.OFF)
    }

    // ---------------------------------------------------------------------------------------------
    // Read-back and drift

    @Test
    fun `a read-back that still allows a blocked bit is reported and nothing is written back`() = runTest {
        net.rig.runtime.execute(block2g.block(NetworkTypeBits.TWO_G))
        net.port.stickyBits = NetworkTypeBits.UMTS

        val outcome = net.rig.runtime.execute(block3g.block(NetworkTypeBits.THREE_G))

        assertThat(outcome).isInstanceOf(TransactionOutcome.Failed::class.java)
        assertThat((outcome as TransactionOutcome.Failed).reason).startsWith(EnforcementRuntime.READBACK_MISMATCH)
        assertThat(block2g.observe(block2g.target()).value).isEqualTo(NetworkTypeBits.toHex(NetworkTypeBits.TWO_G))
        // The failed change is not repaired. Its stored entry stays, so switching the feature off
        // still puts the bits back.
        assertThat(net.store.state.slot(0).contributions).containsKey("block_3g")
    }

    @Test
    fun `a reboot that allows the bits again shows as a new value and the block applies again`() = runTest {
        net.rig.runtime.execute(block2g.block(NetworkTypeBits.TWO_G))
        net.port.masks[0] = Masks.BASELINE

        // The value before the change: the phone blocks none of the bits again.
        assertThat(block2g.observe(block2g.target()).value).isEqualTo(Masks.OFF)
        val outcome = net.rig.runtime.execute(block2g.block(NetworkTypeBits.TWO_G, trigger = "drift"))

        assertThat(outcome).isInstanceOf(TransactionOutcome.Committed::class.java)
        assertThat(net.mask()).isEqualTo(Masks.NO_2G)
    }

    @Test
    fun `a stale stored entry never blocks a bit again through another feature`() = runTest {
        net.rig.runtime.execute(block2g.block(NetworkTypeBits.TWO_G))
        // A reboot allowed 2G again. block_2g still has its stored entry.
        net.port.masks[0] = Masks.BASELINE

        net.rig.runtime.execute(block3g.block(NetworkTypeBits.THREE_G))

        assertThat(net.mask()).isEqualTo(Masks.NO_3G)
    }

    @Test
    fun `a mask without LTE and NR is never written`() = runTest {
        val wide = net.action("wide_block", NetworkTypeBits.ALL_KNOWN)
        val outcome = net.rig.runtime.execute(wide.block(NetworkTypeBits.LTE or NetworkTypeBits.NR))

        assertThat(outcome).isInstanceOf(TransactionOutcome.Aborted::class.java)
        assertThat((outcome as TransactionOutcome.Aborted).reason).contains("never_touch")
        assertThat(net.port.writes).isEmpty()
    }

    @Test
    fun `the GSM-only mask is never produced`() {
        assertThat(NetworkTypeController.unsafeReason(NetworkTypeController.GSM_ONLY, Masks.BASELINE)).isNotNull()
        assertThat(NetworkTypeController.unsafeReason(0L, Masks.BASELINE)).isNotNull()
        assertThat(NetworkTypeController.unsafeReason(Masks.NO_2G_NO_3G, Masks.BASELINE)).isNull()
        assertThat(NetworkTypeBits.toBinary(NetworkTypeController.GSM_ONLY)).isEqualTo("1000000000000011")
    }

    @Test
    fun `a value with bits outside the feature is refused at plan time`() = runTest {
        val desired = DesiredState(block2g.target(), NetworkTypeBits.toHex(NetworkTypeBits.UMTS), "test")
        val actual = block2g.observe(block2g.target())

        assertThrows(IllegalArgumentException::class.java) { block2g.mechanism.plan(desired, actual) }
        val outcome = net.rig.runtime.execute(EnforcementRequest(block2g, desired, "policy"))
        assertThat(outcome).isInstanceOf(TransactionOutcome.NotStarted::class.java)
        assertThat(net.port.writes).isEmpty()
    }

    // ---------------------------------------------------------------------------------------------
    // Unknown and failures

    @Test
    fun `a mask that cannot be read with no stored baseline is unknown and nothing is written`() = runTest {
        net.port.readFails = true

        assertThat(block2g.observe(block2g.target()).known).isFalse()
        val outcome = net.rig.runtime.execute(block2g.block(NetworkTypeBits.TWO_G))

        // There is no mask to build the new mask from, so the change fails and is reported once.
        assertThat(outcome).isNotInstanceOf(TransactionOutcome.Committed::class.java)
        assertThat(net.port.writes).isEmpty()
    }

    @Test
    fun `a phone that is not ready refuses the change before any journal entry also with a stored baseline`() = runTest {
        net.rig.runtime.execute(block2g.block(NetworkTypeBits.TWO_G))
        net.port.writes.clear()
        val records = net.rig.journal.persisted.size
        for (reason in listOf(RootBinderReasons.SERVICE_NOT_READY, PhoneReadiness.NOT_LOADED)) {
            net.port.unavailableReason = reason

            assertThat(block3g.preflight(planFor(block3g, NetworkTypeBits.THREE_G))).isEqualTo(PhoneReadiness.refusal())
            val outcome = net.rig.runtime.execute(block3g.block(NetworkTypeBits.THREE_G))

            // The old code built the mask from the stored baseline, or failed with "cannot be read".
            // A refusal before the begin record is an abort with no journal row, and its cause is
            // "not ready": the next pass (the phone-ready event) tries again, never "capability missing".
            assertThat(outcome).isInstanceOf(TransactionOutcome.Aborted::class.java)
            assertThat((outcome as TransactionOutcome.Aborted).cause).isEqualTo(RefusalCause.NOT_READY)
            assertThat(net.port.writes).isEmpty()
            assertThat(net.rig.journal.persisted).hasSize(records)
        }
        // The phone is ready again: the same change runs.
        net.port.unavailableReason = null
        assertThat(net.rig.runtime.execute(block3g.block(NetworkTypeBits.THREE_G))).isInstanceOf(TransactionOutcome.Committed::class.java)
    }

    @Test
    fun `an apply or revert while the phone is not ready is refused and writes nothing`() = runTest {
        val plan = planFor(block2g, NetworkTypeBits.TWO_G)
        net.port.unavailableReason = RootBinderReasons.SERVICE_NOT_READY
        assertThat(block2g.apply(plan, TxnId(1L))).isEqualTo(PhoneReadiness.applyRefusal())
        net.port.unavailableReason = null
        net.rig.runtime.execute(block2g.block(NetworkTypeBits.TWO_G))
        net.port.writes.clear()
        net.port.unavailableReason = RootBinderReasons.SERVICE_NOT_READY
        assertThat(block2g.revert(net.recordOf(block2g))).isEqualTo(PhoneReadiness.revertRefusal())
        assertThat(net.port.writes).isEmpty()
    }

    @Test
    fun `an invalid store is unknown but the change applies and says the old value was not saved`() = runTest {
        net.store.invalid = true

        assertThat(block2g.observe(block2g.target()).known).isFalse()
        val outcome = net.rig.runtime.execute(block2g.block(NetworkTypeBits.TWO_G))

        assertThat(outcome).isInstanceOf(TransactionOutcome.Committed::class.java)
        assertThat((outcome as TransactionOutcome.Committed).oldValueNotSaved).isTrue()
        assertThat(net.port.writes).isNotEmpty()
    }

    @Test
    fun `the device-wide target is not a SIM slot`() = runTest {
        val target = Target("block_2g", SimSlot.DEVICE)

        assertThat(block2g.observe(target).known).isFalse()
        assertThat(net.port.writes).isEmpty()
    }

    @Test
    fun `a contribution without a baseline takes the mask of the phone as its baseline`() = runTest {
        // A store whose baseline is gone while a contribution of another feature stays. The file
        // reader never gives this state; a fault in another store could.
        net.store.state = NetworkTypeState(mapOf(0 to SlotState(null, mapOf("block_2g" to NetworkTypeBits.TWO_G))))

        val result = block3g.preflight(planFor(block3g, NetworkTypeBits.THREE_G))

        assertThat(result).isEqualTo(PreflightResult.Ready)
        // The feature that has the contribution cannot read its value at all.
        assertThat(block2g.observe(block2g.target()).known).isFalse()
        assertThat(net.port.writes).isEmpty()
    }

    @Test
    fun `a mask that cannot be read is replaced by the stored baseline for a change`() = runTest {
        net.rig.runtime.execute(block2g.block(NetworkTypeBits.TWO_G))
        net.port.writes.clear()
        net.port.readFails = true

        val result = block3g.preflight(planFor(block3g, NetworkTypeBits.THREE_G))

        assertThat(result).isEqualTo(PreflightResult.Ready)
    }

    @Test
    fun `a refused write restores the stored state and fails`() = runTest {
        net.port.writeMode = WriteMode.REFUSE

        val outcome = net.rig.runtime.execute(block2g.block(NetworkTypeBits.TWO_G))

        assertThat(outcome).isInstanceOf(TransactionOutcome.Aborted::class.java)
        assertThat(net.mask()).isEqualTo(Masks.BASELINE)
        assertThat(net.store.state.slots).isEmpty()
    }

    @Test
    fun `a lost answer after the phone changed commits from the read-back`() = runTest {
        net.port.writeMode = WriteMode.UNCERTAIN_APPLIED

        val outcome = net.rig.runtime.execute(block2g.block(NetworkTypeBits.TWO_G))

        assertThat(outcome).isInstanceOf(TransactionOutcome.Committed::class.java)
        assertThat(net.mask()).isEqualTo(Masks.NO_2G)
    }

    @Test
    fun `a lost answer when the phone did not change aborts`() = runTest {
        net.port.writeMode = WriteMode.UNCERTAIN_LOST

        val outcome = net.rig.runtime.execute(block2g.block(NetworkTypeBits.TWO_G))

        assertThat(outcome).isInstanceOf(TransactionOutcome.Aborted::class.java)
        assertThat(net.mask()).isEqualTo(Masks.BASELINE)
    }

    @Test
    fun `a port that throws during the write is uncertain and settled from the phone`() = runTest {
        net.port.writeMode = WriteMode.THROW

        val outcome = net.rig.runtime.execute(block2g.block(NetworkTypeBits.TWO_G))

        assertThat(outcome).isInstanceOf(TransactionOutcome.Aborted::class.java)
        assertThat(net.mask()).isEqualTo(Masks.BASELINE)
    }

    @Test
    fun `a state that cannot be stored stops the change before the phone call`() = runTest {
        net.store.failSaves = true

        val outcome = net.rig.runtime.execute(block2g.block(NetworkTypeBits.TWO_G))

        assertThat(outcome).isInstanceOf(TransactionOutcome.Aborted::class.java)
        assertThat(net.port.writes).isEmpty()
    }

    @Test
    fun `the stored state survives a restart of the controller`() = runTest {
        net.rig.runtime.execute(block2g.block(NetworkTypeBits.TWO_G))
        val restarted = net.newController()
        val again2g = net.action("block_2g", NetworkTypeBits.TWO_G, controller = restarted)

        val result = again2g.revert(net.recordOf(block2g))

        assertThat(result).isInstanceOf(RevertResult.Reverted::class.java)
        assertThat(net.mask()).isEqualTo(Masks.BASELINE)
    }

    @Test
    fun `a revert after another change of the same feature is refused and changes nothing`() = runTest {
        net.rig.runtime.execute(block2g.block(NetworkTypeBits.GSM))
        val first = net.recordOf(block2g)
        net.rig.runtime.execute(block2g.block(NetworkTypeBits.TWO_G))
        net.port.writes.clear()

        val result = block2g.revert(first)

        assertThat(result).isInstanceOf(RevertResult.Refused::class.java)
        assertThat((result as RevertResult.Refused).reason).isEqualTo(RefuseReason.PREV_MISMATCH)
        assertThat(net.port.writes).isEmpty()
    }

    @Test
    fun `two features on the same slot at the same time still give the full composite`() = runTest {
        val gate = CompletableDeferred<Unit>()
        net.port.onWrite = { _, _ -> if (!gate.isCompleted) gate.await() }

        val first = async { net.rig.runtime.execute(block2g.block(NetworkTypeBits.TWO_G)) }
        val second = async { net.rig.runtime.execute(block3g.block(NetworkTypeBits.THREE_G)) }
        // The first write waits at the gate while it holds the controller lock. No virtual time
        // passes, so no timeout fires.
        runCurrent()
        assertThat(net.port.writes).containsExactly(0 to Masks.NO_2G)
        gate.complete(Unit)

        assertThat(first.await()).isInstanceOf(TransactionOutcome.Committed::class.java)
        assertThat(second.await()).isInstanceOf(TransactionOutcome.Committed::class.java)
        assertThat(net.mask()).isEqualTo(Masks.NO_2G_NO_3G)
    }

    @Test
    fun `a hung mask write on one SIM does not hold back the other SIM`() = runTest {
        val gate = CompletableDeferred<Unit>()
        // Only the write on SIM 1 (slot 0) hangs.
        net.port.onWrite = { slot, _ -> if (slot == 0 && !gate.isCompleted) gate.await() }

        val first = async { net.rig.runtime.execute(block2g.block(NetworkTypeBits.TWO_G, slot = 0)) }
        runCurrent()
        assertThat(net.port.writes).containsExactly(0 to Masks.NO_2G)
        // With one lock for every SIM this waits for the first write: it would only end when the
        // first write times out, and then the first change is no longer running.
        val second = net.rig.runtime.execute(block3g.block(NetworkTypeBits.THREE_G, slot = 1))

        assertThat(second).isInstanceOf(TransactionOutcome.Committed::class.java)
        assertThat(first.isCompleted).isFalse()
        assertThat(testScheduler.currentTime).isEqualTo(0L)
        assertThat(net.mask(1)).isEqualTo(Masks.NO_3G)

        gate.complete(Unit)
        assertThat(first.await()).isInstanceOf(TransactionOutcome.Committed::class.java)
        // Each save merged its own slot into the newest stored state: both slots are kept.
        assertThat(net.store.state.slot(0).contributionOf("block_2g")).isEqualTo(NetworkTypeBits.TWO_G)
        assertThat(net.store.state.slot(1).contributionOf("block_3g")).isEqualTo(NetworkTypeBits.THREE_G)
        assertThat(net.mask(0)).isEqualTo(Masks.NO_2G)
    }

    // ---------------------------------------------------------------------------------------------
    // Voice check

    @Test
    fun `a mask that blocks more 2G asks the voice check and a refusal keeps 2G on`() = runTest {
        net.voice.answer = PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, "volte_off_by_user")

        val outcome = net.rig.runtime.execute(block2g.block(NetworkTypeBits.TWO_G))

        assertThat(outcome).isInstanceOf(TransactionOutcome.Aborted::class.java)
        assertThat((outcome as TransactionOutcome.Aborted).reason).contains("volte_off_by_user")
        assertThat(net.voice.asked).containsExactly(0)
        assertThat(net.port.writes).isEmpty()
        assertThat(net.mask()).isEqualTo(Masks.BASELINE)
    }

    @Test
    fun `a mask that blocks no more 2G does not ask the voice check`() = runTest {
        net.voice.answer = PreflightResult.Refused(RefuseReason.NOT_AVAILABLE, "ims_not_registered")
        net.port.masks[0] = Masks.NO_2G

        val outcome = net.rig.runtime.execute(block3g.block(NetworkTypeBits.THREE_G))

        assertThat(outcome).isInstanceOf(TransactionOutcome.Committed::class.java)
        assertThat(net.voice.asked).isEmpty()
        assertThat(net.mask()).isEqualTo(Masks.NO_2G_NO_3G)
    }

    @Test
    fun `a ready voice check lets the 2G block go on`() = runTest {
        val outcome = net.rig.runtime.execute(block2g.block(NetworkTypeBits.TWO_G, slot = 1))

        assertThat(outcome).isInstanceOf(TransactionOutcome.Committed::class.java)
        assertThat(net.voice.asked).containsExactly(1)
        assertThat(net.mask(1)).isEqualTo(Masks.NO_2G)
    }

    @Test
    fun `a revert that allows 2G again tells the voice check, and one that keeps 2G blocked does not`() = runTest {
        net.rig.runtime.execute(block2g.block(NetworkTypeBits.TWO_G))
        assertThat(net.voice.allowed).isEmpty()

        block2g.revert(net.recordOf(block2g))

        assertThat(net.mask()).isEqualTo(Masks.BASELINE)
        assertThat(net.voice.allowed).containsExactly(0)
    }

    @Test
    fun `a change that leaves 2G blocked does not tell the voice check`() = runTest {
        net.port.masks[0] = Masks.NO_2G

        net.rig.runtime.execute(block3g.block(NetworkTypeBits.THREE_G))

        assertThat(net.mask()).isEqualTo(Masks.NO_2G_NO_3G)
        assertThat(net.voice.allowed).isEmpty()
    }

    @Test
    fun `the 2G state of a slot comes from its mask`() = runTest {
        net.port.masks[1] = Masks.NO_2G

        assertThat(net.controller.twoGBlocked(0)).isFalse()
        assertThat(net.controller.twoGBlocked(1)).isTrue()
        assertThat(net.controller.twoGBlocked(NetworkTypeState.MAX_SLOT + 1)).isNull()
        net.port.readFails = true
        assertThat(net.controller.twoGBlocked(0)).isNull()
    }

    private suspend fun planFor(action: MaskAction, bits: Long): Plan {
        val actual = action.observe(action.target())
        val desired = DesiredState(action.target(), action.mechanism.desiredValue(bits), "test")
        return when (val outcome = action.mechanism.plan(desired, actual)) {
            is PlanOutcome.Change -> outcome.plan
            // A value that cannot be read gives a plan with an unknown previous value, as the runtime builds it.
            PlanOutcome.Unknown -> Plan(
                target = action.target(),
                previousValue = null,
                previousAbsent = false,
                newValue = desired.value,
                mechanism = NetworkTypeController.MECHANISM,
                risky = true,
                previousUnknown = true,
            )
            PlanOutcome.NoChange -> error("The test expects a change.")
        }
    }
}
