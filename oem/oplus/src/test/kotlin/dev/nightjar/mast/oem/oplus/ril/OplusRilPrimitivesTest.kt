package dev.nightjar.mast.oem.oplus.ril

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.fakes.service.FakeCapabilityRegistry
import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityConfidence
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.NetType
import org.junit.Test
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class OplusRilPrimitivesTest {
    private val txn = TxnId(42)
    private val sim0 = SimSlot(0)
    private val sim1 = SimSlot(1)

    private val channel = FakeSubsysRadioChannel()
    private val registry = FakeCapabilityRegistry().apply {
        set(OplusRilCapabilities.FILTER_ARFCN, available())
        set(OplusRilCapabilities.LOCK_CELL, available())
    }

    private fun primitives() = OplusRilPrimitives(channel, registry, timeout = 5.seconds)

    // The by-name allow-list.

    @Test
    fun `bar cell sends setBarCellOpt by name with the journal transaction and returns the result code`() = runTest {
        channel.reply = SubsysRadioReply.Answered(0)

        val result = primitives()
            .barCell(sim0, NetType.NET_TYPE_LTE, pci = 101, arfcn = 1850, txn = txn)

        assertThat(result).isEqualTo(RilResult.Done(0))
        assertThat((result as RilResult.Done).succeeded).isTrue()
        val request = channel.requests.single()
        assertThat(request.methodName).isEqualTo("setBarCellOpt")
        assertThat(request.service).isEqualTo("slot1")
        assertThat(request.txn).isEqualTo(txn)
        assertThat(request.args).isEqualTo(SubsysRadioArgs.BarCell(OplusNetCode.LTE, 101, 1850))
    }

    @Test
    fun `each primitive maps to its named method and service`() = runTest {
        val p = primitives()

        p.resetBarCell(sim1, NetType.NET_TYPE_NR_SA, pci = 900, arfcn = 627_264, txn)
        val lock = LockCellRequest(NetType.NET_TYPE_LTE, arfcn = 300, pci = 7, band = 3, enforce = true)
        p.lockCellAndBand(sim0, lock, txn)
        p.unlockCellAndBand(sim1, NetType.NET_TYPE_LTE, txn)

        assertThat(channel.requests.map { it.methodName })
            .containsExactly("resetBarCell", "lockCellAndBand", "unlockCellAndBand").inOrder()
        assertThat(channel.requests.map { it.service }).containsExactly("slot2", "slot1", "slot2").inOrder()
        assertThat(channel.requests[0].args).isEqualTo(SubsysRadioArgs.ResetBarCell(OplusNetCode.NR, 627_264, 900))
        assertThat(channel.requests[1].args).isEqualTo(
            SubsysRadioArgs.LockCell(
                netCode = OplusNetCode.LTE,
                arfcn = 300,
                pci = 7,
                scs = 0,
                band = 3,
                enableGsm1900 = 0,
                lockMode = 0,
                enforce = true,
            ),
        )
        assertThat(channel.requests[2].args).isEqualTo(SubsysRadioArgs.UnlockCell(OplusNetCode.LTE))
        assertThat(channel.requests.map { it.txn }.toSet()).containsExactly(txn)
    }

    @Test
    fun `a non-zero result code is returned as it is`() = runTest {
        channel.reply = SubsysRadioReply.Answered(-3)

        val result = primitives().unlockCellAndBand(sim0, NetType.NET_TYPE_LTE, txn)

        assertThat(result).isEqualTo(RilResult.Done(-3))
        assertThat((result as RilResult.Done).succeeded).isFalse()
    }

    @Test
    fun `a method that writes NV items or reboots the modem is off the allow-list and refused`() = runTest {
        val p = primitives()
        val args = SubsysRadioArgs.UnlockCell(OplusNetCode.LTE)
        val dangerous = listOf(
            "writeNvItem",
            "writeNv",
            "triggerModemCrash",
            "requireModemReboot",
            "resetModemConfig",
            "restoreNvBackup",
            "setImeiSvn",
            "setFactoryModeGPIO",
            "updateSimlockBlob",
            "setCarrierLockBlob",
            "setRegionLockBlob",
            "satelliteFirmwareDownLoad",
        )
        for (name in dangerous) {
            val result = p.invoke(name, sim0, args, txn)
            assertThat(result).isInstanceOf(RilResult.Refused::class.java)
            assertThat((result as RilResult.Refused).reason).isEqualTo(RilRefusal.NOT_ALLOW_LISTED)
            assertThat(SubsysRadioAllowList.check(name)).isEqualTo(MethodCheck.NotAllowed)
        }
        assertThat(channel.requests).isEmpty()
    }

    @Test
    fun `every other ISubsysRadio method or near name is refused`() = runTest {
        val p = primitives()
        val args = SubsysRadioArgs.UnlockCell(OplusNetCode.LTE)
        // sendSceneMode and getSceneMode are on the allow-list (the ignore 2G/3G redirect feature).
        val others = listOf(
            "setRedirectOptSetting",
            "setBarCell",
            "setLteDubiousCell",
            "enableCellBarring",
            "setIgnorePsPaging",
            "189",
            "",
            "unlockcellandband",
            " unlockCellAndBand",
            "unlockCellAndBand ",
        )

        for (name in others) {
            val result = p.invoke(name, sim0, args, txn)
            assertThat((result as RilResult.Refused).reason).isEqualTo(RilRefusal.NOT_ALLOW_LISTED)
        }
        assertThat(channel.requests).isEmpty()
    }

    @Test
    fun `arguments of another method are invalid`() = runTest {
        val result = primitives().invoke("unlockCellAndBand", sim0, SubsysRadioArgs.ResetBarCell(1, 10, 10), txn)

        assertThat(result).isEqualTo(RilResult.Invalid("arguments_do_not_match_method"))
        assertThat(channel.requests).isEmpty()
    }

    // Journal transaction, SIM slot and ranges.

    @Test
    fun `a call without a journal transaction is refused`() = runTest {
        val result = primitives().barCell(sim0, NetType.NET_TYPE_LTE, 1, 1, TxnId(0))

        assertThat((result as RilResult.Refused).reason).isEqualTo(RilRefusal.NO_TXN)
        assertThat(channel.requests).isEmpty()
    }

    @Test
    fun `the device slot and slots above 1 are invalid`() = runTest {
        val p = primitives()

        assertThat(p.unlockCellAndBand(SimSlot.DEVICE, NetType.NET_TYPE_LTE, txn))
            .isEqualTo(RilResult.Invalid("sim_slot_not_supported"))
        assertThat(p.unlockCellAndBand(SimSlot(2), NetType.NET_TYPE_LTE, txn))
            .isEqualTo(RilResult.Invalid("sim_slot_not_supported"))
        assertThat(channel.requests).isEmpty()
    }

    @Test
    fun `network types without an OPLUS code are invalid`() = runTest {
        val p = primitives()
        val noCode = listOf(
            NetType.NET_TYPE_UNSPECIFIED,
            NetType.NET_TYPE_GSM,
            NetType.NET_TYPE_UMTS,
            NetType.NET_TYPE_NTN_NB_IOT,
            NetType.NET_TYPE_NTN_NR,
            NetType.NET_TYPE_IWLAN,
            NetType.NET_TYPE_NONE,
        )

        for (netType in noCode) {
            val notSupported = RilResult.Invalid("net_type_not_supported")
            assertThat(p.barCell(sim0, netType, 1, 1, txn)).isEqualTo(notSupported)
            assertThat(p.unlockCellAndBand(sim0, netType, txn)).isEqualTo(notSupported)
        }
        assertThat(OplusNetCode.of(NetType.NET_TYPE_NR_NSA)).isEqualTo(OplusNetCode.NR)
        assertThat(channel.requests).isEmpty()
    }

    @Test
    fun `cell values out of range are invalid at each boundary`() = runTest {
        val p = primitives()
        val lte = NetType.NET_TYPE_LTE
        val nr = NetType.NET_TYPE_NR_SA

        assertThat(p.barCell(sim0, lte, -1, 1, txn)).isEqualTo(RilResult.Invalid("pci_out_of_range"))
        assertThat(p.barCell(sim0, lte, 504, 1, txn)).isEqualTo(RilResult.Invalid("pci_out_of_range"))
        assertThat(p.barCell(sim0, nr, 1008, 1, txn)).isEqualTo(RilResult.Invalid("pci_out_of_range"))
        assertThat(p.barCell(sim0, lte, 1, -1, txn)).isEqualTo(RilResult.Invalid("arfcn_out_of_range"))
        assertThat(p.barCell(sim0, lte, 1, 262_144, txn)).isEqualTo(RilResult.Invalid("arfcn_out_of_range"))
        assertThat(p.barCell(sim0, nr, 1, 3_279_166, txn)).isEqualTo(RilResult.Invalid("arfcn_out_of_range"))
        assertThat(channel.requests).isEmpty()

        assertThat(p.barCell(sim0, lte, 503, 262_143, txn)).isEqualTo(RilResult.Done(0))
        assertThat(p.barCell(sim0, nr, 1007, 3_279_165, txn)).isEqualTo(RilResult.Done(0))
        assertThat(p.barCell(sim0, lte, 0, 0, txn)).isEqualTo(RilResult.Done(0))
        assertThat(channel.requests).hasSize(3)
    }

    @Test
    fun `lock fields out of range are invalid`() = runTest {
        val p = primitives()
        val base = LockCellRequest(NetType.NET_TYPE_NR_SA, arfcn = 627_264, pci = 5)

        assertThat(p.lockCellAndBand(sim0, base.copy(scs = -1), txn)).isEqualTo(RilResult.Invalid("scs_negative"))
        assertThat(p.lockCellAndBand(sim0, base.copy(band = -1), txn)).isEqualTo(RilResult.Invalid("band_negative"))
        assertThat(p.lockCellAndBand(sim0, base.copy(lockMode = -1), txn))
            .isEqualTo(RilResult.Invalid("lock_mode_negative"))
        assertThat(p.invoke("lockCellAndBand", sim0, SubsysRadioArgs.LockCell(1, 1, 1, 0, 0, 2, 0, false), txn))
            .isEqualTo(RilResult.Invalid("gsm1900_flag_not_0_or_1"))
        assertThat(p.invoke("unlockCellAndBand", sim0, SubsysRadioArgs.UnlockCell(3), txn))
            .isEqualTo(RilResult.Invalid("net_code_unknown"))
        assertThat(channel.requests).isEmpty()

        assertThat(p.lockCellAndBand(sim0, base.copy(enableGsm1900 = true), txn)).isEqualTo(RilResult.Done(0))
        assertThat((channel.requests.single().args as SubsysRadioArgs.LockCell).enableGsm1900).isEqualTo(1)
    }

    // Capability.

    @Test
    fun `a forward change needs its capability to be available`() = runTest {
        registry.set(OplusRilCapabilities.FILTER_ARFCN, unavailable("hook_unresolved:oplus_ril"))
        val p = primitives()

        val result = p.barCell(sim0, NetType.NET_TYPE_LTE, 1, 1, txn)

        assertThat(result).isEqualTo(RilResult.Refused(RilRefusal.CAPABILITY_UNAVAILABLE, "hook_unresolved:oplus_ril"))
        assertThat(channel.requests).isEmpty()
    }

    @Test
    fun `an unknown capability is not available`() = runTest {
        val empty = FakeCapabilityRegistry()
        val p = OplusRilPrimitives(channel, empty, timeout = 5.seconds)

        val result = p.lockCellAndBand(sim0, LockCellRequest(NetType.NET_TYPE_LTE, 1, 1), txn)

        assertThat(result).isEqualTo(RilResult.Refused(RilRefusal.CAPABILITY_UNAVAILABLE, "unknown_capability"))
        assertThat(channel.requests).isEmpty()
    }

    @Test
    fun `a revert runs even when the capability is not available`() = runTest {
        registry.set(OplusRilCapabilities.LOCK_CELL, unavailable("needs_lsposed"))

        val result = primitives().unlockCellAndBand(sim0, NetType.NET_TYPE_LTE, txn)

        assertThat(result).isEqualTo(RilResult.Done(0))
    }

    @Test
    fun `a forward change runs at once`() = runTest {
        val p = primitives()

        val result = p.barCell(sim0, NetType.NET_TYPE_LTE, 1, 1, txn)

        assertThat(result).isEqualTo(RilResult.Done(0))
        assertThat(channel.requests).hasSize(1)
        assertThat(testScheduler.currentTime).isEqualTo(0L)
    }

    @Test
    fun `a revert runs at once`() = runTest {
        val result = primitives().resetBarCell(sim0, NetType.NET_TYPE_LTE, 1, 1, txn)

        assertThat(result).isEqualTo(RilResult.Done(0))
        assertThat(testScheduler.currentTime).isEqualTo(0L)
    }

    // Hook answers.

    @Test
    fun `a call the hook did not send is reported as not sent`() = runTest {
        channel.reply = SubsysRadioReply.NotSent("no_hook")

        val result = primitives().unlockCellAndBand(sim0, NetType.NET_TYPE_LTE, txn)

        assertThat(result).isEqualTo(RilResult.NotSent("no_hook"))
    }

    @Test
    fun `a failure after the send is uncertain`() = runTest {
        channel.reply = SubsysRadioReply.Failed("binder_died")

        val result = primitives().barCell(sim0, NetType.NET_TYPE_LTE, 1, 1, txn)

        assertThat(result).isInstanceOf(RilResult.Uncertain::class.java)
    }

    @Test
    fun `no answer within the timeout is uncertain`() = runTest {
        channel.hang = true

        val result = primitives().barCell(sim0, NetType.NET_TYPE_LTE, 1, 1, txn)

        assertThat(result).isInstanceOf(RilResult.Uncertain::class.java)
        assertThat(channel.requests).hasSize(1)
    }

    @Test
    fun `an exception from the channel is uncertain and its message is not kept`() = runTest {
        channel.failure = IllegalStateException("slot data 001010000000001")

        val result = primitives().barCell(sim0, NetType.NET_TYPE_LTE, 1, 1, txn)

        assertThat(result).isInstanceOf(RilResult.Uncertain::class.java)
        assertThat((result as RilResult.Uncertain).detail).doesNotContain("001010000000001")
    }

    @Test
    fun `the request rejects a wrong method, service or transaction`() {
        val args = SubsysRadioArgs.UnlockCell(OplusNetCode.LTE)

        assertThat(runCatching { SubsysRadioRequest("resetBarCell", "slot1", args, txn) }.isFailure).isTrue()
        assertThat(runCatching { SubsysRadioRequest("unlockCellAndBand", "slot3", args, txn) }.isFailure).isTrue()
        assertThat(runCatching { SubsysRadioRequest("unlockCellAndBand", "slot1", args, TxnId(0)) }.isFailure).isTrue()
        assertThat(runCatching { SubsysRadioRequest("unlockCellAndBand", "slot1", args, txn) }.isSuccess).isTrue()
    }

    // Scene mode: the redirect skip.

    @Test
    fun `a scene enter is a forward change that runs at once`() = runTest {
        registry.set(OplusRilCapabilities.IGNORE_23G, available())
        val p = primitives()

        val result = p.sendSceneMode(sim0, 102, OplusScenes.ENTER, txn)

        assertThat(result).isEqualTo(RilResult.Done(0))
        assertThat(channel.requests.single().args).isEqualTo(SubsysRadioArgs.SceneMode(102, 1))
        assertThat(channel.requests.single().methodName).isEqualTo("sendSceneMode")
    }

    @Test
    fun `a scene exit is a revert that never needs the capability`() = runTest {
        val result = primitives().sendSceneMode(sim1, 102, OplusScenes.EXIT, txn)

        assertThat(result).isEqualTo(RilResult.Done(0))
        assertThat(channel.requests.single().service).isEqualTo("slot2")
    }

    @Test
    fun `a scene enter without the capability is refused and nothing is sent`() = runTest {
        registry.set(OplusRilCapabilities.IGNORE_23G, unavailable("cap_reason_oem_absent"))

        val result = primitives().sendSceneMode(sim0, 102, OplusScenes.ENTER, txn)

        assertThat((result as RilResult.Refused).reason).isEqualTo(RilRefusal.CAPABILITY_UNAVAILABLE)
        assertThat(channel.requests).isEmpty()
    }

    @Test
    fun `a scene read gives the scene state`() = runTest {
        registry.set(OplusRilCapabilities.IGNORE_23G, available())
        channel.reply = SubsysRadioReply.Answered(0, 1)

        val result = primitives().readSceneMode(sim0, 102)

        assertThat(result).isEqualTo(RilResult.Done(0, 1))
        assertThat(channel.requests.single().txn).isEqualTo(OplusRilPrimitives.READ_TXN)
        assertThat(channel.requests.single().args).isEqualTo(SubsysRadioArgs.SceneState(102))
    }

    @Test
    fun `scene arguments out of range are invalid and nothing is sent`() = runTest {
        registry.set(OplusRilCapabilities.IGNORE_23G, available())
        val p = primitives()

        assertThat(p.sendSceneMode(sim0, 0, OplusScenes.ENTER, txn)).isInstanceOf(RilResult.Invalid::class.java)
        assertThat(p.sendSceneMode(sim0, 102, 4, txn)).isInstanceOf(RilResult.Invalid::class.java)
        assertThat(p.sendSceneMode(sim0, 102, -1, txn)).isInstanceOf(RilResult.Invalid::class.java)
        assertThat(p.readSceneMode(sim0, -5)).isInstanceOf(RilResult.Invalid::class.java)
        assertThat(channel.requests).isEmpty()
    }

    private fun available() = Availability(AvailabilityStatus.AVAILABLE, "ok", null, AvailabilityConfidence.PROBED)

    private fun unavailable(reason: String) =
        Availability(AvailabilityStatus.UNAVAILABLE, reason, null, AvailabilityConfidence.PROBED)
}

/** A fake of the hook's privileged call. It records each request and answers with [reply]. */
private class FakeSubsysRadioChannel : SubsysRadioChannel {
    val requests = mutableListOf<SubsysRadioRequest>()

    @Volatile var reply: SubsysRadioReply = SubsysRadioReply.Answered(0)

    @Volatile var hang: Boolean = false

    @Volatile var failure: Exception? = null

    override suspend fun call(request: SubsysRadioRequest): SubsysRadioReply {
        synchronized(requests) { requests += request }
        failure?.let { throw it }
        if (hang) awaitCancellation()
        return reply
    }
}
