package dev.nightjar.mast.backend.aosp.telephony

import dev.nightjar.mast.dal.api.model.Plmn
import nightjar.contract.v1.NetType
import nightjar.contract.v1.RegistrationState
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FrameworkValuesTest {

    @Test
    fun frameworkNetworkTypesMapToTheirFamily() {
        val expected = mapOf(
            FrameworkNetworkType.GPRS to NetType.NET_TYPE_GSM,
            FrameworkNetworkType.EDGE to NetType.NET_TYPE_GSM,
            FrameworkNetworkType.GSM to NetType.NET_TYPE_GSM,
            FrameworkNetworkType.UMTS to NetType.NET_TYPE_UMTS,
            FrameworkNetworkType.HSDPA to NetType.NET_TYPE_UMTS,
            FrameworkNetworkType.HSUPA to NetType.NET_TYPE_UMTS,
            FrameworkNetworkType.HSPA to NetType.NET_TYPE_UMTS,
            FrameworkNetworkType.HSPAP to NetType.NET_TYPE_UMTS,
            FrameworkNetworkType.TD_SCDMA to NetType.NET_TYPE_UMTS,
            FrameworkNetworkType.LTE to NetType.NET_TYPE_LTE,
            FrameworkNetworkType.LTE_CA to NetType.NET_TYPE_LTE,
            FrameworkNetworkType.NR to NetType.NET_TYPE_NR_SA,
            FrameworkNetworkType.IWLAN to NetType.NET_TYPE_IWLAN,
        )
        for ((framework, contract) in expected) assertEquals(contract, netTypeOf(framework), "type $framework")
    }

    @Test
    fun unknownAndCdmaTypesStayUnknownNeverADefaultType() {
        val unknown = listOf(
            FrameworkNetworkType.UNKNOWN,
            FrameworkNetworkType.CDMA,
            FrameworkNetworkType.EVDO_0,
            FrameworkNetworkType.EVDO_A,
            FrameworkNetworkType.EVDO_B,
            FrameworkNetworkType.ONE_X_RTT,
            FrameworkNetworkType.EHRPD,
            FrameworkNetworkType.IDEN,
            99,
            -1,
        )
        for (type in unknown) assertEquals(NetType.NET_TYPE_UNSPECIFIED, netTypeOf(type), "type $type")
    }

    @Test
    fun lteWithTheNrOverrideIsNonStandalone() {
        val nrOverrides = listOf(
            FrameworkOverrideType.NR_NSA,
            FrameworkOverrideType.NR_NSA_MMWAVE,
            FrameworkOverrideType.NR_ADVANCED,
        )
        for (override in nrOverrides) {
            assertEquals(NetType.NET_TYPE_NR_NSA, netTypeOf(FrameworkNetworkType.LTE, override))
        }
        assertEquals(NetType.NET_TYPE_LTE, netTypeOf(FrameworkNetworkType.LTE, FrameworkOverrideType.LTE_CA))
        assertEquals(NetType.NET_TYPE_LTE, netTypeOf(FrameworkNetworkType.LTE, FrameworkOverrideType.LTE_ADVANCED_PRO))
        // The override applies to LTE only.
        assertEquals(NetType.NET_TYPE_UMTS, netTypeOf(FrameworkNetworkType.HSPA, FrameworkOverrideType.NR_NSA))
    }

    @Test
    fun noServiceGivesNoneWhateverTheType() {
        assertEquals(NetType.NET_TYPE_NONE, netTypeOf(FrameworkNetworkType.LTE, noService = true))
        assertEquals(NetType.NET_TYPE_NONE, netTypeOf(FrameworkNetworkType.UNKNOWN, noService = true))
    }

    @Test
    fun serviceStatesMapToRegistrationStates() {
        assertEquals(RegistrationState.State.STATE_REGISTERED_HOME, registrationStateOf(serviceState().state))
        assertEquals(
            RegistrationState.State.STATE_REGISTERED_ROAMING,
            registrationStateOf(serviceState(roaming = true).state),
        )
        assertEquals(
            RegistrationState.State.STATE_EMERGENCY_ONLY,
            registrationStateOf(serviceState(state = FrameworkServiceState.EMERGENCY_ONLY).state),
        )
        assertEquals(RegistrationState.State.STATE_NO_SERVICE, registrationStateOf(noService().state))
        assertEquals(
            RegistrationState.State.STATE_SEARCHING,
            registrationStateOf(serviceState(state = FrameworkServiceState.OUT_OF_SERVICE, searching = true).state),
        )
        assertEquals(RegistrationState.State.STATE_DEREGISTERED, registrationStateOf(airplaneMode().state))
    }

    @Test
    fun emergencyServiceWithoutRegistrationIsEmergencyOnly() {
        val outOfService = serviceState(state = FrameworkServiceState.OUT_OF_SERVICE, emergencyAvailable = true)
        val searching = serviceState(
            state = FrameworkServiceState.OUT_OF_SERVICE,
            searching = true,
            emergencyAvailable = true,
        )

        assertEquals(RegistrationState.State.STATE_EMERGENCY_ONLY, registrationStateOf(outOfService.state))
        assertEquals(RegistrationState.State.STATE_EMERGENCY_ONLY, registrationStateOf(searching.state))
        // The flag never changes a state with service or with the radio off.
        assertEquals(
            RegistrationState.State.STATE_REGISTERED_HOME,
            registrationStateOf(serviceState(emergencyAvailable = true).state),
        )
        assertEquals(
            RegistrationState.State.STATE_DEREGISTERED,
            registrationStateOf(serviceState(state = FrameworkServiceState.POWER_OFF, emergencyAvailable = true).state),
        )
    }

    @Test
    fun unknownServiceStateIsNeitherRegisteredNorDisconnected() {
        val state = registrationStateOf(serviceState(state = 42).state)

        assertEquals(RegistrationState.State.STATE_UNSPECIFIED, state)
        assertFalse(state.isRegistered())
        assertFalse(state.isDisconnected())
    }

    @Test
    fun disconnectedStatesAreTheOnesWithoutNormalService() {
        assertTrue(RegistrationState.State.STATE_NO_SERVICE.isDisconnected())
        assertTrue(RegistrationState.State.STATE_SEARCHING.isDisconnected())
        assertTrue(RegistrationState.State.STATE_EMERGENCY_ONLY.isDisconnected())
        assertTrue(RegistrationState.State.STATE_DEREGISTERED.isDisconnected())
        assertFalse(RegistrationState.State.STATE_REGISTERED_HOME.isDisconnected())
        assertTrue(RegistrationState.State.STATE_REGISTERED_ROAMING.isRegistered())
    }

    @Test
    fun operatorNumericSplitsIntoMccAndMnc() {
        assertEquals(Plmn("001", "01"), plmnOfNumeric("00101"))
        assertEquals(Plmn("001", "001"), plmnOfNumeric("001001"))
    }

    @Test
    fun malformedOperatorNumericGivesNoPlmn() {
        for (text in listOf(null, "", "0010", "0010012", "00a01", " 00101", "00101 ")) {
            assertNull(plmnOfNumeric(text), "numeric '$text'")
        }
    }

    @Test
    fun plmnNeedsValidCodes() {
        assertEquals(Plmn("001", "01"), plmnOf("001", "01"))
        assertNull(plmnOf("001", ""))
        assertNull(plmnOf("1", "01"))
        assertNull(plmnOf(null, null))
    }
}
