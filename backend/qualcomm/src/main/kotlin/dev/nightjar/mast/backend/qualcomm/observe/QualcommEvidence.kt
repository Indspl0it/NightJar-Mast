package dev.nightjar.mast.backend.qualcomm.observe

import dev.nightjar.mast.dal.api.capability.CapabilityId
import nightjar.contract.v1.CipherAlg
import nightjar.contract.v1.Health
import nightjar.contract.v1.IdentityType
import nightjar.contract.v1.Layer
import nightjar.contract.v1.LocationRequest
import nightjar.contract.v1.NasProcedureObserved
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RrcEventObserved

/**
 * The detailed capabilities of the Qualcomm backend and the evidence that proves each one.
 *
 * Two kinds of evidence exist:
 * - Event evidence: the bridge delivered an event whose type (and, for NAS and RRC events, whose
 *   procedure or kind) belongs to the capability. The bridge decodes these events from the modem
 *   debug strings that the firmware map of this phone names, so an event proves that the map and
 *   the decoder work for it on this phone. See [capabilitiesOf].
 * - Status evidence: the bridge `Health` frame reports the value. See [statusEvidence].
 *
 * Nothing here names a device, firmware or vendor string: the evidence is the normalized event
 * that the bridge sent.
 */
internal object QualcommEvidence {
    val NAS_IDENTITY_REQUEST: CapabilityId = CapabilityId("obs.nas.identity_request")
    val NAS_IDENTITY_TYPE: CapabilityId = CapabilityId("obs.nas.identity_type")
    val NAS_ATTACH: CapabilityId = CapabilityId("obs.nas.attach")
    val NAS_AUTH: CapabilityId = CapabilityId("obs.nas.auth")
    val NAS_SECURITY_MODE: CapabilityId = CapabilityId("obs.nas.security_mode")
    val NAS_CIPHER_ALG: CapabilityId = CapabilityId("obs.nas.cipher_alg")
    val NAS_REJECT: CapabilityId = CapabilityId("obs.nas.reject")
    val NAS_DETACH: CapabilityId = CapabilityId("obs.nas.detach")
    val NAS_GUTI_REALLOC: CapabilityId = CapabilityId("obs.nas.guti_realloc")
    val NAS_SERVICE_REQUEST: CapabilityId = CapabilityId("obs.nas.service_request")
    val NAS_SOR: CapabilityId = CapabilityId("obs.nas.sor")
    val NAS_NSSAI: CapabilityId = CapabilityId("obs.nas.nssai")
    val NAS_URSP: CapabilityId = CapabilityId("obs.nas.ursp")
    val GSM_CIPHER_STATE: CapabilityId = CapabilityId("obs.gsm.cipher_state")
    val RRC_SECURITY_MODE: CapabilityId = CapabilityId("obs.rrc.security_mode")
    val RRC_REDIRECT: CapabilityId = CapabilityId("obs.rrc.redirect")
    val RRC_UE_CAPABILITY_ENQUIRY: CapabilityId = CapabilityId("obs.rrc.ue_capability_enquiry")
    val RRC_UE_INFO_REQUEST: CapabilityId = CapabilityId("obs.rrc.ue_info_request")
    val RRC_MEASUREMENT_CONFIG: CapabilityId = CapabilityId("obs.rrc.measurement_config")
    val RRC_MDT_CONFIG: CapabilityId = CapabilityId("obs.rrc.mdt_config")
    val RRC_INACTIVE: CapabilityId = CapabilityId("obs.rrc.inactive")
    val RRC_RLF: CapabilityId = CapabilityId("obs.rrc.rlf")
    val RRC_HANDOVER: CapabilityId = CapabilityId("obs.rrc.handover")
    val PAGING_IDENTITY: CapabilityId = CapabilityId("obs.paging.identity")
    val SIB_CONTENT: CapabilityId = CapabilityId("obs.sib.content")
    val SIB_CHANGE_RATE: CapabilityId = CapabilityId("obs.sib.change_rate")
    val LOC_CP_REQUEST: CapabilityId = CapabilityId("obs.loc.cp_request")
    val SIM_FILES: CapabilityId = CapabilityId("obs.sim.files")
    val SIM_SUCI_PROFILE: CapabilityId = CapabilityId("obs.sim.suci_profile")
    val META_UMID: CapabilityId = CapabilityId("obs.meta.umid")
    val MODEM_BUILD: CapabilityId = CapabilityId("obs.modem.build")
    val MODEM_DEVCOREDUMP: CapabilityId = CapabilityId("obs.modem.devcoredump")
    val EGRESS_NFLOG: CapabilityId = CapabilityId("obs.egress.nflog")
    val AUDIT_MODEM_CLIENTS: CapabilityId = CapabilityId("obs.audit.modem_clients")

    /** Proved by the bridge `Health` frame, not by events. */
    val MODEM_REMOTEPROC: CapabilityId = CapabilityId("obs.modem.remoteproc")
    val PIPELINE_HEALTH: CapabilityId = CapabilityId("obs.pipeline.health")
    val RING_BUFFER: CapabilityId = CapabilityId("obs.ringbuffer.recent_events")

    /** Every capability that an event of the bridge can prove. */
    val EVENT_PROVEN: Set<CapabilityId> = linkedSetOf(
        NAS_IDENTITY_REQUEST, NAS_IDENTITY_TYPE, NAS_ATTACH, NAS_AUTH, NAS_SECURITY_MODE, NAS_CIPHER_ALG,
        NAS_REJECT, NAS_DETACH, NAS_GUTI_REALLOC, NAS_SERVICE_REQUEST, NAS_SOR, NAS_NSSAI, NAS_URSP,
        GSM_CIPHER_STATE, RRC_SECURITY_MODE, RRC_REDIRECT, RRC_UE_CAPABILITY_ENQUIRY, RRC_UE_INFO_REQUEST,
        RRC_MEASUREMENT_CONFIG, RRC_MDT_CONFIG, RRC_INACTIVE, RRC_RLF, RRC_HANDOVER, PAGING_IDENTITY,
        SIB_CONTENT, SIB_CHANGE_RATE, LOC_CP_REQUEST, SIM_FILES, SIM_SUCI_PROFILE,
        META_UMID, MODEM_BUILD, MODEM_DEVCOREDUMP, EGRESS_NFLOG, AUDIT_MODEM_CLIENTS,
    )

    /** Every capability that the bridge status frame can prove. */
    val STATUS_PROVEN: Set<CapabilityId> = linkedSetOf(MODEM_REMOTEPROC, PIPELINE_HEALTH, RING_BUFFER)

    /** Every detailed capability of the backend. */
    val ALL: Set<CapabilityId> = LinkedHashSet<CapabilityId>().apply {
        addAll(EVENT_PROVEN)
        addAll(STATUS_PROVEN)
    }

    /**
     * The capabilities that [event] proves. An event of a source other than the modem (the
     * client's own gap markers, for example) proves nothing. An event whose procedure or kind is
     * not known proves only what its type proves alone.
     */
    fun capabilitiesOf(event: NormalizedEvent): Set<CapabilityId> {
        val out = LinkedHashSet<CapabilityId>()
        event.identity_requested?.let { request ->
            out += NAS_IDENTITY_REQUEST
            if (request.identity_type != IdentityType.IDENTITY_TYPE_UNSPECIFIED) out += NAS_IDENTITY_TYPE
        }
        event.security_mode_observed?.let { smc ->
            when (smc.layer) {
                Layer.LAYER_NAS -> {
                    out += NAS_SECURITY_MODE
                    if (smc.enc_alg != CipherAlg.CIPHER_ALG_UNSPECIFIED) out += NAS_CIPHER_ALG
                }
                Layer.LAYER_AS -> out += RRC_SECURITY_MODE
                Layer.LAYER_GSM_RR, Layer.LAYER_GSM_MM, Layer.LAYER_GPRS_LLC -> out += GSM_CIPHER_STATE
                Layer.LAYER_UNSPECIFIED -> Unit
            }
            if (smc.net_type == NetType.NET_TYPE_GSM && smc.ciphering_on != null) out += GSM_CIPHER_STATE
        }
        if (event.reject_received != null) out += NAS_REJECT
        if (event.redirect_observed != null) out += RRC_REDIRECT
        event.paging_observed?.let { page ->
            if (page.id_type != IdentityType.IDENTITY_TYPE_UNSPECIFIED) out += PAGING_IDENTITY
        }
        event.nas_procedure_observed?.let { out += nasCapabilities(it) }
        event.rrc_event_observed?.let { rrc -> rrcCapability(rrc.kind)?.let { out += it } }
        if (event.system_info_observed != null) {
            out += SIB_CONTENT
            out += SIB_CHANGE_RATE
        }
        event.location_request?.let { request ->
            if (request.protocol in CONTROL_PLANE) out += LOC_CP_REQUEST
        }
        if (event.sim_file_changed != null) out += SIM_FILES
        if (event.suci_provisioning != null) out += SIM_SUCI_PROFILE
        event.encrypted_log_meta?.let { meta -> if (meta.umid != null) out += META_UMID }
        if (event.modem_build_info != null) out += MODEM_BUILD
        event.modem_crash?.let { crash -> if (crash.devcoredump) out += MODEM_DEVCOREDUMP }
        if (event.egress_observed != null) out += EGRESS_NFLOG
        if (event.modem_client_seen != null) out += AUDIT_MODEM_CLIENTS
        if (event.nssai_observed != null) out += NAS_NSSAI
        if (event.ursp_updated != null) out += NAS_URSP
        return out
    }

    /**
     * The capabilities that the bridge status proves: a reported modem processor state proves
     * that the bridge watches it, and any status frame proves the bridge health report and its
     * ring buffer of recent events (the frame carries the ring fill level).
     */
    fun statusEvidence(status: Health): Set<CapabilityId> {
        val out = LinkedHashSet<CapabilityId>()
        out += PIPELINE_HEALTH
        out += RING_BUFFER
        if (status.remoteproc_state.isNotBlank()) out += MODEM_REMOTEPROC
        return out
    }

    private fun nasCapabilities(procedure: NasProcedureObserved): Set<CapabilityId> {
        val out = LinkedHashSet<CapabilityId>()
        when (procedure.procedure) {
            NasProcedureObserved.Procedure.PROCEDURE_ATTACH_REQUEST,
            NasProcedureObserved.Procedure.PROCEDURE_ATTACH_ACCEPT,
            NasProcedureObserved.Procedure.PROCEDURE_REGISTRATION_REQUEST,
            NasProcedureObserved.Procedure.PROCEDURE_REGISTRATION_ACCEPT,
            NasProcedureObserved.Procedure.PROCEDURE_TAU_REQUEST,
            NasProcedureObserved.Procedure.PROCEDURE_TAU_ACCEPT,
            NasProcedureObserved.Procedure.PROCEDURE_LU_REQUEST,
            NasProcedureObserved.Procedure.PROCEDURE_LU_ACCEPT,
            -> out += NAS_ATTACH
            NasProcedureObserved.Procedure.PROCEDURE_AUTH_REQUEST,
            NasProcedureObserved.Procedure.PROCEDURE_AUTH_RESPONSE,
            NasProcedureObserved.Procedure.PROCEDURE_AUTH_FAILURE,
            NasProcedureObserved.Procedure.PROCEDURE_AUTH_REJECT,
            -> out += NAS_AUTH
            NasProcedureObserved.Procedure.PROCEDURE_SERVICE_REQUEST,
            NasProcedureObserved.Procedure.PROCEDURE_SERVICE_ACCEPT,
            -> out += NAS_SERVICE_REQUEST
            NasProcedureObserved.Procedure.PROCEDURE_DETACH_UE,
            NasProcedureObserved.Procedure.PROCEDURE_DETACH_NW,
            -> out += NAS_DETACH
            NasProcedureObserved.Procedure.PROCEDURE_CONFIG_UPDATE,
            NasProcedureObserved.Procedure.PROCEDURE_GUTI_REALLOCATION,
            -> out += NAS_GUTI_REALLOC
            NasProcedureObserved.Procedure.PROCEDURE_SOR_INFO -> out += NAS_SOR
            NasProcedureObserved.Procedure.PROCEDURE_UNSPECIFIED -> Unit
        }
        // A new temporary identity in an accept message is a reallocation too.
        if (procedure.new_temp_id_assigned != null) out += NAS_GUTI_REALLOC
        return out
    }

    private fun rrcCapability(kind: RrcEventObserved.Kind): CapabilityId? = when (kind) {
        RrcEventObserved.Kind.KIND_UE_CAPABILITY_ENQUIRY -> RRC_UE_CAPABILITY_ENQUIRY
        RrcEventObserved.Kind.KIND_UE_INFORMATION_REQUEST -> RRC_UE_INFO_REQUEST
        RrcEventObserved.Kind.KIND_MEASUREMENT_CONFIG -> RRC_MEASUREMENT_CONFIG
        RrcEventObserved.Kind.KIND_LOGGED_MDT_CONFIG -> RRC_MDT_CONFIG
        RrcEventObserved.Kind.KIND_SUSPEND_TO_INACTIVE,
        RrcEventObserved.Kind.KIND_RESUME_REQUEST,
        RrcEventObserved.Kind.KIND_RESUME_REJECT,
        -> RRC_INACTIVE
        RrcEventObserved.Kind.KIND_RLF -> RRC_RLF
        RrcEventObserved.Kind.KIND_HANDOVER_COMMAND -> RRC_HANDOVER
        RrcEventObserved.Kind.KIND_UNSPECIFIED,
        RrcEventObserved.Kind.KIND_CONNECTION_SETUP,
        RrcEventObserved.Kind.KIND_CONNECTION_RELEASE,
        RrcEventObserved.Kind.KIND_RACH_FAILURE,
        RrcEventObserved.Kind.KIND_SI_REACQUIRE,
        RrcEventObserved.Kind.KIND_BEAM_FAILURE,
        RrcEventObserved.Kind.KIND_TA_COMMAND,
        RrcEventObserved.Kind.KIND_LTM_SWITCH,
        RrcEventObserved.Kind.KIND_MEASUREMENT_REPORT_A4,
        -> null
    }

    /** Control-plane positioning protocols: the network asks the modem directly. */
    private val CONTROL_PLANE: Set<LocationRequest.Protocol> = setOf(
        LocationRequest.Protocol.PROTOCOL_LPP_CP,
        LocationRequest.Protocol.PROTOCOL_RRLP,
        LocationRequest.Protocol.PROTOCOL_CP_OTHER,
    )
}
