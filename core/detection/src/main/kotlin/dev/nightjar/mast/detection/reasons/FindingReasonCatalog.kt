package dev.nightjar.mast.detection.reasons

/**
 * The text of every finding reason that an analyzer can make.
 *
 * Each entry names string resources by key. [Line.withArgs] is the line for a finding that has
 * format arguments. [Line.plain] has no placeholder and is the line for a finding without
 * arguments, or with arguments that do not fit [Line.withArgs]. Every reason of every bundled
 * analyzer descriptor has an entry. A test reads the descriptor files and the string files, so a
 * new reason without text fails the build of its analyzer, never a screen.
 */
public object FindingReasonCatalog {

    /**
     * The string keys of one reason line.
     *
     * @property withArgs the key of the line with placeholders, or null when the reason has none.
     * @property plain the key of the line without placeholders, or null when [withArgs] always fits.
     */
    public data class Line(public val withArgs: String?, public val plain: String?) {
        init {
            require(withArgs != null || plain != null) { "A reason line needs a string key." }
        }
    }

    /** The key of the line for a reason that is not in the catalog. */
    public const val UNKNOWN_KEY: String = "finding_reason_unknown"

    /** Returns the line of [reason], or null when the catalog does not know it. */
    public fun lineOf(reason: String): Line? = LINES[reason]

    /** Every reason of the catalog. */
    public val reasons: Set<String> get() = LINES.keys

    private fun plain(key: String) = Line(withArgs = null, plain = key)

    private fun own(reason: String) = plain("finding_reason_$reason")

    private fun args(withArgsKey: String, plainKey: String) = Line(withArgsKey, plainKey)

    private val LINES: Map<String, Line> = mapOf(
        // SIM check failures.
        "auth_failure_burst" to own("auth_failure_burst"),
        "auth_reject" to own("auth_reject"),
        "sync_failure_seen" to own("sync_failure_seen"),

        // Call forwarding.
        "forwarding_changed" to args("finding_reason_forwarding_changed", "finding_reason_forwarding_changed_plain"),
        "forwarding_active_at_baseline" to own("forwarding_active_at_baseline"),
        "forwarding_changed_by_user" to
            args("finding_reason_forwarding_changed_by_user", "finding_reason_forwarding_changed_by_user_plain"),

        // Carrier changes.
        "carrier_config_changed" to args("carrier_remote_mgmt_log_summary", "finding_reason_carrier_config_changed_plain"),
        "oma_dm_session" to own("oma_dm_session"),
        "rcs_reprovision_untrusted" to own("rcs_reprovision_untrusted"),
        "cleartext_http_system_uid" to own("cleartext_http_system_uid"),

        // Cells that copy or break the rules.
        "cloned_cell" to own("cloned_cell"),
        "test_plmn" to own("test_plmn"),
        "unknown_mcc" to own("unknown_mcc"),
        "reserved_tac" to own("reserved_tac"),
        "reserved_lac" to own("reserved_lac"),
        "zero_cell_id" to own("zero_cell_id"),
        "cell_id_out_of_range" to own("cell_id_out_of_range"),

        // Modem restarts.
        "modem_restart" to own("modem_restart"),
        "modem_restart_repeat_same_cell" to plain("crash_correlator_reason_repeat"),
        "telephony_app_crash" to args("crash_correlator_reason_app", "finding_reason_telephony_app_crash_plain"),
        "restart_rate_high" to plain("crash_correlator_reason_rate"),
        "restart_self" to plain("crash_correlator_reason_self"),
        "restart_after_update" to plain("crash_correlator_reason_update"),
        "restart_unseen" to args("crash_correlator_reason_unseen", "finding_reason_restart_unseen_plain"),

        // Data sent by the system.
        "egress_seen" to own("egress_seen"),

        // SIM ID requests.
        "dereg_good_radio" to args("good_radio_deregistration_reason_cause", "good_radio_deregistration_reason_nocause"),
        "dereg_good_radio_suspect_cell" to plain("good_radio_deregistration_reason_suspect_cell"),
        "without_attach" to own("without_attach"),
        "after_auth" to own("after_auth"),
        "identify_then_drop" to own("identify_then_drop"),
        "identify_then_drop_roaming" to own("identify_then_drop_roaming"),
        "no_followup" to own("no_followup"),
        "imei_requested_pre_security" to own("imei_requested_pre_security"),
        "identity_exposure_ratio" to own("identity_exposure_ratio"),
        "reject_after_identity_request" to own("reject_after_identity_request"),
        "limited_service" to own("limited_service"),

        // Service loss.
        "no_service_good_signal" to own("no_service_good_signal"),
        "rlf_burst" to own("rlf_burst"),
        "sinr_collapse_high_rsrp" to args("jamming_reason_sinr", "finding_reason_sinr_collapse_high_rsrp_plain"),
        "all_sims_lost_service_suspect_cell" to plain("jamming_reason_both"),

        // Location requests.
        "location_in_reports_pre_security" to own("location_in_reports_pre_security"),
        "logged_measurements_pre_security" to own("logged_measurements_pre_security"),
        "location_report_request_pre_security" to own("location_report_request_pre_security"),
        "network_location_delivered" to own("network_location_delivered"),
        "supl_init_location_request" to own("supl_init_location_request"),
        "rrlp_request_before_cipher" to own("rrlp_request_before_cipher"),
        "rrlp_request_after_cipher" to own("rrlp_request_after_cipher"),

        // Cell setup.
        "no_neighbours" to own("no_neighbours"),
        "area_code_differs" to own("area_code_differs"),
        "sib_no_neighbours" to own("sib_no_neighbours"),
        "sib_flip_flop" to own("sib_flip_flop"),
        "sib_legacy_priority" to own("sib_legacy_priority"),
        "new_cell_familiar_place" to own("new_cell_familiar_place"),

        // Connection loops.
        "si_reacq_loop" to own("si_reacq_loop"),
        "rach_rlf_loop" to own("rach_rlf_loop"),
        "ta_jump_no_motion" to plain("lower_layer_loop_reason_ta"),

        // Modem clients.
        "unexpected_modem_client" to args("modem_client_audit_summary", "finding_reason_unexpected_modem_client_plain"),
        "unexpected_ril_caller" to args("modem_client_audit_ril_summary", "finding_reason_unexpected_ril_caller_plain"),
        "modem_blocked_fake_bts" to own("modem_blocked_fake_bts"),

        // Network type changes.
        "dropped_to_2g" to own("dropped_to_2g"),
        "dropped_to_3g" to own("dropped_to_3g"),
        "on_2g_not_learned" to own("on_2g_not_learned"),
        "on_2g_partner_roaming" to own("on_2g_partner_roaming"),
        "sa_pushed_to_nsa" to own("sa_pushed_to_nsa"),
        "release_to_2g_before_security" to own("release_to_2g_before_security"),
        "release_to_3g_before_security" to own("release_to_3g_before_security"),
        "priority_to_2g_or_3g_before_security" to own("priority_to_2g_or_3g_before_security"),
        "moved_to_2g_before_security" to own("moved_to_2g_before_security"),

        // Network name.
        "network_name_malformed" to args("network_name_anomaly_summary", "finding_reason_network_name_malformed_plain"),

        // Time.
        "network_time_jump" to own("network_time_jump"),
        "nitz_odd" to own("nitz_odd"),

        // Encryption.
        "null_security" to own("null_security"),
        "unencrypted_call" to own("unencrypted_call"),
        "session_logged" to args("session_cipher_log_session_summary", "finding_reason_session_logged_plain"),
        "smc_without_aka" to own("smc_without_aka"),
        "weaker_2g_cipher" to args("finding_reason_weaker_cipher", "finding_reason_weaker_cipher_plain"),
        "weaker_4g_cipher" to args("finding_reason_weaker_cipher", "finding_reason_weaker_cipher_plain"),
        "suci_null_scheme" to own("suci_null_scheme"),

        // Monitoring gaps.
        "diag_silent" to own("diag_silent"),
        "no_nas_5min" to own("no_nas_5min"),
        "bridge_down" to own("bridge_down"),
        "lsposed_not_loaded" to own("lsposed_not_loaded"),

        // Calls.
        "silent_call_pattern" to own("silent_call_pattern"),
        "vowifi_untrusted" to own("vowifi_untrusted"),

        // SIM and eSIM.
        "carrier_priv_test_key" to plain("sim_euicc_trust_reason_test_key"),
        "sim_change_then_crash" to plain("sim_euicc_trust_reason_crash"),
        "euicc_test_profile_enabled" to own("euicc_test_profile_enabled"),
        "euicc_test_profile_present" to plain("sim_euicc_trust_reason_test_profile"),
        "sim_invalid_after_reject" to
            args("finding_reason_sim_invalid_after_reject", "finding_reason_sim_invalid_after_reject_plain"),
        "denied_after_reject" to args("finding_reason_denied_after_reject", "finding_reason_denied_after_reject_plain"),
        "denied_reject_not_seen" to own("denied_reject_not_seen"),
        "identity_changed_after_outage" to own("identity_changed_after_outage"),
        "identity_changed" to own("identity_changed"),
        "esim_profile_change" to own("esim_profile_change"),
        "esim_profile_change_not_user" to own("esim_profile_change_not_user"),

        // Location sources.
        "far_from_prior" to own("far_from_prior"),
        "impossible_speed" to own("impossible_speed"),
        "position_disagreement" to args("finding_reason_position_disagreement", "finding_reason_position_disagreement_plain"),
        "nfw_position_context" to own("nfw_position_context"),
    )
}
