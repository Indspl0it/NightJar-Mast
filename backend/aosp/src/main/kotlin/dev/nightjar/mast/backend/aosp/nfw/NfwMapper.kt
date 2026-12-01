package dev.nightjar.mast.backend.aosp.nfw

import nightjar.contract.v1.IdHash
import nightjar.contract.v1.LocationRequest
import okio.ByteString.Companion.decodeHex
import java.security.GeneralSecurityException

/**
 * Keyed hash of a location requestor with the per-install secret.
 *
 * The app binds this to the store identifier hasher, so that one secret keys every identifier
 * hash. The result is HMAC-SHA256 in hex, cut to 32 characters (16 bytes). The hasher may throw
 * while the secret is not available. The collector then sends the event without a hash and never
 * falls back to the raw value.
 */
public fun interface RequestorHasher {
    /** Returns the hex hash of [requestor]. */
    public fun requestorHash(requestor: String): String
}

/**
 * Translates a non-framework location delivery into the `LocationRequest` body.
 *
 * The raw requestor identity never leaves this class: the body carries it only masked (last 4
 * digits) and as a keyed hash.
 */
public class NfwMapper(private val hasher: RequestorHasher) {

    /** Returns the body for [notification]. */
    public fun map(notification: NfwNotification): LocationRequest {
        val requestorText = notification.requestorId?.trim().takeUnless { it.isNullOrEmpty() }
            ?: notification.proxyAppPackage?.trim().orEmpty()
        val provided = notification.responseType == NfwNotification.RESPONSE_ACCEPTED_LOCATION_PROVIDED
        return LocationRequest(
            protocol = protocolOf(notification.protocolStack),
            requestor_type = requestorTypeOf(notification),
            requestor_masked = maskDigits(requestorText),
            emergency = notification.inEmergencyMode,
            responded = provided,
            // A framework delivery report carries no network security state.
            pre_security = false,
            in_emergency_mode = notification.inEmergencyMode,
            location_granularity = if (provided) {
                LocationRequest.LocationGranularity.LOCATION_GRANULARITY_GNSS
            } else {
                LocationRequest.LocationGranularity.LOCATION_GRANULARITY_NONE
            },
            requestor_hash = hashOf(requestorText),
        )
    }

    /**
     * Returns the hash of [requestor], or null when [requestor] is blank, the hasher fails, or the
     * hasher returns something that is not a 32-character hex hash. A hasher failure never ends
     * the event flow.
     */
    private fun hashOf(requestor: String): IdHash? {
        if (requestor.isEmpty()) return null
        val hex = try {
            hasher.requestorHash(requestor)
        } catch (e: GeneralSecurityException) {
            return null
        } catch (e: RuntimeException) {
            // The secret is not available yet, or another hasher failure: no hash, never the raw value.
            return null
        }
        if (hex.length != HASH_HEX_LENGTH) return null
        val lower = hex.lowercase()
        if (!lower.all { it in '0'..'9' || it in 'a'..'f' }) return null
        return IdHash(value_ = lower.decodeHex())
    }

    private fun protocolOf(stack: Int): LocationRequest.Protocol = when (stack) {
        NfwNotification.PROTOCOL_CTRL_PLANE -> LocationRequest.Protocol.PROTOCOL_CP_OTHER
        // A delivery outside the framework over SUPL starts in the network.
        NfwNotification.PROTOCOL_SUPL -> LocationRequest.Protocol.PROTOCOL_SUPL_NI
        else -> LocationRequest.Protocol.PROTOCOL_NFW_UNSPECIFIED
    }

    private fun requestorTypeOf(notification: NfwNotification): LocationRequest.RequestorType = when {
        notification.requestor == NfwNotification.REQUESTOR_CARRIER ->
            LocationRequest.RequestorType.REQUESTOR_TYPE_CARRIER
        notification.requestor in OEM_REQUESTORS -> LocationRequest.RequestorType.REQUESTOR_TYPE_OEM
        else -> LocationRequest.RequestorType.REQUESTOR_TYPE_UNSPECIFIED
    }

    private companion object {
        const val HASH_HEX_LENGTH: Int = 32

        val OEM_REQUESTORS: Set<Int> = setOf(
            NfwNotification.REQUESTOR_OEM,
            NfwNotification.REQUESTOR_MODEM_CHIPSET_VENDOR,
            NfwNotification.REQUESTOR_GNSS_CHIPSET_VENDOR,
            NfwNotification.REQUESTOR_OTHER_CHIPSET_VENDOR,
            NfwNotification.REQUESTOR_AUTOMOBILE_CLIENT,
        )
    }
}
