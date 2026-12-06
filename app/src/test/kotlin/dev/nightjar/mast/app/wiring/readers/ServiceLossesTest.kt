package dev.nightjar.mast.app.wiring.readers

import com.google.common.truth.Truth.assertThat
import nightjar.contract.v1.RegistrationState.State
import org.junit.Test

/** Which registration events count as a loss of service. */
class ServiceLossesTest {
    @Test
    fun aLossIsTheFirstStateWithoutServiceAfterServiceAndANewLossNeedsServiceBetween() {
        val losses = ServiceLosses.lossTimes(
            listOf(
                1L to State.STATE_REGISTERED_HOME,
                2L to State.STATE_SEARCHING,
                3L to State.STATE_NO_SERVICE,
                4L to State.STATE_REGISTERED_HOME,
                5L to State.STATE_SEARCHING,
            ),
        )
        assertThat(losses).containsExactly(2L, 5L).inOrder()
    }

    @Test
    fun aFirstReportWithoutServiceCountsAndAnUnsetStateChangesNothing() {
        assertThat(ServiceLosses.lossTimes(listOf(1L to State.STATE_NO_SERVICE))).containsExactly(1L)
        assertThat(
            ServiceLosses.lossTimes(
                listOf(1L to State.STATE_REGISTERED_HOME, 2L to State.STATE_UNSPECIFIED, 3L to State.STATE_REGISTERED_ROAMING),
            ),
        ).isEmpty()
    }

    @Test
    fun noEventsGiveNoLoss() {
        assertThat(ServiceLosses.lossTimes(emptyList())).isEmpty()
    }
}
