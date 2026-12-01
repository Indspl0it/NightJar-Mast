package dev.nightjar.mast.hook.plugins.aosp.nfw

import nightjar.contract.v1.Confidence
import nightjar.contract.v1.LocationRequest
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.Source
import java.util.concurrent.atomic.AtomicLong

/**
 * One non-framework location notification, as the GNSS HAL reports it to the system server.
 * The byte fields keep the HAL values (see the constants in the companion).
 */
internal data class NfwReport(
    val proxyAppPackage: String?,
    val protocolStack: Int,
    val otherProtocolStackName: String?,
    val requestor: Int,
    val requestorId: String?,
    val responseType: Int,
    val inEmergencyMode: Boolean,
    val isCachedLocation: Boolean,
) {
    companion object {
        const val PROTOCOL_CTRL_PLANE: Int = 0
        const val PROTOCOL_SUPL: Int = 1
        const val PROTOCOL_IMS: Int = 10
        const val PROTOCOL_SIM: Int = 11
        const val PROTOCOL_OTHER: Int = 100

        const val REQUESTOR_CARRIER: Int = 0
        const val REQUESTOR_OEM: Int = 10
        const val REQUESTOR_MODEM_CHIPSET_VENDOR: Int = 11
        const val REQUESTOR_GNSS_CHIPSET_VENDOR: Int = 12
        const val REQUESTOR_OTHER_CHIPSET_VENDOR: Int = 13
        const val REQUESTOR_AUTOMOBILE_CLIENT: Int = 20
        const val REQUESTOR_OTHER: Int = 100

        const val RESPONSE_REJECTED: Int = 0
        const val RESPONSE_ACCEPTED_NO_LOCATION: Int = 1
        const val RESPONSE_ACCEPTED_LOCATION_PROVIDED: Int = 2
    }
}

/**
 * Builds the `LocationRequest` event for an [NfwReport].
 *
 * The raw requestor identity never leaves this class: the event carries it masked (all digits
 * except the last 4 become `*`). The keyed requestor hash stays empty, because the hook process
 * does not hold the per-install secret. The body has no field for the proxy app, the exact
 * response type or the cached-location flag: the proxy app names the requestor when the HAL
 * gives no requestor ID, and "location provided" sets `responded`.
 *
 * Thread-safe.
 */
internal class NfwEvents(
    private val elapsedNanos: () -> Long,
    private val wallMillis: () -> Long,
) {
    private val seq = AtomicLong(0)

    fun event(report: NfwReport): NormalizedEvent {
        val requestorText = report.requestorId?.trim().takeUnless { it.isNullOrEmpty() }
            ?: report.proxyAppPackage?.trim().orEmpty()
        val provided = report.responseType == NfwReport.RESPONSE_ACCEPTED_LOCATION_PROVIDED
        return NormalizedEvent(
            seq = seq.incrementAndGet(),
            ts_elapsed_ns = elapsedNanos().coerceAtLeast(0),
            sim = DEVICE_SIM,
            source = Source.SOURCE_NFW,
            confidence = Confidence.CONFIDENCE_MEDIUM,
            backend = HOOK_BACKEND,
            ts_wall_ms = wallMillis(),
            schema_minor = SCHEMA_MINOR,
            location_request = LocationRequest(
                protocol = protocolOf(report.protocolStack),
                requestor_type = requestorTypeOf(report),
                requestor_masked = maskDigits(requestorText).take(MAX_REQUESTOR),
                emergency = report.inEmergencyMode,
                responded = provided,
                // A framework delivery report carries no network security state.
                pre_security = false,
                in_emergency_mode = report.inEmergencyMode,
                location_granularity = if (provided) {
                    LocationRequest.LocationGranularity.LOCATION_GRANULARITY_GNSS
                } else {
                    LocationRequest.LocationGranularity.LOCATION_GRANULARITY_NONE
                },
                requestor_hash = null,
            ),
        )
    }

    private fun protocolOf(stack: Int): LocationRequest.Protocol = when (stack) {
        NfwReport.PROTOCOL_CTRL_PLANE -> LocationRequest.Protocol.PROTOCOL_CP_OTHER
        // A delivery outside the framework over SUPL starts in the network.
        NfwReport.PROTOCOL_SUPL -> LocationRequest.Protocol.PROTOCOL_SUPL_NI
        else -> LocationRequest.Protocol.PROTOCOL_NFW_UNSPECIFIED
    }

    private fun requestorTypeOf(report: NfwReport): LocationRequest.RequestorType = when {
        report.requestor == NfwReport.REQUESTOR_CARRIER -> LocationRequest.RequestorType.REQUESTOR_TYPE_CARRIER
        report.requestor in OEM_REQUESTORS -> LocationRequest.RequestorType.REQUESTOR_TYPE_OEM
        else -> LocationRequest.RequestorType.REQUESTOR_TYPE_UNSPECIFIED
    }

    internal companion object {
        const val HOOK_BACKEND: String = "hook"
        const val SCHEMA_MINOR: Int = 1
        const val DEVICE_SIM: Int = -1
        const val MAX_REQUESTOR: Int = 128
        private const val KEPT_DIGITS: Int = 4

        val OEM_REQUESTORS: Set<Int> = setOf(
            NfwReport.REQUESTOR_OEM,
            NfwReport.REQUESTOR_MODEM_CHIPSET_VENDOR,
            NfwReport.REQUESTOR_GNSS_CHIPSET_VENDOR,
            NfwReport.REQUESTOR_OTHER_CHIPSET_VENDOR,
            NfwReport.REQUESTOR_AUTOMOBILE_CLIENT,
        )

        /** Replaces every digit of [value] except the last 4 with `*`. Other characters stay. */
        fun maskDigits(value: String): String {
            val digitCount = value.count { it.isDigit() }
            if (digitCount <= KEPT_DIGITS) return value
            var toHide = digitCount - KEPT_DIGITS
            val out = StringBuilder(value.length)
            for (ch in value) {
                if (ch.isDigit() && toHide > 0) {
                    out.append('*')
                    toHide--
                } else {
                    out.append(ch)
                }
            }
            return out.toString()
        }
    }
}
