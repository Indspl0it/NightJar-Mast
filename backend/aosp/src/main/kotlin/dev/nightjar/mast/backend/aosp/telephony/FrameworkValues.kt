package dev.nightjar.mast.backend.aosp.telephony

import dev.nightjar.mast.dal.api.model.Plmn
import nightjar.contract.v1.NetType
import nightjar.contract.v1.RegistrationState

// Translations of framework integer codes into contract values. The framework values are
// stable public constants; they are repeated here so that this code runs in unit tests without
// the framework. Every code that is not listed gives the unknown value, never a default type.

/** `TelephonyManager.NETWORK_TYPE_*` values. */
internal object FrameworkNetworkType {
    const val UNKNOWN: Int = 0
    const val GPRS: Int = 1
    const val EDGE: Int = 2
    const val UMTS: Int = 3
    const val CDMA: Int = 4
    const val EVDO_0: Int = 5
    const val EVDO_A: Int = 6
    const val ONE_X_RTT: Int = 7
    const val HSDPA: Int = 8
    const val HSUPA: Int = 9
    const val HSPA: Int = 10
    const val IDEN: Int = 11
    const val EVDO_B: Int = 12
    const val LTE: Int = 13
    const val EHRPD: Int = 14
    const val HSPAP: Int = 15
    const val GSM: Int = 16
    const val TD_SCDMA: Int = 17
    const val IWLAN: Int = 18
    const val LTE_CA: Int = 19
    const val NR: Int = 20
}

/** `TelephonyDisplayInfo.OVERRIDE_NETWORK_TYPE_*` values. */
internal object FrameworkOverrideType {
    const val NONE: Int = 0
    const val LTE_CA: Int = 1
    const val LTE_ADVANCED_PRO: Int = 2
    const val NR_NSA: Int = 3
    const val NR_NSA_MMWAVE: Int = 4
    const val NR_ADVANCED: Int = 5
}

/** `ServiceState.STATE_*` values. */
internal object FrameworkServiceState {
    const val IN_SERVICE: Int = 0
    const val OUT_OF_SERVICE: Int = 1
    const val EMERGENCY_ONLY: Int = 2
    const val POWER_OFF: Int = 3
}

/**
 * Returns the contract network type for a framework network type and display override.
 *
 * [noService] is true when the framework says the domain has no service. Then the result is
 * [NetType.NET_TYPE_NONE] whatever [networkType] says. A framework type of 0 (unknown) with
 * service, or with an unknown service state, gives [NetType.NET_TYPE_UNSPECIFIED].
 *
 * CDMA and EV-DO types give [NetType.NET_TYPE_UNSPECIFIED]: the contract has no CDMA type, and
 * calling them GSM or UMTS would be false.
 */
internal fun netTypeOf(
    networkType: Int,
    overrideNetworkType: Int = FrameworkOverrideType.NONE,
    noService: Boolean = false,
): NetType {
    if (noService) return NetType.NET_TYPE_NONE
    return when (networkType) {
        FrameworkNetworkType.GPRS, FrameworkNetworkType.EDGE, FrameworkNetworkType.GSM -> NetType.NET_TYPE_GSM
        FrameworkNetworkType.UMTS, FrameworkNetworkType.HSDPA, FrameworkNetworkType.HSUPA,
        FrameworkNetworkType.HSPA, FrameworkNetworkType.HSPAP, FrameworkNetworkType.TD_SCDMA,
        -> NetType.NET_TYPE_UMTS
        FrameworkNetworkType.LTE, FrameworkNetworkType.LTE_CA -> when (overrideNetworkType) {
            FrameworkOverrideType.NR_NSA, FrameworkOverrideType.NR_NSA_MMWAVE, FrameworkOverrideType.NR_ADVANCED,
            -> NetType.NET_TYPE_NR_NSA
            else -> NetType.NET_TYPE_LTE
        }
        FrameworkNetworkType.NR -> NetType.NET_TYPE_NR_SA
        FrameworkNetworkType.IWLAN -> NetType.NET_TYPE_IWLAN
        else -> NetType.NET_TYPE_UNSPECIFIED
    }
}

/**
 * Returns the registration state for a framework service state.
 *
 * Power off (airplane mode or radio off) gives deregistered. Out of service gives emergency only
 * when a cellular registration record offers the emergency service while no record is
 * registered (recent releases report emergency-only service this way, not through the
 * emergency-only state). Else out of service gives searching while the modem searches, and no
 * service otherwise. A framework state that is not known gives the unknown value, never a
 * registered state.
 */
internal fun registrationStateOf(service: RawServiceState): RegistrationState.State = when (service.state) {
    FrameworkServiceState.IN_SERVICE -> if (service.roaming) {
        RegistrationState.State.STATE_REGISTERED_ROAMING
    } else {
        RegistrationState.State.STATE_REGISTERED_HOME
    }
    FrameworkServiceState.EMERGENCY_ONLY -> RegistrationState.State.STATE_EMERGENCY_ONLY
    FrameworkServiceState.OUT_OF_SERVICE -> when {
        service.emergencyAvailable -> RegistrationState.State.STATE_EMERGENCY_ONLY
        service.searching -> RegistrationState.State.STATE_SEARCHING
        else -> RegistrationState.State.STATE_NO_SERVICE
    }
    FrameworkServiceState.POWER_OFF -> RegistrationState.State.STATE_DEREGISTERED
    else -> RegistrationState.State.STATE_UNSPECIFIED
}

/** True for a state in which the SIM has no normal service. The unknown state is not one. */
internal fun RegistrationState.State.isDisconnected(): Boolean = when (this) {
    RegistrationState.State.STATE_SEARCHING,
    RegistrationState.State.STATE_DENIED,
    RegistrationState.State.STATE_LIMITED_SERVICE,
    RegistrationState.State.STATE_EMERGENCY_ONLY,
    RegistrationState.State.STATE_NO_SERVICE,
    RegistrationState.State.STATE_DEREGISTERED,
    RegistrationState.State.STATE_DISCONNECTED,
    -> true
    else -> false
}

/** True for a state with normal service. */
internal fun RegistrationState.State.isRegistered(): Boolean =
    this == RegistrationState.State.STATE_REGISTERED_HOME || this == RegistrationState.State.STATE_REGISTERED_ROAMING

private val MCC_TEXT: Regex = Regex("[0-9]{3}")
private val MNC_TEXT: Regex = Regex("[0-9]{2,3}")
private val NUMERIC_TEXT: Regex = Regex("[0-9]{5,6}")

/** Returns the PLMN, or null when [mcc] or [mnc] is absent or not a valid code. */
internal fun plmnOf(mcc: String?, mnc: String?): Plmn? {
    if (mcc == null || mnc == null) return null
    if (!MCC_TEXT.matches(mcc) || !MNC_TEXT.matches(mnc)) return null
    return Plmn(mcc, mnc)
}

/**
 * Returns the PLMN of a framework operator numeric (`ServiceState.getOperatorNumeric()`): the
 * first 3 digits are the MCC and the rest (2 or 3 digits) the MNC. Null for anything else.
 */
internal fun plmnOfNumeric(numeric: String?): Plmn? {
    if (numeric == null || !NUMERIC_TEXT.matches(numeric)) return null
    return plmnOf(numeric.substring(0, MCC_LENGTH), numeric.substring(MCC_LENGTH))
}

private const val MCC_LENGTH: Int = 3
