package dev.nightjar.mast.app.wiring.callcontext

import com.google.common.truth.Truth.assertThat
import nightjar.contract.v1.CallStateChanged
import nightjar.contract.v1.IdHash
import okio.ByteString.Companion.toByteString
import org.junit.Test

class CallFoldTest {

    private fun call(state: CallStateChanged.State, id: Int = 1, emergency: Boolean = false): CallStateChanged =
        CallStateChanged(
            call_hash = IdHash(value_ = ByteArray(16) { id.toByte() }.toByteString()),
            state = state,
            emergency = emergency,
        )

    @Test
    fun nothingReadYetCountsAsNoCall() {
        val fold = CallFold()
        assertThat(fold.busy()).isFalse()

        fold.onFramework(-1, CallState.IDLE)

        assertThat(fold.busy()).isFalse()
    }

    @Test
    fun ringingOrOffHookOnAnySubscriptionIsACall() {
        val fold = CallFold()
        fold.onFramework(-1, CallState.IDLE)
        fold.onFramework(3, CallState.RINGING)
        assertThat(fold.busy()).isTrue()

        fold.onFramework(3, CallState.OFFHOOK)
        assertThat(fold.busy()).isTrue()

        fold.onFramework(3, CallState.IDLE)
        assertThat(fold.busy()).isFalse()
    }

    @Test
    fun aSubscriptionThatGoesAwayNoLongerCounts() {
        val fold = CallFold()
        fold.onFramework(-1, CallState.IDLE)
        fold.onFramework(4, CallState.OFFHOOK)

        fold.onFramework(4, null)

        assertThat(fold.busy()).isFalse()
    }

    @Test
    fun busCallsAreCallsUntilTheirDisconnect() {
        val fold = CallFold()
        for (state in listOf(
            CallStateChanged.State.STATE_DIALING,
            CallStateChanged.State.STATE_INCOMING,
            CallStateChanged.State.STATE_ALERTING,
            CallStateChanged.State.STATE_ACTIVE,
            CallStateChanged.State.STATE_HOLDING,
            CallStateChanged.State.STATE_UNSPECIFIED,
        )) {
            fold.onBus(0, call(state))
            assertThat(fold.busy()).isTrue()
        }

        fold.onBus(0, call(CallStateChanged.State.STATE_DISCONNECTED))

        assertThat(fold.busy()).isFalse()
    }

    @Test
    fun aBusCallMarkedAsEmergencyIsReported() {
        val fold = CallFold()
        fold.onBus(0, call(CallStateChanged.State.STATE_ACTIVE, id = 1))
        assertThat(fold.busEmergency()).isFalse()

        fold.onBus(1, call(CallStateChanged.State.STATE_ACTIVE, id = 2, emergency = true))
        assertThat(fold.busEmergency()).isTrue()

        fold.onBus(1, call(CallStateChanged.State.STATE_DISCONNECTED, id = 2, emergency = true))
        assertThat(fold.busEmergency()).isFalse()
        assertThat(fold.busy()).isTrue()
    }

    @Test
    fun busCallsOnTwoSimsAreKeptApart() {
        val fold = CallFold()
        fold.onBus(0, call(CallStateChanged.State.STATE_ACTIVE, id = 1))
        fold.onBus(1, call(CallStateChanged.State.STATE_ACTIVE, id = 1))

        fold.onBus(0, call(CallStateChanged.State.STATE_DISCONNECTED, id = 1))
        assertThat(fold.busy()).isTrue()

        fold.onBus(1, call(CallStateChanged.State.STATE_DISCONNECTED, id = 1))
        assertThat(fold.busy()).isFalse()
    }

    @Test
    fun aDisconnectOfAnUnknownCallChangesNothing() {
        val fold = CallFold()
        fold.onBus(0, call(CallStateChanged.State.STATE_ACTIVE, id = 1))

        fold.onBus(0, call(CallStateChanged.State.STATE_DISCONNECTED, id = 2))

        assertThat(fold.busy()).isTrue()
    }

    @Test
    fun anEventWithoutCallHashStillCounts() {
        val fold = CallFold()
        fold.onBus(0, CallStateChanged(state = CallStateChanged.State.STATE_ACTIVE))
        assertThat(fold.busy()).isTrue()

        fold.onBus(0, CallStateChanged(state = CallStateChanged.State.STATE_DISCONNECTED))
        assertThat(fold.busy()).isFalse()
    }

    @Test
    fun theEndOfAFrameworkCallClearsABusCallThatMissedItsDisconnect() {
        val fold = CallFold()
        fold.onFramework(-1, CallState.OFFHOOK)
        fold.onBus(0, call(CallStateChanged.State.STATE_ACTIVE))

        fold.onFramework(-1, CallState.IDLE)

        assertThat(fold.busy()).isFalse()
    }

    @Test
    fun anIdleFrameworkReadingWithoutAnEndKeepsABusCall() {
        val fold = CallFold()
        fold.onFramework(-1, CallState.IDLE)
        fold.onBus(0, call(CallStateChanged.State.STATE_DIALING))

        // Another subscription reports idle: no call ended, so the bus call stays.
        fold.onFramework(2, CallState.IDLE)

        assertThat(fold.busy()).isTrue()
    }

    @Test
    fun lostSourcesGoBackToNoCall() {
        val fold = CallFold()
        fold.onFramework(-1, CallState.OFFHOOK)
        fold.onBus(0, call(CallStateChanged.State.STATE_ACTIVE))

        fold.onFrameworkLost()
        fold.onBusLost()

        assertThat(fold.busy()).isFalse()
    }

    @Test
    fun tooManyBusCallsDropTheOldestAndCountIt() {
        val fold = CallFold()
        repeat(CallFold.MAX_BUS_CALLS + 2) { fold.onBus(0, call(CallStateChanged.State.STATE_ACTIVE, id = it)) }

        assertThat(fold.droppedBusCalls).isEqualTo(2L)
        assertThat(fold.busy()).isTrue()
    }

    @Test
    fun tooManySubscriptionsKeepTheBusyStates() {
        val fold = CallFold()
        repeat(CallFold.MAX_KEYS) { fold.onFramework(it, CallState.IDLE) }

        // A new idle key is ignored, a new busy key replaces an idle one.
        fold.onFramework(100, CallState.IDLE)
        assertThat(fold.busy()).isFalse()
        fold.onFramework(101, CallState.OFFHOOK)
        assertThat(fold.busy()).isTrue()
    }
}
