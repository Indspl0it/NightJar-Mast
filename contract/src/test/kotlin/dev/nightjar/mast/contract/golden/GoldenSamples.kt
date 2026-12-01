package dev.nightjar.mast.contract.golden

import nightjar.contract.v1.AiModelActivation
import nightjar.contract.v1.CallStateChanged
import nightjar.contract.v1.CarrierMgmtSession
import nightjar.contract.v1.CarrierPrivilegeObserved
import nightjar.contract.v1.CellAuthenticityVerdict
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.CellObserved
import nightjar.contract.v1.CipherAlg
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.ContextNote
import nightjar.contract.v1.DecoderStats
import nightjar.contract.v1.DeviceActivityChanged
import nightjar.contract.v1.DisallowedNetTypeHint
import nightjar.contract.v1.EgressObserved
import nightjar.contract.v1.EncryptedLogMeta
import nightjar.contract.v1.EnforcementEvent
import nightjar.contract.v1.FakeBsBlocked
import nightjar.contract.v1.ForwardingState
import nightjar.contract.v1.GenericEvent
import nightjar.contract.v1.IdHash
import nightjar.contract.v1.IdentityRequested
import nightjar.contract.v1.IdentityType
import nightjar.contract.v1.IkeObserved
import nightjar.contract.v1.ImsStatus
import nightjar.contract.v1.IntegrityAlg
import nightjar.contract.v1.Layer
import nightjar.contract.v1.LocationRequest
import nightjar.contract.v1.ModemBuildInfo
import nightjar.contract.v1.ModemClientSeen
import nightjar.contract.v1.ModemCrash
import nightjar.contract.v1.MonitoringGap
import nightjar.contract.v1.NasProcedureObserved
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NetTypeChanged
import nightjar.contract.v1.NetworkTimeObserved
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.NssaiObserved
import nightjar.contract.v1.NtnCell
import nightjar.contract.v1.PagingObserved
import nightjar.contract.v1.PipelineHealth
import nightjar.contract.v1.PositionObserved
import nightjar.contract.v1.ProcessCrash
import nightjar.contract.v1.RadioPowerChanged
import nightjar.contract.v1.RedirectObserved
import nightjar.contract.v1.RegistrationState
import nightjar.contract.v1.RejectReceived
import nightjar.contract.v1.RrcEventObserved
import nightjar.contract.v1.SecurityModeObserved
import nightjar.contract.v1.SecurityState
import nightjar.contract.v1.SensingConfig
import nightjar.contract.v1.SidelinkL2Id
import nightjar.contract.v1.SimChanged
import nightjar.contract.v1.SimFileChanged
import nightjar.contract.v1.Snssai
import nightjar.contract.v1.Source
import nightjar.contract.v1.SuciProvisioning
import nightjar.contract.v1.SystemInfoObserved
import nightjar.contract.v1.ThroughputObserved
import nightjar.contract.v1.UrspUpdated
import okio.ByteString.Companion.decodeHex

/**
 * One sample event for each body type of [NormalizedEvent], keyed by the body field name.
 *
 * The key is also the golden file name: `contract/golden/events/<key>.bin` holds the bytes
 * that Wire writes for the sample. The Rust check in `contract/golden/rust-check` decodes
 * the same files with prost and writes them again, byte for byte.
 *
 * Every body field is set to a value that is not the default, so each field is on the wire.
 * Optional fields alternate between zero (to prove explicit presence) and a non-zero value.
 * Map keys are sorted before encoding: Wire writes map entries in insertion order, prost
 * writes them in key order, so only sorted keys give the same bytes in both languages.
 * All identifiers are synthetic: test network 001-01, documentation IP addresses and
 * `example.invalid` hosts.
 */
internal val goldenSamples: Map<String, NormalizedEvent> = mapOf(
    "cell_observed" to cellObserved(),
    "net_type_changed" to netTypeChanged(),
    "identity_requested" to identityRequested(),
    "security_mode_observed" to securityModeObserved(),
    "reject_received" to rejectReceived(),
    "redirect_observed" to redirectObserved(),
    "paging_observed" to pagingObserved(),
    "registration_state" to registrationState(),
    "location_request" to locationRequest(),
    "forwarding_state" to forwardingState(),
    "sim_changed" to simChanged(),
    "modem_crash" to modemCrash(),
    "process_crash" to processCrash(),
    "fake_bs_blocked" to fakeBsBlocked(),
    "encrypted_log_meta" to encryptedLogMeta(),
    "nssai_observed" to nssaiObserved(),
    "ursp_updated" to urspUpdated(),
    "modem_client_seen" to modemClientSeen(),
    "nas_procedure_observed" to nasProcedureObserved(),
    "rrc_event_observed" to rrcEventObserved(),
    "system_info_observed" to systemInfoObserved(),
    "call_state_changed" to callStateChanged(),
    "sim_file_changed" to simFileChanged(),
    "suci_provisioning" to suciProvisioning(),
    "network_time_observed" to networkTimeObserved(),
    "cell_authenticity_verdict" to cellAuthenticityVerdict(),
    "disallowed_net_type_hint" to disallowedNetTypeHint(),
    "sensing_config" to sensingConfig(),
    "ai_model_activation" to aiModelActivation(),
    "ntn_cell" to ntnCell(),
    "sidelink_l2_id" to sidelinkL2Id(),
    "ims_status" to imsStatus(),
    "ike_observed" to ikeObserved(),
    "egress_observed" to egressObserved(),
    "carrier_privilege_observed" to carrierPrivilegeObserved(),
    "carrier_mgmt_session" to carrierMgmtSession(),
    "throughput_observed" to throughputObserved(),
    "position_observed" to positionObserved(),
    "pipeline_health" to pipelineHealth(),
    "modem_build_info" to modemBuildInfo(),
    "enforcement_event" to enforcementEvent(),
    "context_note" to contextNote(),
    "monitoring_gap" to monitoringGap(),
    "decoder_stats" to decoderStats(),
    "radio_power_changed" to radioPowerChanged(),
    "device_activity_changed" to deviceActivityChanged(),
    "generic_event" to genericEvent(),
)

private fun cellObserved(): NormalizedEvent = NormalizedEvent(
    seq = 1L,
    ts_elapsed_ns = 1000000500L,
    sim = 1,
    source = Source.SOURCE_OTA,
    confidence = Confidence.CONFIDENCE_HIGH,
    backend = "qualcomm",
    ts_wall_ms = 1767225601000L,
    schema_minor = 1,
    cell_observed = CellObserved(
        cell = CellKey(
            net_type = NetType.NET_TYPE_LTE,
            mcc = "001",
            mnc = "01",
            tac_or_lac = 4660,
            cell_id = 26000017L,
            pci = 0,
            arfcn = 1850,
            band = "3",
            ntn = false,
        ),
        serving = true,
        registered = true,
        rsrp = -95,
        rsrq = -11,
        sinr = 12,
        rssi = Int.MIN_VALUE,
        timing_advance = 0,
        bandwidth_khz = 20000,
        neighbour_count = 4,
        operator_long = "Test Network",
        operator_short = "TestNet",
        name_len = 12,
    ),
    raw_refs = listOf(10L, 11L),
)

private fun netTypeChanged(): NormalizedEvent = NormalizedEvent(
    seq = 2L,
    ts_elapsed_ns = 2000000500L,
    sim = 0,
    source = Source.SOURCE_OTA,
    confidence = Confidence.CONFIDENCE_HIGH,
    backend = "qualcomm",
    ts_wall_ms = 1767225602000L,
    schema_minor = 0,
    net_type_changed = NetTypeChanged(
        from_net_type = NetType.NET_TYPE_UMTS,
        to_net_type = NetType.NET_TYPE_LTE,
        reason = NetTypeChanged.Reason.REASON_USER_POLICY,
        domain = NetTypeChanged.Domain.DOMAIN_DATA,
    ),
)

private fun identityRequested(): NormalizedEvent = NormalizedEvent(
    seq = 3L,
    ts_elapsed_ns = 3000000500L,
    sim = 1,
    source = Source.SOURCE_OTA,
    confidence = Confidence.CONFIDENCE_HIGH,
    backend = "qualcomm",
    ts_wall_ms = 1767225603000L,
    schema_minor = 1,
    identity_requested = IdentityRequested(
        identity_type = IdentityType.IDENTITY_TYPE_IMEI,
        protected_ = true,
        security_state = SecurityState.SECURITY_STATE_AS_SECURE,
        net_type = NetType.NET_TYPE_NR_SA,
        layer = Layer.LAYER_NAS,
        procedure_context = IdentityRequested.ProcedureContext.PROCEDURE_CONTEXT_ATTACH,
        responded = true,
        suci_scheme_id = 0,
        suci_len = 102,
    ),
    raw_refs = listOf(30L, 31L),
)

private fun securityModeObserved(): NormalizedEvent = NormalizedEvent(
    seq = 4L,
    ts_elapsed_ns = 4000000500L,
    sim = 0,
    source = Source.SOURCE_OTA,
    confidence = Confidence.CONFIDENCE_HIGH,
    backend = "qualcomm",
    ts_wall_ms = 1767225604000L,
    schema_minor = 0,
    security_mode_observed = SecurityModeObserved(
        layer = Layer.LAYER_AS,
        net_type = NetType.NET_TYPE_LTE,
        enc_alg = CipherAlg.CIPHER_ALG_EEA2,
        int_alg = IntegrityAlg.INTEGRITY_ALG_EIA3,
        ciphering_on = false,
        cs_domain = true,
        accepted = true,
        imeisv_requested = true,
        aka_completed = false,
        anomaly = SecurityModeObserved.Anomaly.ANOMALY_EIA0_REJECTED,
        emergency_bearer = true,
    ),
)

private fun rejectReceived(): NormalizedEvent = NormalizedEvent(
    seq = 5L,
    ts_elapsed_ns = 5000000500L,
    sim = 1,
    source = Source.SOURCE_OTA,
    confidence = Confidence.CONFIDENCE_HIGH,
    backend = "qualcomm",
    ts_wall_ms = 1767225605000L,
    schema_minor = 1,
    reject_received = RejectReceived(
        procedure = RejectReceived.Procedure.PROCEDURE_TAU,
        cause = 25,
        protected_ = true,
        net_type = NetType.NET_TYPE_NR_SA,
        reattach_required = false,
        t3402_s = 0,
    ),
    raw_refs = listOf(50L, 51L),
)

private fun redirectObserved(): NormalizedEvent = NormalizedEvent(
    seq = 6L,
    ts_elapsed_ns = 6000000500L,
    sim = 0,
    source = Source.SOURCE_OTA,
    confidence = Confidence.CONFIDENCE_HIGH,
    backend = "qualcomm",
    ts_wall_ms = 1767225606000L,
    schema_minor = 0,
    redirect_observed = RedirectObserved(
        source_net_type = NetType.NET_TYPE_UMTS,
        target_net_type = NetType.NET_TYPE_LTE,
        pre_security = true,
        kind = RedirectObserved.Kind.KIND_CONNECTION_RELEASE,
        target_arfcns = listOf(1850, 3050),
        release_reason = 0,
    ),
)

private fun pagingObserved(): NormalizedEvent = NormalizedEvent(
    seq = 7L,
    ts_elapsed_ns = 7000000500L,
    sim = 1,
    source = Source.SOURCE_OTA,
    confidence = Confidence.CONFIDENCE_HIGH,
    backend = "qualcomm",
    ts_wall_ms = 1767225607000L,
    schema_minor = 1,
    paging_observed = PagingObserved(
        net_type = NetType.NET_TYPE_UMTS,
        id_type = IdentityType.IDENTITY_TYPE_IMEISV,
        matched_self = true,
        followed_by = PagingObserved.FollowedBy.FOLLOWED_BY_DATA,
        aggregate_count = 58,
        no_dds = false,
    ),
    raw_refs = listOf(70L, 71L),
)

private fun registrationState(): NormalizedEvent = NormalizedEvent(
    seq = 8L,
    ts_elapsed_ns = 8000000500L,
    sim = 0,
    source = Source.SOURCE_FW,
    confidence = Confidence.CONFIDENCE_HIGH,
    backend = "aosp",
    ts_wall_ms = 1767225608000L,
    schema_minor = 0,
    registration_state = RegistrationState(
        state = RegistrationState.State.STATE_REGISTERED_ROAMING,
        net_type = NetType.NET_TYPE_LTE,
        plmn_mcc = "001",
        plmn_mnc = "01",
        roaming = true,
        sim_present = true,
        data_registered = true,
        duration_in_prev_ms = 8000024L,
        detach_cause = 9,
    ),
)

private fun locationRequest(): NormalizedEvent = NormalizedEvent(
    seq = 9L,
    ts_elapsed_ns = 9000000500L,
    sim = 1,
    source = Source.SOURCE_NFW,
    confidence = Confidence.CONFIDENCE_MEDIUM,
    backend = "aosp",
    ts_wall_ms = 1767225609000L,
    schema_minor = 1,
    location_request = LocationRequest(
        protocol = LocationRequest.Protocol.PROTOCOL_LPP_UP,
        requestor_type = LocationRequest.RequestorType.REQUESTOR_TYPE_OEM,
        requestor_masked = "***0001",
        emergency = true,
        responded = true,
        pre_security = true,
        in_emergency_mode = true,
        location_granularity = LocationRequest.LocationGranularity.LOCATION_GRANULARITY_GNSS,
        requestor_hash = IdHash(
            value_ = "10ac0a9982fb6288d13dcbae68f921fa".decodeHex(),
        ),
    ),
    raw_refs = listOf(90L, 91L),
)

private fun forwardingState(): NormalizedEvent = NormalizedEvent(
    seq = 11L,
    ts_elapsed_ns = 11000000500L,
    sim = 1,
    source = Source.SOURCE_HOOK,
    confidence = Confidence.CONFIDENCE_MEDIUM,
    backend = "app",
    ts_wall_ms = 1767225611000L,
    schema_minor = 1,
    forwarding_state = ForwardingState(
        service = ForwardingState.Service.SERVICE_CFB,
        active = true,
        target_hash = IdHash(
            value_ = "662890be97fcfa435809811041f639e9".decodeHex(),
        ),
        target_masked = "***0001",
        path = ForwardingState.Path.PATH_IMS_UT,
        result = ForwardingState.Result.RESULT_OK,
        trigger = ForwardingState.Trigger.TRIGGER_PERIODIC,
    ),
    raw_refs = listOf(110L, 111L),
)

private fun simChanged(): NormalizedEvent = NormalizedEvent(
    seq = 13L,
    ts_elapsed_ns = 13000000500L,
    sim = 1,
    source = Source.SOURCE_HOOK,
    confidence = Confidence.CONFIDENCE_MEDIUM,
    backend = "app",
    ts_wall_ms = 1767225613000L,
    schema_minor = 1,
    sim_changed = SimChanged(
        change = SimChanged.Change.CHANGE_REMOVED,
        iccid_hash = IdHash(
            value_ = "d1738e854704c7d2e223f5d5bae74776".decodeHex(),
        ),
        imsi_hash = IdHash(
            value_ = "30a574425234c9b882699640f65b7174".decodeHex(),
        ),
        esim = true,
        profile_class = SimChanged.ProfileClass.PROFILE_CLASS_PROVISIONING,
        user_initiated = false,
    ),
    raw_refs = listOf(130L, 131L),
)

private fun modemCrash(): NormalizedEvent = NormalizedEvent(
    seq = 15L,
    ts_elapsed_ns = 15000000500L,
    sim = -1,
    source = Source.SOURCE_SYSFS,
    confidence = Confidence.CONFIDENCE_HIGH,
    backend = "qualcomm",
    ts_wall_ms = 1767225615000L,
    schema_minor = 1,
    modem_crash = ModemCrash(
        subsystem = "mss",
        from_state = ModemCrash.ModemState.MODEM_STATE_OFFLINE,
        to_state = ModemCrash.ModemState.MODEM_STATE_RUNNING,
        devcoredump = true,
        crash_marker_seq = 5000000035L,
        last_cell = CellKey(
            net_type = NetType.NET_TYPE_LTE,
            mcc = "001",
            mnc = "01",
            tac_or_lac = 4660,
            cell_id = 26000017L,
            pci = 0,
            arfcn = 1850,
            band = "3",
            ntn = false,
        ),
    ),
    raw_refs = listOf(150L, 151L),
)

private fun processCrash(): NormalizedEvent = NormalizedEvent(
    seq = 16L,
    ts_elapsed_ns = 16000000500L,
    sim = -1,
    source = Source.SOURCE_PROC,
    confidence = Confidence.CONFIDENCE_HIGH,
    backend = "aosp",
    ts_wall_ms = 1767225616000L,
    schema_minor = 0,
    process_crash = ProcessCrash(
        process = ProcessCrash.Process.PROCESS_IMS,
        package_ = "com.example.app",
        pid = 4321,
        kind = ProcessCrash.Kind.KIND_JAVA_EXCEPTION,
        signal_or_class = "SIGSEGV",
    ),
)

private fun fakeBsBlocked(): NormalizedEvent = NormalizedEvent(
    seq = 17L,
    ts_elapsed_ns = 17000000500L,
    sim = 1,
    source = Source.SOURCE_QMI,
    confidence = Confidence.CONFIDENCE_HIGH,
    backend = "qualcomm",
    ts_wall_ms = 1767225617000L,
    schema_minor = 1,
    fake_bs_blocked = FakeBsBlocked(
        net_type = NetType.NET_TYPE_UMTS,
        arfcn = 7,
        bsic = 36,
        cell = CellKey(
            net_type = NetType.NET_TYPE_LTE,
            mcc = "001",
            mnc = "01",
            tac_or_lac = 4660,
            cell_id = 26000017L,
            pci = 0,
            arfcn = 1850,
            band = "3",
            ntn = false,
        ),
    ),
    raw_refs = listOf(170L, 171L),
)

private fun encryptedLogMeta(): NormalizedEvent = NormalizedEvent(
    seq = 18L,
    ts_elapsed_ns = 18000000500L,
    sim = 0,
    source = Source.SOURCE_META,
    confidence = Confidence.CONFIDENCE_LOW,
    backend = "qualcomm",
    ts_wall_ms = 1767225618000L,
    schema_minor = 0,
    encrypted_log_meta = EncryptedLogMeta(
        log_code = 14,
        length = 25,
        diag_seq = 36,
        modem_ts = 4000000028L,
        umid = 58,
        direction = EncryptedLogMeta.Direction.DIRECTION_DL,
        rrc_idle = false,
    ),
)

private fun nssaiObserved(): NormalizedEvent = NormalizedEvent(
    seq = 19L,
    ts_elapsed_ns = 19000000500L,
    sim = 1,
    source = Source.SOURCE_OTA,
    confidence = Confidence.CONFIDENCE_HIGH,
    backend = "qualcomm",
    ts_wall_ms = 1767225619000L,
    schema_minor = 1,
    nssai_observed = NssaiObserved(
        net_type = NetType.NET_TYPE_UMTS,
        requested = listOf(
            Snssai(
                sst = 1,
                sd = 66051,
            ),
            Snssai(
                sst = 2,
                sd = null,
            ),
        ),
        allowed = listOf(
            Snssai(
                sst = 1,
                sd = 66051,
            ),
        ),
        rejected = listOf(
            NssaiObserved.RejectedSnssai(
                snssai = Snssai(
                    sst = 3,
                    sd = null,
                ),
                cause = 62,
            ),
        ),
    ),
    raw_refs = listOf(190L, 191L),
)

private fun urspUpdated(): NormalizedEvent = NormalizedEvent(
    seq = 20L,
    ts_elapsed_ns = 20000000500L,
    sim = 0,
    source = Source.SOURCE_OTA,
    confidence = Confidence.CONFIDENCE_HIGH,
    backend = "qualcomm",
    ts_wall_ms = 1767225620000L,
    schema_minor = 0,
    ursp_updated = UrspUpdated(
        rule_count = 14,
        rules_sha256 = "5a29b29c6c147acac022f03b7690eb67b581dadef64d5986b660aed55750ee1a".decodeHex(),
        descriptors = listOf("dnn=internet", "os-app-id=example"),
        source = UrspUpdated.UrspSource.URSP_SOURCE_NETWORK,
    ),
)

private fun modemClientSeen(): NormalizedEvent = NormalizedEvent(
    seq = 22L,
    ts_elapsed_ns = 22000000500L,
    sim = -1,
    source = Source.SOURCE_PROC,
    confidence = Confidence.CONFIDENCE_HIGH,
    backend = "qualcomm",
    ts_wall_ms = 1767225622000L,
    schema_minor = 0,
    modem_client_seen = ModemClientSeen(
        pid = 4321,
        uid = 10123,
        process_name = "example-daemon",
        channel = ModemClientSeen.Channel.CHANNEL_RIL_VENDOR_CMD,
        allow_listed = true,
    ),
)

private fun nasProcedureObserved(): NormalizedEvent = NormalizedEvent(
    seq = 23L,
    ts_elapsed_ns = 23000000500L,
    sim = 1,
    source = Source.SOURCE_OTA,
    confidence = Confidence.CONFIDENCE_HIGH,
    backend = "qualcomm",
    ts_wall_ms = 1767225623000L,
    schema_minor = 1,
    nas_procedure_observed = NasProcedureObserved(
        procedure = NasProcedureObserved.Procedure.PROCEDURE_ATTACH_ACCEPT,
        net_type = NetType.NET_TYPE_LTE,
        layer = Layer.LAYER_GSM_MM,
        protected_ = true,
        auth_failure_cause = NasProcedureObserved.AuthFailureCause.AUTH_FAILURE_CAUSE_SYNCH_FAILURE,
        new_temp_id_assigned = false,
        paging_triggered = false,
        sor_result = NasProcedureObserved.SorResult.SOR_RESULT_NOT_PROVIDED,
    ),
    raw_refs = listOf(230L, 231L),
)

private fun rrcEventObserved(): NormalizedEvent = NormalizedEvent(
    seq = 24L,
    ts_elapsed_ns = 24000000500L,
    sim = 0,
    source = Source.SOURCE_OTA,
    confidence = Confidence.CONFIDENCE_HIGH,
    backend = "qualcomm",
    ts_wall_ms = 1767225624000L,
    schema_minor = 0,
    rrc_event_observed = RrcEventObserved(
        kind = RrcEventObserved.Kind.KIND_CONNECTION_RELEASE,
        net_type = NetType.NET_TYPE_LTE,
        pre_security = true,
        include_location_info = false,
        i_rnti_hash = IdHash(
            value_ = "e9391e25bda49ebc464855aa67a64a2f".decodeHex(),
        ),
        ta_value = 0,
        target_pci = 22,
        release_reason = 0,
    ),
)

private fun systemInfoObserved(): NormalizedEvent = NormalizedEvent(
    seq = 25L,
    ts_elapsed_ns = 25000000500L,
    sim = 1,
    source = Source.SOURCE_OTA,
    confidence = Confidence.CONFIDENCE_HIGH,
    backend = "qualcomm",
    ts_wall_ms = 1767225625000L,
    schema_minor = 1,
    system_info_observed = SystemInfoObserved(
        sib = "SIB1",
        cell = CellKey(
            net_type = NetType.NET_TYPE_LTE,
            mcc = "001",
            mnc = "01",
            tac_or_lac = 4660,
            cell_id = 26000017L,
            pci = 0,
            arfcn = 1850,
            band = "3",
            ntn = false,
        ),
        value_tag = 36,
        modification_paging_seen = true,
        legacy_priority_max = 16,
        serving_lte_priority_max = 0,
        neighbour_tacs = listOf(4661, 4662),
        neighbour_count = 4,
        barred = true,
        frequency_barred = true,
        chain_complete = false,
    ),
    raw_refs = listOf(250L, 251L),
)

private fun callStateChanged(): NormalizedEvent = NormalizedEvent(
    seq = 26L,
    ts_elapsed_ns = 26000000500L,
    sim = 0,
    source = Source.SOURCE_FW,
    confidence = Confidence.CONFIDENCE_HIGH,
    backend = "aosp",
    ts_wall_ms = 1767225626000L,
    schema_minor = 0,
    call_state_changed = CallStateChanged(
        call_hash = IdHash(
            value_ = "367089a813e1017b0202f64a2f99d5d7".decodeHex(),
        ),
        direction = CallStateChanged.Direction.DIRECTION_MO,
        state = CallStateChanged.State.STATE_ACTIVE,
        released_before_alert = true,
        ims = true,
        video = true,
        emergency = true,
        known_contact = false,
        disconnect_cause = 16,
    ),
)

private fun simFileChanged(): NormalizedEvent = NormalizedEvent(
    seq = 28L,
    ts_elapsed_ns = 28000000500L,
    sim = 0,
    source = Source.SOURCE_STK,
    confidence = Confidence.CONFIDENCE_MEDIUM,
    backend = "aosp",
    ts_wall_ms = 1767225628000L,
    schema_minor = 0,
    sim_file_changed = SimFileChanged(
        ef = SimFileChanged.Ef.EF_FPLMN,
        path = "3F00/7FFF/6F7B",
        old_sha256 = "ff875e86a4cf42226dea9d7ef403a30f3d3385e777678df9ca30179b2be55c4d".decodeHex(),
        new_sha256 = "b017334dce3a7743c81eb71a1bf7173fa3c18d0ae34ac47ae30e54963d433346".decodeHex(),
        after_refresh = true,
    ),
)

private fun suciProvisioning(): NormalizedEvent = NormalizedEvent(
    seq = 29L,
    ts_elapsed_ns = 29000000500L,
    sim = 1,
    source = Source.SOURCE_QMI,
    confidence = Confidence.CONFIDENCE_HIGH,
    backend = "qualcomm",
    ts_wall_ms = 1767225629000L,
    schema_minor = 1,
    suci_provisioning = SuciProvisioning(
        scheme_id = 14,
        hn_key_present = true,
        hn_key_id = 36,
        calc_on = SuciProvisioning.CalcOn.CALC_ON_USIM,
        sa_capable = true,
        pushed_to_nsa = false,
    ),
    raw_refs = listOf(290L, 291L),
)

private fun networkTimeObserved(): NormalizedEvent = NormalizedEvent(
    seq = 30L,
    ts_elapsed_ns = 30000000500L,
    sim = 0,
    source = Source.SOURCE_OTA,
    confidence = Confidence.CONFIDENCE_HIGH,
    backend = "qualcomm",
    ts_wall_ms = 1767225630000L,
    schema_minor = 0,
    network_time_observed = NetworkTimeObserved(
        tz_offset_quarter_hours = 22,
        dst = 4,
        delta_to_local_ms = -1500L,
        operator_name_len = 12,
        operator_name_malformed = true,
        odd_fields = listOf("tz", "dst"),
    ),
)

private fun cellAuthenticityVerdict(): NormalizedEvent = NormalizedEvent(
    seq = 31L,
    ts_elapsed_ns = 31000000500L,
    sim = 1,
    source = Source.SOURCE_OTA,
    confidence = Confidence.CONFIDENCE_HIGH,
    backend = "qualcomm",
    ts_wall_ms = 1767225631000L,
    schema_minor = 1,
    cell_authenticity_verdict = CellAuthenticityVerdict(
        cell = CellKey(
            net_type = NetType.NET_TYPE_LTE,
            mcc = "001",
            mnc = "01",
            tac_or_lac = 4660,
            cell_id = 26000017L,
            pci = 0,
            arfcn = 1850,
            band = "3",
            ntn = false,
        ),
        verdict = CellAuthenticityVerdict.Verdict.VERDICT_PASS,
        scheme = "test-scheme",
    ),
    raw_refs = listOf(310L, 311L),
)

private fun disallowedNetTypeHint(): NormalizedEvent = NormalizedEvent(
    seq = 32L,
    ts_elapsed_ns = 32000000500L,
    sim = 0,
    source = Source.SOURCE_OTA,
    confidence = Confidence.CONFIDENCE_HIGH,
    backend = "qualcomm",
    ts_wall_ms = 1767225632000L,
    schema_minor = 0,
    disallowed_net_type_hint = DisallowedNetTypeHint(
        plmn_mcc = "001",
        plmn_mnc = "01",
        net_types = listOf(NetType.NET_TYPE_GSM, NetType.NET_TYPE_UMTS),
    ),
)

private fun sensingConfig(): NormalizedEvent = NormalizedEvent(
    seq = 33L,
    ts_elapsed_ns = 33000000500L,
    sim = 1,
    source = Source.SOURCE_OTA,
    confidence = Confidence.CONFIDENCE_HIGH,
    backend = "qualcomm",
    ts_wall_ms = 1767225633000L,
    schema_minor = 1,
    sensing_config = SensingConfig(
        config_id = 14,
        purpose = "test-purpose",
    ),
    raw_refs = listOf(330L, 331L),
)

private fun aiModelActivation(): NormalizedEvent = NormalizedEvent(
    seq = 34L,
    ts_elapsed_ns = 34000000500L,
    sim = 0,
    source = Source.SOURCE_OTA,
    confidence = Confidence.CONFIDENCE_HIGH,
    backend = "qualcomm",
    ts_wall_ms = 1767225634000L,
    schema_minor = 0,
    ai_model_activation = AiModelActivation(
        model_id = "model-test",
        function = "beam-management",
        activated = true,
    ),
)

private fun ntnCell(): NormalizedEvent = NormalizedEvent(
    seq = 35L,
    ts_elapsed_ns = 35000000500L,
    sim = 1,
    source = Source.SOURCE_OTA,
    confidence = Confidence.CONFIDENCE_HIGH,
    backend = "qualcomm",
    ts_wall_ms = 1767225635000L,
    schema_minor = 1,
    ntn_cell = NtnCell(
        cell = CellKey(
            net_type = NetType.NET_TYPE_NTN_NR,
            mcc = "001",
            mnc = "01",
            tac_or_lac = 4660,
            cell_id = 900001L,
            pci = 17,
            arfcn = 2000,
            band = "n256",
            ntn = true,
        ),
        satellite_id = "sat-test-1",
        ta_reported = true,
        outside_sos = true,
    ),
    raw_refs = listOf(350L, 351L),
)

private fun sidelinkL2Id(): NormalizedEvent = NormalizedEvent(
    seq = 36L,
    ts_elapsed_ns = 36000000500L,
    sim = 0,
    source = Source.SOURCE_OTA,
    confidence = Confidence.CONFIDENCE_HIGH,
    backend = "qualcomm",
    ts_wall_ms = 1767225636000L,
    schema_minor = 0,
    sidelink_l2_id = SidelinkL2Id(
        l2_id_hash = IdHash(
            value_ = "38bcdd765d5b96ea2ae098464412e9f5".decodeHex(),
        ),
        changed = true,
    ),
)

private fun imsStatus(): NormalizedEvent = NormalizedEvent(
    seq = 37L,
    ts_elapsed_ns = 37000000500L,
    sim = 1,
    source = Source.SOURCE_FW,
    confidence = Confidence.CONFIDENCE_HIGH,
    backend = "aosp",
    ts_wall_ms = 1767225637000L,
    schema_minor = 1,
    ims_status = ImsStatus(
        registered = true,
        tech = ImsStatus.Tech.TECH_IWLAN,
        wifi_ssid_hash = IdHash(
            value_ = "e523c8316542ab420a38cf51abd7491e".decodeHex(),
        ),
        wifi_trusted = true,
        volte_enabled = true,
        vowifi_enabled = true,
    ),
    raw_refs = listOf(370L, 371L),
)

private fun ikeObserved(): NormalizedEvent = NormalizedEvent(
    seq = 38L,
    ts_elapsed_ns = 38000000500L,
    sim = 0,
    source = Source.SOURCE_IMS_LOG,
    confidence = Confidence.CONFIDENCE_LOW,
    backend = "qualcomm",
    ts_wall_ms = 1767225638000L,
    schema_minor = 0,
    ike_observed = IkeObserved(
        dh_group = 14,
        modp_bits = 25,
        epdg_fqdn = "epdg.example.invalid",
        dns_answers = listOf("192.0.2.1", "192.0.2.2"),
        dns_expected = true,
        known_static_key = true,
    ),
)

private fun egressObserved(): NormalizedEvent = NormalizedEvent(
    seq = 39L,
    ts_elapsed_ns = 39000000500L,
    sim = -1,
    source = Source.SOURCE_NFLOG,
    confidence = Confidence.CONFIDENCE_HIGH,
    backend = "app",
    ts_wall_ms = 1767225639000L,
    schema_minor = 1,
    egress_observed = EgressObserved(
        uid = 10123,
        package_ = "com.example.app",
        host = "example.invalid",
        port = 443,
        protocol = EgressObserved.Protocol.PROTOCOL_UDP,
        bytes = 6000000042L,
        cleartext_http = true,
        rule = "rule-sample",
    ),
    raw_refs = listOf(390L, 391L),
)

private fun carrierPrivilegeObserved(): NormalizedEvent = NormalizedEvent(
    seq = 40L,
    ts_elapsed_ns = 40000000500L,
    sim = -1,
    source = Source.SOURCE_HOOK,
    confidence = Confidence.CONFIDENCE_MEDIUM,
    backend = "app",
    ts_wall_ms = 1767225640000L,
    schema_minor = 0,
    carrier_privilege_observed = CarrierPrivilegeObserved(
        package_ = "com.example.app",
        signer_sha256 = "c253a7511b31ee87e6bb0005296fc7e56e118aa3dc773b7110789de3c01bc2f3".decodeHex(),
        rule_source = CarrierPrivilegeObserved.RuleSource.RULE_SOURCE_CARRIER_CONFIG,
        aosp_test_key = true,
        unknown_signer = true,
        read_privileged_phone_state = true,
    ),
)

private fun carrierMgmtSession(): NormalizedEvent = NormalizedEvent(
    seq = 42L,
    ts_elapsed_ns = 42000000500L,
    sim = 0,
    source = Source.SOURCE_HOOK,
    confidence = Confidence.CONFIDENCE_MEDIUM,
    backend = "app",
    ts_wall_ms = 1767225642000L,
    schema_minor = 0,
    carrier_mgmt_session = CarrierMgmtSession(
        kind = CarrierMgmtSession.Kind.KIND_OMA_DM,
        network_trusted = true,
        config_changes = listOf(CarrierMgmtSession.ConfigChange(key = "a_bool", before = "true", after = "false")),
        config_changes_total = 1,
    ),
)

private fun throughputObserved(): NormalizedEvent = NormalizedEvent(
    seq = 44L,
    ts_elapsed_ns = 44000000500L,
    sim = 0,
    source = Source.SOURCE_FW,
    confidence = Confidence.CONFIDENCE_MEDIUM,
    backend = "aosp",
    ts_wall_ms = 1767225644000L,
    schema_minor = 0,
    throughput_observed = ThroughputObserved(
        dl_kbps = 14,
        ul_kbps = 25,
        beam_failures = 36,
        window_ms = 47,
    ),
)

private fun positionObserved(): NormalizedEvent = NormalizedEvent(
    seq = 45L,
    ts_elapsed_ns = 45000000500L,
    sim = -1,
    source = Source.SOURCE_APP,
    confidence = Confidence.CONFIDENCE_HIGH,
    backend = "app",
    ts_wall_ms = 1767225645000L,
    schema_minor = 1,
    position_observed = PositionObserved(
        provider = PositionObserved.Provider.PROVIDER_NETWORK_LPP,
        lat_e7 = 10000000,
        lon_e7 = 20000000,
        accuracy_m = 15,
        valid = true,
    ),
    raw_refs = listOf(450L, 451L),
)

private fun pipelineHealth(): NormalizedEvent = NormalizedEvent(
    seq = 46L,
    ts_elapsed_ns = 46000000500L,
    sim = -1,
    source = Source.SOURCE_BRIDGE,
    confidence = Confidence.CONFIDENCE_HIGH,
    backend = "qualcomm",
    ts_wall_ms = 1767225646000L,
    schema_minor = 0,
    pipeline_health = PipelineHealth(
        component = PipelineHealth.Component.COMPONENT_DIAG_STREAM,
        component_id = "diag-stream-0",
        state = PipelineHealth.State.STATE_SILENT,
        detail_code = "ok",
        since_elapsed_ns = 5000015L,
    ),
)

private fun modemBuildInfo(): NormalizedEvent = NormalizedEvent(
    seq = 47L,
    ts_elapsed_ns = 47000000500L,
    sim = -1,
    source = Source.SOURCE_BRIDGE,
    confidence = Confidence.CONFIDENCE_HIGH,
    backend = "qualcomm",
    ts_wall_ms = 1767225647000L,
    schema_minor = 1,
    modem_build_info = ModemBuildInfo(
        ext_build_id = "MPSS.TEST.1.0",
        baseband_version = "TEST-BB-1.0",
        qdb_sha256 = "d5d9633e3b6438db257127100404e0db43e1cb6791ddff799f50c871e772d57f".decodeHex(),
        qdb_matched = true,
        f3_map_id = "f3map-test",
    ),
    raw_refs = listOf(470L, 471L),
)

private fun enforcementEvent(): NormalizedEvent = NormalizedEvent(
    seq = 49L,
    ts_elapsed_ns = 49000000500L,
    sim = -1,
    source = Source.SOURCE_APP,
    confidence = Confidence.CONFIDENCE_HIGH,
    backend = "app",
    ts_wall_ms = 1767225649000L,
    schema_minor = 1,
    enforcement_event = EnforcementEvent(
        feature_id = "block_2g",
        action_id = "set_network_type",
        txn_id = 3000000021L,
        phase = EnforcementEvent.Phase.PHASE_ABORTED,
        target = "network-type",
    ),
    raw_refs = listOf(490L, 491L),
)

private fun contextNote(): NormalizedEvent = NormalizedEvent(
    seq = 50L,
    ts_elapsed_ns = 50000000500L,
    sim = -1,
    source = Source.SOURCE_APP,
    confidence = Confidence.CONFIDENCE_HIGH,
    backend = "app",
    ts_wall_ms = 1767225650000L,
    schema_minor = 0,
    context_note = ContextNote(
        label = "sample",
        start_elapsed_ns = 2000006L,
        end_elapsed_ns = 3000009L,
    ),
)

private fun monitoringGap(): NormalizedEvent = NormalizedEvent(
    seq = 51L,
    ts_elapsed_ns = 51000000500L,
    sim = -1,
    source = Source.SOURCE_BRIDGE,
    confidence = Confidence.CONFIDENCE_HIGH,
    backend = "qualcomm",
    ts_wall_ms = 1767225651000L,
    schema_minor = 1,
    monitoring_gap = MonitoringGap(
        start_elapsed_ns = 1000003L,
        end_elapsed_ns = 2000006L,
        reason = MonitoringGap.Reason.REASON_MASK_LOST,
    ),
    raw_refs = listOf(510L, 511L),
)

private fun decoderStats(): NormalizedEvent = NormalizedEvent(
    seq = 52L,
    ts_elapsed_ns = 52000000500L,
    sim = -1,
    source = Source.SOURCE_BRIDGE,
    confidence = Confidence.CONFIDENCE_HIGH,
    backend = "qualcomm",
    ts_wall_ms = 1767225652000L,
    schema_minor = 0,
    decoder_stats = DecoderStats(
        window_ms = 14,
        f3_total = 25,
        f3_unmatched = 36,
        f3_stripped = 47,
        meta_total = 58,
    ),
)

private fun radioPowerChanged(): NormalizedEvent = NormalizedEvent(
    seq = 53L,
    ts_elapsed_ns = 53000000500L,
    sim = -1,
    source = Source.SOURCE_FW,
    confidence = Confidence.CONFIDENCE_HIGH,
    backend = "aosp",
    ts_wall_ms = 1767225653000L,
    schema_minor = 1,
    radio_power_changed = RadioPowerChanged(
        airplane_mode = true,
        radio_on = true,
        cause = RadioPowerChanged.Cause.CAUSE_USER,
    ),
    raw_refs = listOf(530L, 531L),
)

private fun deviceActivityChanged(): NormalizedEvent = NormalizedEvent(
    seq = 55L,
    ts_elapsed_ns = 55000000500L,
    sim = 0,
    source = Source.SOURCE_FW,
    confidence = Confidence.CONFIDENCE_HIGH,
    backend = "aosp",
    ts_wall_ms = 1767225655000L,
    schema_minor = 1,
    device_activity_changed = DeviceActivityChanged(
        screen = DeviceActivityChanged.Screen.SCREEN_OFF,
        data_activity = DeviceActivityChanged.DataActivity.DATA_ACTIVITY_IDLE,
    ),
    raw_refs = listOf(550L, 551L),
)

private fun genericEvent(): NormalizedEvent = NormalizedEvent(
    seq = 54L,
    ts_elapsed_ns = 54000000500L,
    sim = 0,
    source = Source.SOURCE_F3,
    confidence = Confidence.CONFIDENCE_MEDIUM,
    backend = "qualcomm",
    ts_wall_ms = 1767225654000L,
    schema_minor = 0,
    generic_event = GenericEvent(
        type = "vendor.example.event",
        fields = mapOf("beta" to "two", "alpha" to "one").toSortedMap(),
    ),
)
