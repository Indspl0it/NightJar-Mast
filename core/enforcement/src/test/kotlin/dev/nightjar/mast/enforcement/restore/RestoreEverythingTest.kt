package dev.nightjar.mast.enforcement.restore

import app.cash.turbine.test
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.action.ActionPlugin
import dev.nightjar.mast.core.api.action.ActualState
import dev.nightjar.mast.core.api.action.ChangeKind
import dev.nightjar.mast.core.api.action.DesiredState
import dev.nightjar.mast.core.api.action.PlanOutcome
import dev.nightjar.mast.core.api.fakes.service.FakeCallContext
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.core.api.service.control.CallActivity
import dev.nightjar.mast.core.api.service.control.CallContext
import dev.nightjar.mast.core.api.store.JournalStore
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.R
import dev.nightjar.mast.enforcement.runtime.EnforcementRequest
import dev.nightjar.mast.enforcement.runtime.FakeAction
import dev.nightjar.mast.enforcement.runtime.FakeDevice
import dev.nightjar.mast.enforcement.runtime.FakeLog
import dev.nightjar.mast.enforcement.runtime.RevertMode
import dev.nightjar.mast.enforcement.runtime.Rig
import dev.nightjar.mast.enforcement.runtime.TransactionOutcome
import dev.nightjar.mast.enforcement.runtime.Values
import kotlinx.coroutines.test.runTest
import org.junit.Test

class RestoreEverythingTest {
    private val rig = Rig()
    private val log = FakeLog()
    private var pauses = 0
    private val pause = EnforcementPause {
        pauses += 1
        true
    }

    @Test
    fun `a restore that the bridge ran outside the app shows like a restore result`() = runTest {
        val restore = restore(emptyList())

        restore.showOutOfAppRestore(restored = 3, failed = 0)

        val done = restore.lastResult.value
        assertThat(done?.outOfApp).isEqualTo(OutOfAppRestore(restored = 3, failed = 0))
        assertThat(done?.complete).isTrue()
        assertThat(done?.summary).isEqualTo(R.string.enforcement_restore_out_of_app_done)

        restore.showOutOfAppRestore(restored = 1, failed = 2)

        val partial = restore.lastResult.value
        assertThat(partial?.complete).isFalse()
        assertThat(partial?.summary).isEqualTo(R.string.enforcement_restore_out_of_app_incomplete)
    }

    @Test
    fun `an out of app restore with nothing restored shows nothing and a run replaces it`() = runTest {
        val restore = restore(emptyList())

        restore.showOutOfAppRestore(restored = 0, failed = 0)
        assertThat(restore.lastResult.value).isNull()

        restore.showOutOfAppRestore(restored = 2, failed = 0)
        restore.restore()
        assertThat(restore.lastResult.value?.outOfApp).isNull()
    }

    @Test
    fun `one record per revert type restores the initial state, newest first`() = runTest {
        // A modem file, a framework toggle, an overlay and a firewall rule.
        val actions = listOf(
            action("disable_mdt", "efs2:/nv/item_files/modem/test/allowed_item"),
            action("block_2g", "allowed_network_types"),
            action("coarse_location", "hook"),
            action("telemetry_firewall", "firewall"),
        )
        actions.forEach { commit(it) }
        // A missing item that the change created: the revert deletes it again.
        val created = action("sa_n1_mode", "efs2:/nv/item_files/modem/test/created")
        created.inner.device.set(null)
        commit(created)

        val result = restore(actions + created).restore()

        assertThat(result.complete).isTrue()
        assertThat(result.items.map { it.status }.toSet()).containsExactly(RestoreStatus.REVERTED)
        assertThat(result.items.map { it.actionId }).containsExactly(
            "sa_n1_mode_action",
            "telemetry_firewall_action",
            "coarse_location_action",
            "block_2g_action",
            "disable_mdt_action",
        ).inOrder()
        actions.forEach { assertThat(it.inner.device.value).isEqualTo(Values.PREV) }
        assertThat(created.inner.device.absent).isTrue()
        assertThat(pauses).isEqualTo(1)
        val reverts = rig.journal.persisted.filter { it.revertOf != null }
        assertThat(reverts).hasSize(5)
        assertThat(reverts.map { it.trigger }.toSet()).containsExactly(RestoreEverything.TRIGGER)
    }

    @Test
    fun `a restore releases the automatic tower blocks after the pause and before it reads the journal`() = runTest {
        val order = mutableListOf<String>()
        val release = AppBlockRelease { order += "release:pauses=$pauses" }
        val action = action("block_2g", "allowed_network_types")
        commit(action)

        val result = restore(listOf(action), appBlocks = release).restore()

        assertThat(result.complete).isTrue()
        // The pause ran first (one pause), then the release ran once.
        assertThat(order).containsExactly("release:pauses=1")
    }

    @Test
    fun `a release that throws is logged and the restore still puts everything back`() = runTest {
        val release = AppBlockRelease { throw java.io.IOException("synthetic") }
        val action = action("block_2g", "allowed_network_types")
        commit(action)

        val result = restore(listOf(action), appBlocks = release).restore()

        assertThat(result.complete).isTrue()
        assertThat(action.inner.device.value).isEqualTo(Values.PREV)
    }

    @Test
    fun `a restore during a call still releases the automatic tower blocks`() = runTest {
        var released = 0
        val release = AppBlockRelease { released += 1 }
        val action = action("block_2g", "allowed_network_types")
        commit(action)

        val result = restore(listOf(action), FakeCallContext(CallActivity.CALL), release).restore()

        // The reverts wait for the end of the call. The release only records a choice, so it runs.
        assertThat(result.complete).isFalse()
        assertThat(released).isEqualTo(1)
    }

    @Test
    fun `a restore during a call reverts nothing, keeps the pause and says so`() = runTest {
        val action = action("block_2g", "allowed_network_types")
        commit(action)
        val calls = FakeCallContext(CallActivity.CALL)

        val result = restore(listOf(action), calls).restore()

        assertThat(result.complete).isFalse()
        assertThat(result.items.map { it.status }.toSet()).containsExactly(RestoreStatus.SKIPPED_FOR_CALL)
        assertThat(action.inner.device.value).isEqualTo(Values.NEW)
        assertThat(pauses).isEqualTo(1)
        assertThat(rig.journal.persisted.filter { it.revertOf != null }).isEmpty()

        calls.set(CallActivity.IDLE)
        val after = restore(listOf(action), calls).restore()

        assertThat(after.complete).isTrue()
        assertThat(action.inner.device.value).isEqualTo(Values.PREV)
    }

    @Test
    fun `a failed revert does not stop the run and is listed with the guide`() = runTest {
        val bad = action("block_2g", "allowed_network_types").apply { inner.revertMode = RevertMode.FAIL }
        val good = action("disable_mdt", "efs2:/nv/item_files/modem/test/allowed_item")
        commit(good)
        commit(bad)

        val result = restore(listOf(bad, good)).restore()

        assertThat(result.items.map { it.actionId to it.status }).containsExactly(
            "block_2g_action" to RestoreStatus.FAILED,
            "disable_mdt_action" to RestoreStatus.REVERTED,
        ).inOrder()
        assertThat(result.items.first().showGuide).isTrue()
        assertThat(result.complete).isFalse()
        assertThat(result.summary).isEqualTo(R.string.enforcement_restore_incomplete)
        assertThat(good.inner.device.value).isEqualTo(Values.PREV)
    }

    @Test
    fun `an unreadable journal falls back to the bridge restore-all and is not complete`() = runTest {
        var restoreAllCalls = 0
        val broken = object : JournalStore by rig.journal {
            override suspend fun newestFirst(limit: Int, before: TxnId?): List<JournalRecord> =
                throw java.io.IOException("synthetic")
        }
        val restore = RestoreEverything(
            journal = broken,
            actions = emptySet(),
            pause = pause,
            log = log,
            reverter = JournalReverter(broken, rig.clock, log),
            modemRestore = ModemRestoreAll {
                restoreAllCalls += 1
                true
            },
        )

        val result = restore.restore()

        assertThat(restoreAllCalls).isEqualTo(1)
        assertThat(result.journalRead).isFalse()
        assertThat(result.complete).isFalse()
    }

    @Test
    fun `a readable journal never calls the bridge restore-all`() = runTest {
        val radio = action("block_2g", "allowed_network_types")
        commit(radio)
        var restoreAllCalls = 0
        val restore = RestoreEverything(
            journal = rig.journal,
            actions = setOf(radio),
            pause = pause,
            log = log,
            reverter = JournalReverter(rig.journal, rig.clock, log),
            modemRestore = ModemRestoreAll {
                restoreAllCalls += 1
                true
            },
        )

        assertThat(restore.restore().complete).isTrue()
        assertThat(restoreAllCalls).isEqualTo(0)
    }

    @Test
    fun `a pause that fails keeps the run incomplete but still reverts`() = runTest {
        val radio = action("block_2g", "allowed_network_types")
        commit(radio)
        val restore = RestoreEverything(
            rig.journal,
            setOf(radio),
            EnforcementPause { false },
            log,
            JournalReverter(rig.journal, rig.clock, log),
        )

        val result = restore.restore()

        assertThat(result.paused).isFalse()
        assertThat(result.complete).isFalse()
        assertThat(result.summary).isEqualTo(R.string.enforcement_restore_pause_failed)
        assertThat(radio.inner.device.value).isEqualTo(Values.PREV)
    }

    @Test
    fun `reverted records and revert records are not reverted again`() = runTest {
        val radio = action("block_2g", "allowed_network_types")
        commit(radio)
        val restore = restore(listOf(radio))
        restore.restore()

        val again = restore.restore()

        assertThat(again.items).isEmpty()
        assertThat(again.complete).isTrue()
        assertThat(radio.inner.device.value).isEqualTo(Values.PREV)
    }

    @Test
    fun `a research write is neither listed nor put back`() = runTest {
        val modem = action("disable_mdt", "efs2:/nv/item_files/modem/test/allowed_item")
        commit(modem)
        val research = TxnId(9_000_001L)
        rig.journal.begin(
            JournalRecord(
                txnId = research,
                featureId = "research",
                actionId = "research_raw_write",
                mechanism = "efs2",
                target = "/nv/item_files/modem/test/research_item",
                prevValue = "00",
                prevAbsent = false,
                newValue = "01",
                state = JournalState.BEGUN,
                trigger = RestoreEverything.RESEARCH_TRIGGER,
                begunMs = 1L,
            ),
        )
        rig.journal.transition(research, JournalState.COMMITTED, 2L, readback = "01")

        val result = restore(listOf(modem)).restore()

        assertThat(result.items.map { it.actionId }).containsExactly("disable_mdt_action")
        assertThat(result.complete).isTrue()
        assertThat(rig.journal.persisted.filter { it.revertOf != null }.map { it.revertOf })
            .doesNotContain(research)
    }

    @Test
    fun `a record without a bound action is listed with the guide`() = runTest {
        commit(action("gone", "framework"))

        val result = restore(emptyList()).restore()

        assertThat(result.items.single().status).isEqualTo(RestoreStatus.NO_ACTION)
        assertThat(result.items.single().showGuide).isTrue()
        assertThat(result.complete).isFalse()
    }

    @Test
    fun `the progress flow counts each revert and ends finished`() = runTest {
        val first = action("block_2g", "allowed_network_types")
        val second = action("disable_mdt", "efs2:/nv/item_files/modem/test/allowed_item")
        commit(first)
        commit(second)

        restore(listOf(first, second)).restoreEverything().test {
            assertThat(awaitItem().reverted).isEqualTo(0)
            assertThat(awaitItem().reverted).isEqualTo(1)
            val last = awaitItem()
            assertThat(last.finished).isTrue()
            assertThat(last.total).isEqualTo(2)
            assertThat(last.reverted).isEqualTo(2)
            assertThat(last.failed).isEmpty()
            awaitComplete()
        }
    }

    @Test
    fun `restore puts each setting back to stock once and never replays a later change`() = runTest {
        val radio = action("block_2g", "allowed_network_types")
        val modem = action("disable_mdt", "efs2:/nv/item_files/modem/test/allowed_item")
        // Stock to protected, then back to stock: nothing to write.
        commit(radio, Values.NEW)
        commit(radio, Values.PREV)
        // Stock to one value, then to another: one write back to stock.
        commit(modem, Values.NEW)
        commit(modem, Values.OTHER)

        val result = restore(listOf(radio, modem)).restore()

        assertThat(result.complete).isTrue()
        assertThat(radio.inner.reverted).isEmpty()
        assertThat(radio.inner.device.value).isEqualTo(Values.PREV)
        assertThat(modem.inner.reverted.map { it.prevValue to it.newValue }).containsExactly(Values.PREV to Values.OTHER)
        assertThat(modem.inner.device.value).isEqualTo(Values.PREV)
        assertThat(rig.journal.persisted.filter { it.revertOf == null }.map { it.state }.toSet())
            .containsExactly(JournalState.REVERTED)
    }

    @Test
    fun `restoring one SIM puts back only its radio changes and never pauses`() = runTest {
        val radio = action("block_2g", "user_reason_mask")
        val other = action("fast_reregister", "radio_power_cycle")
        val modem = action("disable_mdt", "efs2:/nv/item_files/modem/test/allowed_item")
        commitOn(radio, sim = 1)
        commitOn(other, sim = 0)
        commitOn(modem, sim = 1)

        val items = restore(listOf(radio, other, modem)).restoreSim(SimSlot(1), setOf("user_reason_mask", "radio_power_cycle"))

        assertThat(items.map { it.actionId }).containsExactly("block_2g_action")
        assertThat(items.single().status).isEqualTo(RestoreStatus.REVERTED)
        assertThat(radio.inner.device.value).isEqualTo(Values.PREV)
        // The radio change of the other SIM and the modem file of this SIM stay.
        assertThat(other.inner.device.value).isEqualTo(Values.NEW)
        assertThat(modem.inner.device.value).isEqualTo(Values.NEW)
        assertThat(pauses).isEqualTo(0)
        val reverts = rig.journal.persisted.filter { it.revertOf != null }
        assertThat(reverts.single().trigger).isEqualTo(RestoreEverything.SELF_HEAL_TRIGGER)
    }

    @Test
    fun `restoring one SIM with a failed revert lists it and goes on`() = runTest {
        val bad = action("block_2g", "user_reason_mask").apply { inner.revertMode = RevertMode.FAIL }
        val good = action("fast_reregister", "radio_power_cycle")
        commitOn(good, sim = 1)
        commitOn(bad, sim = 1)

        val items = restore(listOf(bad, good)).restoreSim(SimSlot(1), setOf("user_reason_mask", "radio_power_cycle"))

        assertThat(items.map { it.actionId to it.status }).containsExactly(
            "block_2g_action" to RestoreStatus.FAILED,
            "fast_reregister_action" to RestoreStatus.REVERTED,
        )
    }

    @Test
    fun `restoring one SIM with an unreadable journal returns nothing`() = runTest {
        val broken = object : JournalStore by rig.journal {
            override suspend fun newestFirst(limit: Int, before: TxnId?): List<JournalRecord> =
                throw java.io.IOException("synthetic")
        }
        val restore = RestoreEverything(
            journal = broken,
            actions = emptySet(),
            pause = pause,
            log = log,
            reverter = JournalReverter(broken, rig.clock, log),
        )

        assertThat(restore.restoreSim(SimSlot(1), setOf("user_reason_mask"))).isEmpty()
    }

    @Test
    fun `a switch-off reverts the open change of one setting to the saved stock value`() = runTest {
        val radio = action("block_2g", "enable_2g_reason")
        val other = action("block_3g", "user_reason_mask")
        commitOn(radio, sim = 1)
        commitOn(other, sim = 1)

        // Another SIM has no open change of the setting: nothing to put back there.
        assertThat(restore(listOf(radio, other)).revertSetting("block_2g", "block_2g_action", SimSlot(0), "user"))
            .isEqualTo(RevertOutcome.NotCommitted)
        val outcome = restore(listOf(radio, other)).revertSetting("block_2g", "block_2g_action", SimSlot(1), "user")

        assertThat(outcome).isInstanceOf(RevertOutcome.Reverted::class.java)
        assertThat(radio.inner.device.value).isEqualTo(Values.PREV)
        // The other setting of the SIM stays as NightJar left it, and nothing is paused.
        assertThat(other.inner.device.value).isEqualTo(Values.NEW)
        assertThat(pauses).isEqualTo(0)
        val revert = rig.journal.persisted.single { it.revertOf != null }
        assertThat(revert.trigger).isEqualTo("user")
        assertThat(revert.state).isEqualTo(JournalState.COMMITTED)
        assertThat(rig.journal.persisted.single { it.revertOf == null && it.featureId == "block_2g" }.state)
            .isEqualTo(JournalState.REVERTED)
    }

    @Test
    fun `a switch-off of a setting that NightJar never changed writes nothing`() = runTest {
        val radio = action("block_2g", "enable_2g_reason")

        val outcome = restore(listOf(radio)).revertSetting("block_2g", "block_2g_action", SimSlot(1), "user")

        assertThat(outcome).isEqualTo(RevertOutcome.NotCommitted)
        assertThat(radio.inner.reverted).isEmpty()
        assertThat(rig.journal.persisted).isEmpty()
    }

    @Test
    fun `a switch-off with an unreadable journal fails and writes nothing`() = runTest {
        val broken = object : JournalStore by rig.journal {
            override suspend fun newestFirst(limit: Int, before: TxnId?): List<JournalRecord> =
                throw java.io.IOException("synthetic")
        }
        val radio = action("block_2g", "enable_2g_reason")
        val restore = RestoreEverything(
            journal = broken,
            actions = setOf(radio),
            pause = pause,
            log = log,
            reverter = JournalReverter(broken, rig.clock, log),
        )

        val outcome = restore.revertSetting("block_2g", "block_2g_action", SimSlot(1), "user")

        assertThat(outcome).isInstanceOf(RevertOutcome.Failed::class.java)
        assertThat(radio.inner.reverted).isEmpty()
    }

    private suspend fun commitOn(action: MechanismAction, sim: Int): TxnId {
        val outcome = rig.runtime.execute(EnforcementRequest(action, action.inner.desired(Values.NEW, sim), "policy"))
        return (outcome as TransactionOutcome.Committed).txn
    }

    private fun action(name: String, mechanism: String): MechanismAction =
        MechanismAction(FakeAction(FakeDevice(), featureId = name, id = "${name}_action"), mechanism)

    private suspend fun commit(action: MechanismAction, value: String = Values.NEW): TxnId {
        val outcome = rig.runtime.execute(EnforcementRequest(action, action.inner.desired(value), "policy"))
        return (outcome as TransactionOutcome.Committed).txn
    }

    private fun restore(
        actions: List<MechanismAction>,
        calls: CallContext = CallContext.NONE,
        appBlocks: AppBlockRelease? = null,
    ): RestoreEverything = RestoreEverything(
        journal = rig.journal,
        actions = actions.toSet(),
        pause = pause,
        log = log,
        reverter = JournalReverter(rig.journal, rig.clock, log, calls = calls),
        calls = calls,
        appBlocks = appBlocks,
    )

    /** [inner] with every plan made through [mechanism]. */
    private class MechanismAction(val inner: FakeAction, private val mechanism: String) : ActionPlugin by inner {
        override suspend fun changeKind(desired: DesiredState): ChangeKind = ChangeKind(mechanism)

        override suspend fun plan(desired: DesiredState, actual: ActualState): PlanOutcome =
            PlanOutcome.of(desired, actual, mechanism)
    }
}
