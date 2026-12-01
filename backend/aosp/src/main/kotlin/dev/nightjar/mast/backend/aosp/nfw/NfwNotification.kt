package dev.nightjar.mast.backend.aosp.nfw

/**
 * One non-framework location delivery, as the GNSS visibility control reports it. The integer
 * fields use the values of the Android GNSS visibility control interface.
 *
 * @property proxyAppPackage The package that the framework names for the delivery, or null.
 * @property protocolStack The protocol stack: [PROTOCOL_CTRL_PLANE], [PROTOCOL_SUPL],
 *   [PROTOCOL_IMS], [PROTOCOL_SIM] or [PROTOCOL_OTHER].
 * @property otherProtocolStackName The protocol name when [protocolStack] is [PROTOCOL_OTHER].
 * @property requestor The requestor class: [REQUESTOR_CARRIER], [REQUESTOR_OEM], a chipset
 *   vendor, [REQUESTOR_AUTOMOBILE_CLIENT] or [REQUESTOR_OTHER].
 * @property requestorId The requestor identity as reported. It can hold a phone number, so the
 *   collector only publishes it masked and hashed.
 * @property responseType [RESPONSE_REJECTED], [RESPONSE_ACCEPTED_NO_LOCATION] or
 *   [RESPONSE_ACCEPTED_LOCATION_PROVIDED].
 * @property inEmergencyMode True when the phone was in an emergency session.
 * @property cachedLocation True when the delivered location came from the cache.
 * @property elapsedNanos The elapsed-realtime time at which the source received the delivery.
 */
public data class NfwNotification(
    val proxyAppPackage: String?,
    val protocolStack: Int,
    val otherProtocolStackName: String?,
    val requestor: Int,
    val requestorId: String?,
    val responseType: Int,
    val inEmergencyMode: Boolean,
    val cachedLocation: Boolean,
    val elapsedNanos: Long,
) {
    public companion object {
        public const val PROTOCOL_CTRL_PLANE: Int = 0
        public const val PROTOCOL_SUPL: Int = 1
        public const val PROTOCOL_IMS: Int = 10
        public const val PROTOCOL_SIM: Int = 11
        public const val PROTOCOL_OTHER: Int = 100

        public const val REQUESTOR_CARRIER: Int = 0
        public const val REQUESTOR_OEM: Int = 10
        public const val REQUESTOR_MODEM_CHIPSET_VENDOR: Int = 11
        public const val REQUESTOR_GNSS_CHIPSET_VENDOR: Int = 12
        public const val REQUESTOR_OTHER_CHIPSET_VENDOR: Int = 13
        public const val REQUESTOR_AUTOMOBILE_CLIENT: Int = 20
        public const val REQUESTOR_OTHER: Int = 100

        public const val RESPONSE_REJECTED: Int = 0
        public const val RESPONSE_ACCEPTED_NO_LOCATION: Int = 1
        public const val RESPONSE_ACCEPTED_LOCATION_PROVIDED: Int = 2
    }
}
