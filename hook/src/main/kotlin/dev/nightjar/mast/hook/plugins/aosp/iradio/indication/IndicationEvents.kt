package dev.nightjar.mast.hook.plugins.aosp.iradio.indication

import nightjar.contract.v1.CipherAlg
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.IdentityRequested
import nightjar.contract.v1.IdentityType
import nightjar.contract.v1.IntegrityAlg
import nightjar.contract.v1.Layer
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.SecurityModeObserved
import nightjar.contract.v1.SecurityState
import nightjar.contract.v1.Source

/** The fields of one radio HAL `CellularIdentifierDisclosure` indication. No identity value is read. */
data class DisclosureFields(val identifier: Int, val protocolMessage: Int)

/** The fields of one radio HAL `SecurityAlgorithmUpdate` indication. */
data class AlgorithmFields(
    val connectionEvent: Int,
    val encryption: Int,
    val integrity: Int,
    val isUnprotectedEmergency: Boolean,
)

/**
 * Turns the two radio HAL security indications into events.
 *
 * The integer values are the radio HAL enum values, which the framework classes
 * `android.telephony.CellularIdentifierDisclosure` and `android.telephony.SecurityAlgorithmUpdate`
 * copy one to one. A value that this mapper does not know becomes the `_UNSPECIFIED` value, never a
 * value that reads as safe.
 */
object IndicationEvents {
    const val BACKEND: String = "hook"
    const val SCHEMA_MINOR: Int = 1
    const val UNKNOWN_SIM: Int = -1

    /** An `IdentityRequested` event: the phone sent [fields].identifier in a message without protection. */
    fun disclosure(
        fields: DisclosureFields,
        sim: Int,
        seq: Long,
        elapsedNanos: Long,
        wallMillis: Long,
    ): NormalizedEvent =
        base(sim, seq, elapsedNanos, wallMillis).copy(
            identity_requested = IdentityRequested(
                identity_type = identityType(fields.identifier),
                protected_ = false,
                security_state = SecurityState.SECURITY_STATE_NONE,
                net_type = netTypeOf(fields.protocolMessage),
                layer = Layer.LAYER_NAS,
                procedure_context = procedureOf(fields.protocolMessage),
                responded = true,
            ),
        )

    /**
     * A `SecurityModeObserved` event for the algorithms now in use on one connection. Returns null
     * for the IMS connection events (SIP and RTP): they are not a radio security mode, so the
     * cipher detectors must not read them.
     */
    fun algorithms(
        fields: AlgorithmFields,
        sim: Int,
        seq: Long,
        elapsedNanos: Long,
        wallMillis: Long,
    ): NormalizedEvent? {
        val connection = CONNECTIONS[fields.connectionEvent] ?: return null
        val cipher = cipherOf(fields.encryption)
        val integrity = integrityOf(fields.integrity)
        return base(sim, seq, elapsedNanos, wallMillis).copy(
            security_mode_observed = SecurityModeObserved(
                layer = connection.layer,
                net_type = connection.netType,
                enc_alg = cipher,
                int_alg = integrity,
                ciphering_on = if (connection.netType == NetType.NET_TYPE_GSM) gsmCipheringOn(cipher) else null,
                cs_domain = connection.csDomain,
                accepted = true,
                anomaly = anomalyOf(cipher, integrity),
                emergency_bearer = fields.isUnprotectedEmergency,
            ),
        )
    }

    private fun base(sim: Int, seq: Long, elapsedNanos: Long, wallMillis: Long) = NormalizedEvent(
        seq = seq,
        ts_elapsed_ns = elapsedNanos.coerceAtLeast(0),
        sim = if (sim >= 0) sim else UNKNOWN_SIM,
        source = Source.SOURCE_HAL3,
        confidence = Confidence.CONFIDENCE_MEDIUM,
        backend = BACKEND,
        ts_wall_ms = wallMillis,
        schema_minor = SCHEMA_MINOR,
    )

    // ------------------------------------------------------------------ radio HAL values

    /** CellularIdentifier. */
    private const val IDENTIFIER_IMSI = 1
    private const val IDENTIFIER_IMEI = 2
    private const val IDENTIFIER_SUCI = 3

    /** NasProtocolMessage. */
    private const val NAS_ATTACH_REQUEST = 1
    private const val NAS_DETACH_REQUEST = 3
    private const val NAS_TRACKING_AREA_UPDATE_REQUEST = 4
    private const val NAS_LOCATION_UPDATE_REQUEST = 5
    private const val NAS_REGISTRATION_REQUEST = 7
    private const val NAS_DEREGISTRATION_REQUEST = 8
    private const val NAS_CM_REESTABLISHMENT_REQUEST = 9
    private const val NAS_CM_SERVICE_REQUEST = 10
    private const val NAS_IMSI_DETACH_INDICATION = 11

    fun identityType(identifier: Int): IdentityType = when (identifier) {
        IDENTIFIER_IMSI -> IdentityType.IDENTITY_TYPE_IMSI
        IDENTIFIER_IMEI -> IdentityType.IDENTITY_TYPE_IMEI
        IDENTIFIER_SUCI -> IdentityType.IDENTITY_TYPE_SUCI
        else -> IdentityType.IDENTITY_TYPE_UNSPECIFIED
    }

    fun procedureOf(message: Int): IdentityRequested.ProcedureContext = when (message) {
        NAS_ATTACH_REQUEST -> IdentityRequested.ProcedureContext.PROCEDURE_CONTEXT_ATTACH
        NAS_REGISTRATION_REQUEST -> IdentityRequested.ProcedureContext.PROCEDURE_CONTEXT_REGISTRATION
        NAS_TRACKING_AREA_UPDATE_REQUEST -> IdentityRequested.ProcedureContext.PROCEDURE_CONTEXT_TAU
        NAS_LOCATION_UPDATE_REQUEST -> IdentityRequested.ProcedureContext.PROCEDURE_CONTEXT_LAU
        NAS_DETACH_REQUEST, NAS_DEREGISTRATION_REQUEST, NAS_IMSI_DETACH_INDICATION ->
            IdentityRequested.ProcedureContext.PROCEDURE_CONTEXT_DETACHED
        NAS_CM_REESTABLISHMENT_REQUEST, NAS_CM_SERVICE_REQUEST ->
            IdentityRequested.ProcedureContext.PROCEDURE_CONTEXT_CONNECTED
        else -> IdentityRequested.ProcedureContext.PROCEDURE_CONTEXT_UNSPECIFIED
    }

    /** Only messages that exist in one network type give that type. Attach, detach and LAU exist in several. */
    fun netTypeOf(message: Int): NetType = when (message) {
        NAS_TRACKING_AREA_UPDATE_REQUEST -> NetType.NET_TYPE_LTE
        NAS_REGISTRATION_REQUEST, NAS_DEREGISTRATION_REQUEST -> NetType.NET_TYPE_NR_SA
        else -> NetType.NET_TYPE_UNSPECIFIED
    }

    private class Connection(val layer: Layer, val netType: NetType, val csDomain: Boolean)

    /** ConnectionEvent values of radio connections. The IMS values (6 to 9, 12 to 15) are left out. */
    private val CONNECTIONS: Map<Int, Connection> = mapOf(
        0 to Connection(Layer.LAYER_GSM_RR, NetType.NET_TYPE_GSM, csDomain = true),
        1 to Connection(Layer.LAYER_GPRS_LLC, NetType.NET_TYPE_GSM, csDomain = false),
        2 to Connection(Layer.LAYER_AS, NetType.NET_TYPE_UMTS, csDomain = true),
        3 to Connection(Layer.LAYER_AS, NetType.NET_TYPE_UMTS, csDomain = false),
        4 to Connection(Layer.LAYER_NAS, NetType.NET_TYPE_LTE, csDomain = false),
        5 to Connection(Layer.LAYER_AS, NetType.NET_TYPE_LTE, csDomain = false),
        10 to Connection(Layer.LAYER_NAS, NetType.NET_TYPE_NR_SA, csDomain = false),
        11 to Connection(Layer.LAYER_AS, NetType.NET_TYPE_NR_SA, csDomain = false),
    )

    /** SecurityAlgorithm values to cipher algorithms. */
    private val CIPHERS: Map<Int, CipherAlg> = mapOf(
        0 to CipherAlg.CIPHER_ALG_A5_0,
        1 to CipherAlg.CIPHER_ALG_A5_1,
        2 to CipherAlg.CIPHER_ALG_A5_2,
        3 to CipherAlg.CIPHER_ALG_A5_3,
        4 to CipherAlg.CIPHER_ALG_A5_4,
        14 to CipherAlg.CIPHER_ALG_GEA0,
        15 to CipherAlg.CIPHER_ALG_GEA1,
        16 to CipherAlg.CIPHER_ALG_GEA2,
        17 to CipherAlg.CIPHER_ALG_GEA3,
        18 to CipherAlg.CIPHER_ALG_GEA4,
        19 to CipherAlg.CIPHER_ALG_GEA5,
        29 to CipherAlg.CIPHER_ALG_UEA0,
        30 to CipherAlg.CIPHER_ALG_UEA1,
        31 to CipherAlg.CIPHER_ALG_UEA2,
        41 to CipherAlg.CIPHER_ALG_EEA0,
        42 to CipherAlg.CIPHER_ALG_EEA1,
        43 to CipherAlg.CIPHER_ALG_EEA2,
        44 to CipherAlg.CIPHER_ALG_EEA3,
        55 to CipherAlg.CIPHER_ALG_NEA0,
        56 to CipherAlg.CIPHER_ALG_NEA1,
        57 to CipherAlg.CIPHER_ALG_NEA2,
        58 to CipherAlg.CIPHER_ALG_NEA3,
    )

    /**
     * SecurityAlgorithm values in the integrity field. The HAL has no separate integrity enum: it
     * reports EIA as the EEA value with the same number, NIA as NEA, and UIA as UEA.
     */
    private val INTEGRITIES: Map<Int, IntegrityAlg> = mapOf(
        41 to IntegrityAlg.INTEGRITY_ALG_EIA0,
        42 to IntegrityAlg.INTEGRITY_ALG_EIA1,
        43 to IntegrityAlg.INTEGRITY_ALG_EIA2,
        44 to IntegrityAlg.INTEGRITY_ALG_EIA3,
        55 to IntegrityAlg.INTEGRITY_ALG_NIA0,
        56 to IntegrityAlg.INTEGRITY_ALG_NIA1,
        57 to IntegrityAlg.INTEGRITY_ALG_NIA2,
        58 to IntegrityAlg.INTEGRITY_ALG_NIA3,
        30 to IntegrityAlg.INTEGRITY_ALG_UIA1,
        31 to IntegrityAlg.INTEGRITY_ALG_UIA2,
    )

    fun cipherOf(value: Int): CipherAlg = CIPHERS[value] ?: CipherAlg.CIPHER_ALG_UNSPECIFIED

    fun integrityOf(value: Int): IntegrityAlg = INTEGRITIES[value] ?: IntegrityAlg.INTEGRITY_ALG_UNSPECIFIED

    /** 2G ciphering is on for any known algorithm except A5/0 and GEA0. Unknown gives null. */
    private fun gsmCipheringOn(cipher: CipherAlg): Boolean? = when (cipher) {
        CipherAlg.CIPHER_ALG_UNSPECIFIED -> null
        CipherAlg.CIPHER_ALG_A5_0, CipherAlg.CIPHER_ALG_GEA0 -> false
        else -> true
    }

    fun anomalyOf(cipher: CipherAlg, integrity: IntegrityAlg): SecurityModeObserved.Anomaly = when {
        cipher == CipherAlg.CIPHER_ALG_EEA0 && integrity == IntegrityAlg.INTEGRITY_ALG_EIA0 ->
            SecurityModeObserved.Anomaly.ANOMALY_NULL_INT_AND_CIPH
        cipher == CipherAlg.CIPHER_ALG_NEA0 && integrity == IntegrityAlg.INTEGRITY_ALG_NIA0 ->
            SecurityModeObserved.Anomaly.ANOMALY_NULL_INT_AND_CIPH
        cipher == CipherAlg.CIPHER_ALG_A5_2 -> SecurityModeObserved.Anomaly.ANOMALY_INSECURE_A5_2
        // 2G has no integrity algorithm, so only an unknown cipher leaves the result open.
        cipher == CipherAlg.CIPHER_ALG_UNSPECIFIED -> SecurityModeObserved.Anomaly.ANOMALY_UNSPECIFIED
        else -> SecurityModeObserved.Anomaly.ANOMALY_NONE
    }
}
