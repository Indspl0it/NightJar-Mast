package dev.nightjar.mast.backend.iradio3.observe

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import nightjar.contract.v1.CipherAlg
import nightjar.contract.v1.IdentityRequested
import nightjar.contract.v1.IdentityType
import nightjar.contract.v1.IntegrityAlg
import nightjar.contract.v1.Layer
import nightjar.contract.v1.NetType
import nightjar.contract.v1.SecurityModeObserved
import nightjar.contract.v1.SecurityState

/**
 * One transparency report of the radio interface 3.0, with the framework values as they are.
 *
 * Reports never carry the PLMN or the disclosed identifier: the event source drops both before it
 * builds a report.
 */
public sealed interface Hal3Report {
    /** The subscription of the report, or null when unknown. */
    public val subscriptionId: Int?

    /** The elapsed-realtime time of the report in nanoseconds. */
    public val elapsedNanos: Long

    /** The wall-clock time of the report in milliseconds. */
    public val wallMs: Long
}

/**
 * A security algorithm update: the algorithms of one connection.
 *
 * @property connectionEvent The framework connection event constant.
 * @property encryption The framework security algorithm constant of the ciphering.
 * @property integrity The framework security algorithm constant of the integrity protection.
 * @property unprotectedEmergency True for an emergency connection without protection.
 */
public data class SecurityAlgorithmReport(
    override val subscriptionId: Int?,
    override val elapsedNanos: Long,
    override val wallMs: Long,
    val connectionEvent: Int,
    val encryption: Int,
    val integrity: Int,
    val unprotectedEmergency: Boolean,
) : Hal3Report

/**
 * A cellular identifier disclosure: the phone sent a permanent identifier without protection.
 *
 * @property identifier The framework constant of the identifier kind (IMSI, IMEI, SUCI).
 * @property protocolMessage The framework constant of the NAS message that carried it.
 * @property emergency True when the disclosure was part of an emergency procedure.
 */
public data class IdentifierDisclosureReport(
    override val subscriptionId: Int?,
    override val elapsedNanos: Long,
    override val wallMs: Long,
    val identifier: Int,
    val protocolMessage: Int,
    val emergency: Boolean,
) : Hal3Report

/** Delivers the transparency reports of the modem. */
public interface Hal3EventSource {
    /**
     * True when this source can deliver the reports on this phone, false when no route exists
     * without the LSPosed hook, null when unknown.
     */
    public suspend fun canDeliver(): Boolean?

    /** The reports. Cold: the collection registers the listeners and its cancellation removes them. */
    public fun reports(): Flow<Hal3Report>

    /**
     * Emits when something changed that can fix a failed [reports] flow, for example the link to
     * the reader comes back. The provider starts the reports again after each element. Never
     * emits by timer. The default never emits.
     */
    public fun restartSignal(): Flow<Unit> = kotlinx.coroutines.flow.emptyFlow()
}

/**
 * The event source of the app without hooks.
 *
 * The framework gives these reports to apps through two telephony callback listeners that are
 * system APIs. They need the privileged phone-state permission and compile-time stubs that this
 * module does not have, and the radio log fallback needs root commands, which the app does not
 * run. So this source reports that no route exists, and the LSPosed hook supplies the reports.
 * The modem also sends them only after the transparency preferences are on, and the app never
 * turns them on.
 */
public class NoRouteHal3EventSource : Hal3EventSource {
    override suspend fun canDeliver(): Boolean = false

    override fun reports(): Flow<Hal3Report> = emptyFlow()
}

/**
 * Translates transparency reports into event bodies. A report that the contract cannot express
 * (an IMS connection, an unknown connection event) gives null and the provider counts it.
 */
public object Hal3EventMapper {

    /** The body for [report], or null when the contract has no form for its connection. */
    public fun securityMode(report: SecurityAlgorithmReport): SecurityModeObserved? {
        val (layer, netType, csDomain) = connectionOf(report.connectionEvent) ?: return null
        val gsm = layer == Layer.LAYER_GSM_RR || layer == Layer.LAYER_GPRS_LLC
        val cipher = cipherOf(report.encryption)
        return SecurityModeObserved(
            layer = layer,
            net_type = netType,
            enc_alg = cipher,
            int_alg = integrityOf(report.integrity, gsm),
            ciphering_on = if (gsm) gsmCipheringOn(cipher) else null,
            cs_domain = csDomain,
            // The update reports the algorithms that the connection uses now.
            accepted = true,
            emergency_bearer = report.unprotectedEmergency,
        )
    }

    /** The body for [report]. A disclosure is a permanent identifier sent without protection. */
    public fun identityRequest(report: IdentifierDisclosureReport): IdentityRequested = IdentityRequested(
        identity_type = identityTypeOf(report.identifier),
        protected_ = false,
        security_state = SecurityState.SECURITY_STATE_NONE,
        net_type = netTypeOfMessage(report.protocolMessage),
        layer = Layer.LAYER_NAS,
        procedure_context = procedureOf(report.protocolMessage),
        responded = true,
    )

    private data class Connection(val layer: Layer, val netType: NetType, val csDomain: Boolean)

    /**
     * Layer and network type of a connection event. 5G access-stratum signalling can belong to a
     * non-standalone connection, so its network type stays unknown.
     */
    private fun connectionOf(event: Int): Connection? = when (event) {
        CONNECTION_CS_SIGNALLING_GSM -> Connection(Layer.LAYER_GSM_RR, NetType.NET_TYPE_GSM, csDomain = true)
        CONNECTION_PS_SIGNALLING_GPRS -> Connection(Layer.LAYER_GPRS_LLC, NetType.NET_TYPE_GSM, csDomain = false)
        CONNECTION_CS_SIGNALLING_3G -> Connection(Layer.LAYER_AS, NetType.NET_TYPE_UMTS, csDomain = true)
        CONNECTION_PS_SIGNALLING_3G -> Connection(Layer.LAYER_AS, NetType.NET_TYPE_UMTS, csDomain = false)
        CONNECTION_NAS_SIGNALLING_LTE -> Connection(Layer.LAYER_NAS, NetType.NET_TYPE_LTE, csDomain = false)
        CONNECTION_AS_SIGNALLING_LTE -> Connection(Layer.LAYER_AS, NetType.NET_TYPE_LTE, csDomain = false)
        CONNECTION_NAS_SIGNALLING_5G -> Connection(Layer.LAYER_NAS, NetType.NET_TYPE_NR_SA, csDomain = false)
        CONNECTION_AS_SIGNALLING_5G -> Connection(Layer.LAYER_AS, NetType.NET_TYPE_UNSPECIFIED, csDomain = false)
        else -> null
    }

    private fun cipherOf(algorithm: Int): CipherAlg = when (algorithm) {
        0 -> CipherAlg.CIPHER_ALG_A5_0
        1 -> CipherAlg.CIPHER_ALG_A5_1
        2 -> CipherAlg.CIPHER_ALG_A5_2
        3 -> CipherAlg.CIPHER_ALG_A5_3
        4 -> CipherAlg.CIPHER_ALG_A5_4
        14 -> CipherAlg.CIPHER_ALG_GEA0
        15 -> CipherAlg.CIPHER_ALG_GEA1
        16 -> CipherAlg.CIPHER_ALG_GEA2
        17 -> CipherAlg.CIPHER_ALG_GEA3
        18 -> CipherAlg.CIPHER_ALG_GEA4
        19 -> CipherAlg.CIPHER_ALG_GEA5
        29 -> CipherAlg.CIPHER_ALG_UEA0
        30 -> CipherAlg.CIPHER_ALG_UEA1
        31 -> CipherAlg.CIPHER_ALG_UEA2
        41 -> CipherAlg.CIPHER_ALG_EEA0
        42 -> CipherAlg.CIPHER_ALG_EEA1
        43 -> CipherAlg.CIPHER_ALG_EEA2
        44 -> CipherAlg.CIPHER_ALG_EEA3
        55 -> CipherAlg.CIPHER_ALG_NEA0
        56 -> CipherAlg.CIPHER_ALG_NEA1
        57 -> CipherAlg.CIPHER_ALG_NEA2
        58 -> CipherAlg.CIPHER_ALG_NEA3
        else -> CipherAlg.CIPHER_ALG_UNSPECIFIED
    }

    /**
     * The framework reports integrity with the same constants as ciphering: the EEA, NEA and UEA
     * values stand for EIA, NIA and UIA. GSM and GPRS have no integrity protection. UEA0 has no
     * integrity counterpart in the contract, so it stays unknown.
     */
    private fun integrityOf(algorithm: Int, gsm: Boolean): IntegrityAlg = when {
        gsm -> IntegrityAlg.INTEGRITY_ALG_NOT_SIGNALLED
        else -> when (algorithm) {
            30 -> IntegrityAlg.INTEGRITY_ALG_UIA1
            31 -> IntegrityAlg.INTEGRITY_ALG_UIA2
            41 -> IntegrityAlg.INTEGRITY_ALG_EIA0
            42 -> IntegrityAlg.INTEGRITY_ALG_EIA1
            43 -> IntegrityAlg.INTEGRITY_ALG_EIA2
            44 -> IntegrityAlg.INTEGRITY_ALG_EIA3
            55 -> IntegrityAlg.INTEGRITY_ALG_NIA0
            56 -> IntegrityAlg.INTEGRITY_ALG_NIA1
            57 -> IntegrityAlg.INTEGRITY_ALG_NIA2
            58 -> IntegrityAlg.INTEGRITY_ALG_NIA3
            else -> IntegrityAlg.INTEGRITY_ALG_UNSPECIFIED
        }
    }

    /** On 2G, A5/0 and GEA0 mean no ciphering. An unknown algorithm leaves the value unset. */
    private fun gsmCipheringOn(cipher: CipherAlg): Boolean? = when (cipher) {
        CipherAlg.CIPHER_ALG_UNSPECIFIED -> null
        CipherAlg.CIPHER_ALG_A5_0, CipherAlg.CIPHER_ALG_GEA0 -> false
        else -> true
    }

    private fun identityTypeOf(identifier: Int): IdentityType = when (identifier) {
        1 -> IdentityType.IDENTITY_TYPE_IMSI
        2 -> IdentityType.IDENTITY_TYPE_IMEI
        3 -> IdentityType.IDENTITY_TYPE_SUCI
        else -> IdentityType.IDENTITY_TYPE_UNSPECIFIED
    }

    private fun procedureOf(message: Int): IdentityRequested.ProcedureContext = when (message) {
        MESSAGE_ATTACH_REQUEST -> IdentityRequested.ProcedureContext.PROCEDURE_CONTEXT_ATTACH
        MESSAGE_REGISTRATION_REQUEST -> IdentityRequested.ProcedureContext.PROCEDURE_CONTEXT_REGISTRATION
        MESSAGE_TRACKING_AREA_UPDATE_REQUEST -> IdentityRequested.ProcedureContext.PROCEDURE_CONTEXT_TAU
        MESSAGE_LOCATION_UPDATE_REQUEST -> IdentityRequested.ProcedureContext.PROCEDURE_CONTEXT_LAU
        MESSAGE_DETACH_REQUEST,
        MESSAGE_DEREGISTRATION_REQUEST,
        MESSAGE_IMSI_DETACH_INDICATION,
        -> IdentityRequested.ProcedureContext.PROCEDURE_CONTEXT_DETACHED
        else -> IdentityRequested.ProcedureContext.PROCEDURE_CONTEXT_UNSPECIFIED
    }

    /** 4G messages give LTE, 5G messages give 5G standalone. Other messages leave it unknown. */
    private fun netTypeOfMessage(message: Int): NetType = when (message) {
        MESSAGE_ATTACH_REQUEST, MESSAGE_DETACH_REQUEST, MESSAGE_TRACKING_AREA_UPDATE_REQUEST -> NetType.NET_TYPE_LTE
        MESSAGE_REGISTRATION_REQUEST, MESSAGE_DEREGISTRATION_REQUEST -> NetType.NET_TYPE_NR_SA
        else -> NetType.NET_TYPE_UNSPECIFIED
    }

    // Framework connection event constants.
    private const val CONNECTION_CS_SIGNALLING_GSM = 0
    private const val CONNECTION_PS_SIGNALLING_GPRS = 1
    private const val CONNECTION_CS_SIGNALLING_3G = 2
    private const val CONNECTION_PS_SIGNALLING_3G = 3
    private const val CONNECTION_NAS_SIGNALLING_LTE = 4
    private const val CONNECTION_AS_SIGNALLING_LTE = 5
    private const val CONNECTION_NAS_SIGNALLING_5G = 10
    private const val CONNECTION_AS_SIGNALLING_5G = 11

    // Framework NAS protocol message constants.
    private const val MESSAGE_ATTACH_REQUEST = 1
    private const val MESSAGE_DETACH_REQUEST = 3
    private const val MESSAGE_TRACKING_AREA_UPDATE_REQUEST = 4
    private const val MESSAGE_LOCATION_UPDATE_REQUEST = 5
    private const val MESSAGE_REGISTRATION_REQUEST = 7
    private const val MESSAGE_DEREGISTRATION_REQUEST = 8
    private const val MESSAGE_IMSI_DETACH_INDICATION = 11
}
