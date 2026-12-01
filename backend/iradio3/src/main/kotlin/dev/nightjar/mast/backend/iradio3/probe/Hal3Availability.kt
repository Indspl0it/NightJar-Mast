package dev.nightjar.mast.backend.iradio3.probe

import dev.nightjar.mast.dal.api.capability.Availability
import dev.nightjar.mast.dal.api.capability.AvailabilityConfidence
import dev.nightjar.mast.dal.api.capability.AvailabilityStatus
import dev.nightjar.mast.dal.api.capability.CapabilityCatalog
import dev.nightjar.mast.dal.api.capability.CapabilityId
import dev.nightjar.mast.dal.api.capability.CapabilityReasons
import dev.nightjar.mast.dal.api.capability.InstallLevel

/** The capabilities of the radio interface 3.0 backend. */
public object Hal3Capabilities {
    /** Security algorithm updates from the modem. */
    public val SECURITY_ALGORITHMS: CapabilityId = CapabilityId("obs.hal3.security_algorithms")

    /** Cellular identifier disclosures from the modem. */
    public val IDENTIFIER_DISCLOSURE: CapabilityId = CapabilityId("obs.hal3.identifier_disclosure")

    /** Refuse null ciphering and null integrity (a radio write, for the radio-policy action). */
    public val REQUIRE_CIPHER: CapabilityId = CapabilityId("ctl.cipher.require")

    /** Turn 5G standalone (N1) mode on or off (a radio write, for the radio-policy action). */
    public val N1_MODE: CapabilityId = CapabilityId("ctl.n1.mode")

    /** The observation capabilities, each with the getter that tells whether its reports are on. */
    public val OBSERVATION: Map<CapabilityId, Hal3Api> = linkedMapOf(
        SECURITY_ALGORITHMS to Hal3Api.NULL_CIPHER_NOTIFICATIONS_GET,
        IDENTIFIER_DISCLOSURE to Hal3Api.IDENTIFIER_DISCLOSURE_GET,
    )

    /** The control capabilities, each with the getter of the value that the control changes. */
    public val CONTROL: Map<CapabilityId, Hal3Api> = linkedMapOf(
        REQUIRE_CIPHER to Hal3Api.NULL_CIPHER_AND_INTEGRITY_GET,
        N1_MODE to Hal3Api.N1_MODE_GET,
    )
}

/**
 * The reason for a feature that the OEM or the modem turned off. The capability reasons
 * have no dedicated key for it yet, so the "OEM part absent" reason stands in.
 */
public const val REASON_FEATURE_OFF_BY_PHONE_MAKER: String = CapabilityReasons.OEM_ABSENT

/**
 * The availability of each observation capability.
 *
 * A capability is available only when its getter works (the reports are on) and the event
 * source can deliver the reports ([routeAvailable] true). Without a route the LSPosed hook is the
 * way to get them. [report] null means no probe answered. Unknown never reads as available.
 */
public fun hal3ObservationAvailability(report: Hal3ProbeReport?, routeAvailable: Boolean?): Map<CapabilityId, Availability> =
    Hal3Capabilities.OBSERVATION.mapValues { (capability, getter) ->
        val result = report?.resultOf(getter) ?: return@mapValues notProbed()
        when (result) {
            ApiResult.Works -> when (routeAvailable) {
                true -> probed(capability, AvailabilityStatus.AVAILABLE)
                false -> Availability(
                    status = AvailabilityStatus.NEEDS_INSTALL,
                    reasonKey = CapabilityReasons.NEEDS_LSPOSED,
                    requiredLevel = InstallLevel.L3,
                    confidence = AvailabilityConfidence.PROBED,
                )
                null -> unverified()
            }
            // The reports are off. The app never turns them on, because that is a modem request.
            ApiResult.ReturnsDisabled -> probed(capability, AvailabilityStatus.UNAVAILABLE)
            is ApiResult.Throws -> thrown(capability, result)
            ApiResult.NotCalled -> unverified()
        }
    }

/**
 * The availability of each control capability. The probe never calls a setter, so a control is
 * never available from the probe alone: a getter that answers gives "not verified" with the
 * install level of the control. A getter that throws gives the same reason as an observation.
 */
public fun hal3ControlAvailability(report: Hal3ProbeReport?): Map<CapabilityId, Availability> =
    Hal3Capabilities.CONTROL.mapValues { (capability, getter) ->
        val result = report?.resultOf(getter) ?: return@mapValues notProbed()
        when (result) {
            is ApiResult.Throws -> thrown(capability, result)
            ApiResult.Works, ApiResult.ReturnsDisabled, ApiResult.NotCalled -> Availability(
                status = AvailabilityStatus.UNVERIFIED,
                reasonKey = CapabilityReasons.UNVERIFIED,
                requiredLevel = CapabilityCatalog[capability]?.minInstallLevel,
                confidence = AvailabilityConfidence.INFERRED,
            )
        }
    }

private fun thrown(capability: CapabilityId, result: ApiResult.Throws): Availability = when (result.exceptionClass) {
    Hal3Exceptions.UNSUPPORTED -> Availability(
        status = AvailabilityStatus.UNAVAILABLE,
        reasonKey = REASON_FEATURE_OFF_BY_PHONE_MAKER,
        requiredLevel = null,
        confidence = AvailabilityConfidence.PROBED,
    )
    // The privileged phone-state permission comes with the privileged install of the boot module.
    Hal3Exceptions.SECURITY -> Availability(
        status = AvailabilityStatus.NEEDS_INSTALL,
        reasonKey = CapabilityReasons.NEEDS_BOOT_MODULE,
        requiredLevel = InstallLevel.L2,
        confidence = AvailabilityConfidence.PROBED,
    )
    Hal3Exceptions.NO_SUCH_METHOD -> probed(capability, AvailabilityStatus.UNAVAILABLE)
    else -> unverified()
}

private fun probed(capability: CapabilityId, status: AvailabilityStatus): Availability = Availability(
    status = status,
    reasonKey = CapabilityCatalog.descriptionKeyFor(capability),
    requiredLevel = null,
    confidence = AvailabilityConfidence.PROBED,
)

private fun unverified(): Availability = Availability(
    status = AvailabilityStatus.UNVERIFIED,
    reasonKey = CapabilityReasons.UNVERIFIED,
    requiredLevel = null,
    confidence = AvailabilityConfidence.INFERRED,
)

private fun notProbed(): Availability = Availability(
    status = AvailabilityStatus.UNVERIFIED,
    reasonKey = CapabilityReasons.NOT_PROBED,
    requiredLevel = null,
    confidence = AvailabilityConfidence.INFERRED,
)
