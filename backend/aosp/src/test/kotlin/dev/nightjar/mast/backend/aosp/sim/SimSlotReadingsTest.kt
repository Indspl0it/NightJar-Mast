package dev.nightjar.mast.backend.aosp.sim

import android.telephony.TelephonyManager
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.model.Plmn
import org.junit.Test

class SimSlotReadingsTest {

    private fun reading(
        simState: Int,
        airplaneMode: Boolean = false,
        subscriptionId: Int? = 3,
        iccid: String? = TestIccids.FIRST,
        embedded: Boolean = false,
        mcc: String? = "001",
        mnc: String? = "01",
    ): SimSlotReading = slotReading(
        slot = 1,
        simState = simState,
        airplaneMode = airplaneMode,
        subscriptionId = subscriptionId,
        iccid = iccid,
        embedded = embedded,
        mcc = mcc,
        mnc = mnc,
    )

    @Test
    fun everyCardStateMapsToPresence() {
        val present = listOf(
            TelephonyManager.SIM_STATE_PIN_REQUIRED,
            TelephonyManager.SIM_STATE_PUK_REQUIRED,
            TelephonyManager.SIM_STATE_NETWORK_LOCKED,
            TelephonyManager.SIM_STATE_READY,
            TelephonyManager.SIM_STATE_PERM_DISABLED,
            TelephonyManager.SIM_STATE_CARD_IO_ERROR,
            TelephonyManager.SIM_STATE_CARD_RESTRICTED,
            SIM_STATE_LOADED,
            SIM_STATE_PRESENT,
        )
        present.forEach { assertThat(cardPresence(it)).isEqualTo(CardPresence.PRESENT) }
        assertThat(cardPresence(TelephonyManager.SIM_STATE_ABSENT)).isEqualTo(CardPresence.ABSENT)
        listOf(TelephonyManager.SIM_STATE_UNKNOWN, TelephonyManager.SIM_STATE_NOT_READY, -1, 12, Int.MAX_VALUE)
            .forEach { assertThat(cardPresence(it)).isEqualTo(CardPresence.UNKNOWN) }
    }

    @Test
    fun readyCardWithSubscriptionIsPresentWithItsIdentity() {
        val result = reading(TelephonyManager.SIM_STATE_READY, embedded = true)

        assertThat(result.slot).isEqualTo(1)
        assertThat(result.presence).isEqualTo(CardPresence.PRESENT)
        assertThat(result.subscriptionId).isEqualTo(3)
        assertThat(result.iccid).isEqualTo(TestIccids.FIRST)
        assertThat(result.esim).isTrue()
        assertThat(result.homePlmn).isEqualTo(TEST_PLMN)
    }

    @Test
    fun readyCardWithoutSubscriptionIsStillLoading() {
        listOf(TelephonyManager.SIM_STATE_READY, SIM_STATE_LOADED, SIM_STATE_PRESENT).forEach { state ->
            val result = reading(state, subscriptionId = null, iccid = null)
            assertThat(result.presence).isEqualTo(CardPresence.UNKNOWN)
        }
    }

    @Test
    fun lockedOrFaultyCardWithoutSubscriptionIsPresent() {
        listOf(
            TelephonyManager.SIM_STATE_PIN_REQUIRED,
            TelephonyManager.SIM_STATE_PUK_REQUIRED,
            TelephonyManager.SIM_STATE_NETWORK_LOCKED,
            TelephonyManager.SIM_STATE_PERM_DISABLED,
            TelephonyManager.SIM_STATE_CARD_IO_ERROR,
            TelephonyManager.SIM_STATE_CARD_RESTRICTED,
        ).forEach { state ->
            val result = reading(state, subscriptionId = null, iccid = null, mcc = null, mnc = null)
            assertThat(result.presence).isEqualTo(CardPresence.PRESENT)
            assertThat(result.subscriptionId).isNull()
            assertThat(result.iccid).isNull()
        }
    }

    @Test
    fun absentCardWithoutSubscriptionIsAbsentAndCarriesNoIdentity() {
        val result = reading(TelephonyManager.SIM_STATE_ABSENT, subscriptionId = null)

        assertThat(result.presence).isEqualTo(CardPresence.ABSENT)
        assertThat(result.iccid).isNull()
        assertThat(result.homePlmn).isNull()
        assertThat(result.esim).isFalse()
    }

    @Test
    fun absentStateWithSubscriptionIsContradictoryAndUnknown() {
        val result = reading(TelephonyManager.SIM_STATE_ABSENT)

        assertThat(result.presence).isEqualTo(CardPresence.UNKNOWN)
        assertThat(result.iccid).isNull()
    }

    @Test
    fun absentStateInAirplaneModeIsUnknownSoItNeverReadsAsRemoval() {
        val result = reading(TelephonyManager.SIM_STATE_ABSENT, airplaneMode = true, subscriptionId = null)

        assertThat(result.presence).isEqualTo(CardPresence.UNKNOWN)
    }

    @Test
    fun presentCardInAirplaneModeStaysPresent() {
        val result = reading(TelephonyManager.SIM_STATE_READY, airplaneMode = true)

        assertThat(result.presence).isEqualTo(CardPresence.PRESENT)
    }

    @Test
    fun unknownOrNotReadyStateWithSubscriptionIsPresent() {
        listOf(TelephonyManager.SIM_STATE_UNKNOWN, TelephonyManager.SIM_STATE_NOT_READY).forEach { state ->
            assertThat(reading(state).presence).isEqualTo(CardPresence.PRESENT)
            assertThat(reading(state, subscriptionId = null).presence).isEqualTo(CardPresence.UNKNOWN)
        }
    }

    @Test
    fun invalidOrMissingHomeNetworkIsLeftUnset() {
        assertThat(reading(TelephonyManager.SIM_STATE_READY, mcc = null).homePlmn).isNull()
        assertThat(reading(TelephonyManager.SIM_STATE_READY, mnc = null).homePlmn).isNull()
        assertThat(reading(TelephonyManager.SIM_STATE_READY, mcc = "", mnc = "").homePlmn).isNull()
        assertThat(reading(TelephonyManager.SIM_STATE_READY, mcc = "0011", mnc = "01").homePlmn).isNull()
        assertThat(reading(TelephonyManager.SIM_STATE_READY, mcc = "001", mnc = "1").homePlmn).isNull()
        assertThat(reading(TelephonyManager.SIM_STATE_READY, mcc = "001", mnc = "001").homePlmn)
            .isEqualTo(Plmn("001", "001"))
    }

    @Test
    fun toStringNeverShowsTheIccid() {
        val text = reading(TelephonyManager.SIM_STATE_READY).toString()

        assertThat(text).doesNotContain(TestIccids.FIRST)
        assertThat(text).doesNotContain(TestIccids.FIRST.takeLast(8))
        assertThat(text).contains("iccid=hidden")
        assertThat(present(0, iccid = null).toString()).contains("iccid=none")
    }
}
