package dev.nightjar.mast.app.wiring.radioactions

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.app.wiring.hook.HookHubLink
import dev.nightjar.mast.app.wiring.hook.HookHubPort
import dev.nightjar.mast.dal.api.plugin.ControlResult
import dev.nightjar.mast.dal.api.plugin.TxnId
import dev.nightjar.mast.enforcement.actions.hook_mode.HookModeStatus
import dev.nightjar.mast.enforcement.actions.supl_xtra_control.GnssLockPort
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootBinderReasons
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootBinderRequest
import dev.nightjar.mast.enforcement.mechanisms.rootbinder.RootBinderResult
import dev.nightjar.mast.hook.host.HookConfirmRequest
import dev.nightjar.mast.hook.host.HookProcessInfo
import dev.nightjar.mast.hook.host.PolicyPushResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.PolicySnapshot
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SuplPortsTest {
    // ---------------------------------------------------------------------------------------------
    // GNSS lock through the root helper

    /** A root helper whose carrier configuration takes an override only after [applyOverride]. */
    private class FakeHelper(var lock: Long = 1L, var autoApply: Boolean = true) {
        val requests = mutableListOf<RootBinderRequest>()
        var setAnswer: RootBinderResult = RootBinderResult.Done
        private var pending: Long? = null

        /** The carrier configuration applies the override now. */
        fun applyOverride() {
            pending?.let { lock = it }
            pending = null
        }

        suspend fun call(request: RootBinderRequest): RootBinderResult {
            requests += request
            return when (request) {
                is RootBinderRequest.GetGpsLock -> RootBinderResult.LongValue(lock)
                is RootBinderRequest.SetGpsLock -> {
                    if (setAnswer == RootBinderResult.Done) {
                        pending = request.value.toLong()
                        if (autoApply) applyOverride()
                    }
                    setAnswer
                }
                else -> RootBinderResult.Unavailable(RootBinderReasons.INVALID_REQUEST, mayHaveRun = false)
            }
        }
    }

    private val helper = FakeHelper()
    private val configChanges = MutableSharedFlow<Int>(extraBufferCapacity = 8)
    private val lockPort = RootGnssLockPort(helper::call, dataSlot = { 1 }, configChanged = configChanges)

    @Test
    fun `the lock reads the bits and an absent key reads as absent`() = runTest {
        assertThat(lockPort.lock(0)).isEqualTo(1)

        helper.lock = RootBinderRequest.GPS_LOCK_ABSENT
        assertThat(lockPort.lock(0)).isEqualTo(GnssLockPort.ABSENT)

        helper.lock = 7L
        assertThat(lockPort.lock(0)).isNull()
        assertThat(lockPort.dataSlot()).isEqualTo(1)
    }

    @Test
    fun `a set that applies at once is done without any wait`() = runTest {
        assertThat(lockPort.setLock(0, 3)).isEqualTo(ControlResult.Done(null))
        assertThat(helper.lock).isEqualTo(3L)
    }

    @Test
    fun `a set that applies later is done at the carrier config change of its slot`() = runTest {
        helper.autoApply = false
        val result = async { lockPort.setLock(0, 3) }
        runCurrent()
        assertThat(result.isCompleted).isFalse()

        // A change for the other slot does not end the wait.
        configChanges.emit(1)
        runCurrent()
        assertThat(result.isCompleted).isFalse()

        helper.applyOverride()
        configChanges.emit(0)
        assertThat(result.await()).isEqualTo(ControlResult.Done(null))
        assertThat(helper.lock).isEqualTo(3L)
    }

    @Test
    fun `a value that never reads back fails at the one time limit, not by repeated reads`() = runTest {
        helper.autoApply = false
        val reads = { helper.requests.count { it is RootBinderRequest.GetGpsLock } }

        val result = async { lockPort.setLock(0, 3) }
        runCurrent()
        val readsAfterSet = reads()
        advanceTimeBy(RootGnssLockPort.READBACK_TIMEOUT_MS + 1)
        runCurrent()

        assertThat(result.await()).isEqualTo(ControlResult.Failed("readback_mismatch"))
        assertThat(reads()).isEqualTo(readsAfterSet)
    }

    @Test
    fun `a phone without the override call is not supported and other failures fail`() = runTest {
        helper.setAnswer = RootBinderResult.Unavailable(RootBinderReasons.API_MISSING, mayHaveRun = false)
        assertThat(lockPort.setLock(0, 3)).isEqualTo(ControlResult.Unsupported)

        helper.setAnswer = RootBinderResult.Unavailable(RootBinderReasons.API_THROWS, mayHaveRun = false)
        assertThat(lockPort.setLock(0, 3)).isInstanceOf(ControlResult.Failed::class.java)
    }

    @Test
    fun `bad slots and values never reach the helper`() = runTest {
        assertThat(lockPort.setLock(0, 4)).isInstanceOf(ControlResult.Failed::class.java)
        assertThat(lockPort.setLock(9, 2)).isInstanceOf(ControlResult.Failed::class.java)
        assertThat(lockPort.lock(-1)).isNull()
        assertThat(RootGnssLockPort(helper::call, dataSlot = { -1 }, configChanged = configChanges).dataSlot()).isNull()
        assertThat(helper.requests).isEmpty()
    }

    // ---------------------------------------------------------------------------------------------
    // SET ID hold through the hook policy channel

    private class FakeHub : HookHubPort {
        val mutableProcesses = MutableStateFlow<List<HookProcessInfo>>(emptyList())
        override val processes: StateFlow<List<HookProcessInfo>> = mutableProcesses
        val snapshots = mutableListOf<PolicySnapshot>()

        override fun pushPolicy(snapshot: PolicySnapshot): PolicyPushResult {
            snapshots += snapshot
            return PolicyPushResult.ACCEPTED
        }

        override fun setConfirmListener(listener: ((HookConfirmRequest) -> Unit)?) = Unit

        override fun release(sessionId: Long, confirmId: Long, allow: Boolean): Boolean = true
    }

    private val hub = FakeHub()

    private fun TestScope.holdPort(): HubSetIdHoldPort =
        HubSetIdHoldPort(HookHubLink(hub, backgroundScope, { 1_000_000L }).also { it.start() })

    private fun systemServer(hookIds: List<String>) =
        HookProcessInfo(1000, "android", "system_server", hookIds, 0, 0, 0, 0)

    /** The phone process registers too: the hook module counts as running only with it. */
    private fun phone() = HookProcessInfo(1001, "com.android.phone", "com.android.phone", listOf("ims_gate"), 0, 0, 0, 0)

    @Test
    fun `the hold is a parameter of the hook entry and goes away when released`() = runTest(UnconfinedTestDispatcher()) {
        hub.mutableProcesses.value = listOf(systemServer(listOf(HubSetIdHoldPort.HOOK_ID)), phone())
        val port = holdPort()

        assertThat(port.status()).isEqualTo(HookModeStatus.READY)
        assertThat(port.setWithheld(true, TxnId(1))).isInstanceOf(ControlResult.Done::class.java)
        assertThat(port.withheld()).isTrue()
        val entry = hub.snapshots.last().hooks.single { it.hook_id == HubSetIdHoldPort.HOOK_ID }
        assertThat(entry.params.single().key).isEqualTo(HubSetIdHoldPort.PARAM)
        assertThat(entry.params.single().value_).isEqualTo(HubSetIdHoldPort.WITHHOLD)

        assertThat(port.setWithheld(false, TxnId(2))).isInstanceOf(ControlResult.Done::class.java)
        assertThat(port.withheld()).isFalse()
        assertThat(hub.snapshots.last().hooks.none { it.hook_id == HubSetIdHoldPort.HOOK_ID }).isTrue()
    }

    @Test
    fun `a system server without the hook is unresolved and no hook module is absent`() = runTest(UnconfinedTestDispatcher()) {
        val port = holdPort()
        assertThat(port.status()).isEqualTo(HookModeStatus.ABSENT)

        hub.mutableProcesses.value = listOf(systemServer(listOf("aosp_nfw_location")), phone())
        assertThat(port.status()).isEqualTo(HookModeStatus.UNRESOLVED)
    }
}
