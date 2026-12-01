package dev.nightjar.mast.core.api.event

import nightjar.contract.v1.NormalizedEvent

/**
 * The body type of a normalized event.
 *
 * There is exactly one constant for each case of the `body` field of the normalized event
 * contract, in contract order. The name is the contract field name in upper case. The generic
 * event body is [GENERIC]. A new body type in the contract needs a new constant here; a unit test
 * compares the two lists.
 *
 * @since apiLevel 1
 */
public enum class EventType {
    CELL_OBSERVED,
    NET_TYPE_CHANGED,
    IDENTITY_REQUESTED,
    SECURITY_MODE_OBSERVED,
    REJECT_RECEIVED,
    REDIRECT_OBSERVED,
    PAGING_OBSERVED,
    REGISTRATION_STATE,
    LOCATION_REQUEST,
    FORWARDING_STATE,
    SIM_CHANGED,
    MODEM_CRASH,
    PROCESS_CRASH,
    FAKE_BS_BLOCKED,
    ENCRYPTED_LOG_META,
    NSSAI_OBSERVED,
    URSP_UPDATED,
    MODEM_CLIENT_SEEN,
    NAS_PROCEDURE_OBSERVED,
    RRC_EVENT_OBSERVED,
    SYSTEM_INFO_OBSERVED,
    CALL_STATE_CHANGED,
    SIM_FILE_CHANGED,
    SUCI_PROVISIONING,
    NETWORK_TIME_OBSERVED,
    CELL_AUTHENTICITY_VERDICT,
    DISALLOWED_NET_TYPE_HINT,
    SENSING_CONFIG,
    AI_MODEL_ACTIVATION,
    NTN_CELL,
    SIDELINK_L2_ID,
    IMS_STATUS,
    IKE_OBSERVED,
    EGRESS_OBSERVED,
    CARRIER_PRIVILEGE_OBSERVED,
    CARRIER_MGMT_SESSION,
    THROUGHPUT_OBSERVED,
    POSITION_OBSERVED,
    PIPELINE_HEALTH,
    MODEM_BUILD_INFO,
    ENFORCEMENT_EVENT,
    CONTEXT_NOTE,
    MONITORING_GAP,
    DECODER_STATS,
    RADIO_POWER_CHANGED,
    DEVICE_ACTIVITY_CHANGED,
    GENERIC,
    ;

    /** @since apiLevel 1 */
    public companion object {
        /**
         * Returns the body type of [event], or null when the event has no body.
         *
         * An event without a body is malformed. It matches only a filter that accepts all types.
         *
         * @since apiLevel 1
         */
        @Suppress("CyclomaticComplexMethod", "LongMethod")
        public fun of(event: NormalizedEvent): EventType? = when {
            event.cell_observed != null -> CELL_OBSERVED
            event.net_type_changed != null -> NET_TYPE_CHANGED
            event.identity_requested != null -> IDENTITY_REQUESTED
            event.security_mode_observed != null -> SECURITY_MODE_OBSERVED
            event.reject_received != null -> REJECT_RECEIVED
            event.redirect_observed != null -> REDIRECT_OBSERVED
            event.paging_observed != null -> PAGING_OBSERVED
            event.registration_state != null -> REGISTRATION_STATE
            event.location_request != null -> LOCATION_REQUEST
            event.forwarding_state != null -> FORWARDING_STATE
            event.sim_changed != null -> SIM_CHANGED
            event.modem_crash != null -> MODEM_CRASH
            event.process_crash != null -> PROCESS_CRASH
            event.fake_bs_blocked != null -> FAKE_BS_BLOCKED
            event.encrypted_log_meta != null -> ENCRYPTED_LOG_META
            event.nssai_observed != null -> NSSAI_OBSERVED
            event.ursp_updated != null -> URSP_UPDATED
            event.modem_client_seen != null -> MODEM_CLIENT_SEEN
            event.nas_procedure_observed != null -> NAS_PROCEDURE_OBSERVED
            event.rrc_event_observed != null -> RRC_EVENT_OBSERVED
            event.system_info_observed != null -> SYSTEM_INFO_OBSERVED
            event.call_state_changed != null -> CALL_STATE_CHANGED
            event.sim_file_changed != null -> SIM_FILE_CHANGED
            event.suci_provisioning != null -> SUCI_PROVISIONING
            event.network_time_observed != null -> NETWORK_TIME_OBSERVED
            event.cell_authenticity_verdict != null -> CELL_AUTHENTICITY_VERDICT
            event.disallowed_net_type_hint != null -> DISALLOWED_NET_TYPE_HINT
            event.sensing_config != null -> SENSING_CONFIG
            event.ai_model_activation != null -> AI_MODEL_ACTIVATION
            event.ntn_cell != null -> NTN_CELL
            event.sidelink_l2_id != null -> SIDELINK_L2_ID
            event.ims_status != null -> IMS_STATUS
            event.ike_observed != null -> IKE_OBSERVED
            event.egress_observed != null -> EGRESS_OBSERVED
            event.carrier_privilege_observed != null -> CARRIER_PRIVILEGE_OBSERVED
            event.carrier_mgmt_session != null -> CARRIER_MGMT_SESSION
            event.throughput_observed != null -> THROUGHPUT_OBSERVED
            event.position_observed != null -> POSITION_OBSERVED
            event.pipeline_health != null -> PIPELINE_HEALTH
            event.modem_build_info != null -> MODEM_BUILD_INFO
            event.enforcement_event != null -> ENFORCEMENT_EVENT
            event.context_note != null -> CONTEXT_NOTE
            event.monitoring_gap != null -> MONITORING_GAP
            event.decoder_stats != null -> DECODER_STATS
            event.radio_power_changed != null -> RADIO_POWER_CHANGED
            event.device_activity_changed != null -> DEVICE_ACTIVITY_CHANGED
            event.generic_event != null -> GENERIC
            else -> null
        }
    }
}
