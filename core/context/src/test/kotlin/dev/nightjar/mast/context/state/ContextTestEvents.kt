package dev.nightjar.mast.context.state

import nightjar.contract.v1.CellKey
import nightjar.contract.v1.CellObserved
import nightjar.contract.v1.CipherAlg
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.EnforcementEvent
import nightjar.contract.v1.IntegrityAlg
import nightjar.contract.v1.Layer
import nightjar.contract.v1.ModemCrash
import nightjar.contract.v1.MonitoringGap
import nightjar.contract.v1.NasProcedureObserved
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NetTypeChanged
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RadioPowerChanged
import nightjar.contract.v1.RegistrationState
import nightjar.contract.v1.RejectReceived
import nightjar.contract.v1.RrcEventObserved
import nightjar.contract.v1.SecurityModeObserved
import nightjar.contract.v1.SimChanged
import nightjar.contract.v1.Source

internal const val SECOND_NS = 1_000_000_000L
internal const val MINUTE_NS = 60 * SECOND_NS

/** Synthetic events. The PLMN is the test network 001-01. */
internal object Ev {
    private var seq = 0L

    private fun base(sim: Int, atNs: Long) = NormalizedEvent(
        seq = ++seq,
        ts_elapsed_ns = atNs,
        sim = sim,
        source = Source.SOURCE_OTA,
        confidence = Confidence.CONFIDENCE_HIGH,
        backend = "qualcomm",
    )

    fun authRequest(atNs: Long, sim: Int = 0) = base(sim, atNs).copy(
        nas_procedure_observed = NasProcedureObserved(
            procedure = NasProcedureObserved.Procedure.PROCEDURE_AUTH_REQUEST,
        ),
    )

    fun nasSmc(
        atNs: Long,
        integrity: IntegrityAlg = IntegrityAlg.INTEGRITY_ALG_EIA2,
        accepted: Boolean = true,
        sim: Int = 0,
    ) = base(sim, atNs).copy(
        security_mode_observed = SecurityModeObserved(
            layer = Layer.LAYER_NAS,
            net_type = NetType.NET_TYPE_LTE,
            enc_alg = CipherAlg.CIPHER_ALG_EEA2,
            int_alg = integrity,
            accepted = accepted,
        ),
    )

    fun asSmc(atNs: Long, sim: Int = 0, cipher: CipherAlg = CipherAlg.CIPHER_ALG_EEA2) = base(sim, atNs).copy(
        security_mode_observed = SecurityModeObserved(
            layer = Layer.LAYER_AS,
            net_type = NetType.NET_TYPE_LTE,
            enc_alg = cipher,
            int_alg = IntegrityAlg.INTEGRITY_ALG_EIA2,
            accepted = true,
        ),
    )

    fun gsmCipher(atNs: Long, on: Boolean, sim: Int = 0) = base(sim, atNs).copy(
        security_mode_observed = SecurityModeObserved(
            layer = Layer.LAYER_GSM_RR,
            net_type = NetType.NET_TYPE_GSM,
            enc_alg = if (on) CipherAlg.CIPHER_ALG_A5_3 else CipherAlg.CIPHER_ALG_A5_0,
            ciphering_on = on,
        ),
    )

    fun rrc(atNs: Long, kind: RrcEventObserved.Kind, sim: Int = 0) = base(sim, atNs).copy(
        rrc_event_observed = RrcEventObserved(kind = kind, net_type = NetType.NET_TYPE_LTE),
    )

    fun netType(
        atNs: Long,
        from: NetType,
        to: NetType,
        reason: NetTypeChanged.Reason = NetTypeChanged.Reason.REASON_RESELECTION,
        sim: Int = 0,
    ) = base(sim, atNs).copy(net_type_changed = NetTypeChanged(from_net_type = from, to_net_type = to, reason = reason))

    fun registration(
        atNs: Long,
        state: RegistrationState.State,
        sim: Int = 0,
        roaming: Boolean = false,
        mcc: String = "001",
        mnc: String = "01",
        netType: NetType = NetType.NET_TYPE_LTE,
    ) = base(sim, atNs).copy(
        registration_state = RegistrationState(
            state = state,
            net_type = netType,
            plmn_mcc = mcc,
            plmn_mnc = mnc,
            roaming = roaming,
            sim_present = true,
        ),
    )

    fun cell(
        atNs: Long,
        rsrp: Int = -95,
        sinr: Int = 12,
        sim: Int = 0,
        netType: NetType = NetType.NET_TYPE_LTE,
        serving: Boolean = true,
    ) = base(sim, atNs).copy(
        cell_observed = CellObserved(
            cell = CellKey(
                net_type = netType,
                mcc = "001",
                mnc = "01",
                tac_or_lac = 4660,
                cell_id = 256L,
                pci = 17,
                arfcn = 1300,
                band = "B3",
            ),
            serving = serving,
            registered = true,
            rsrp = rsrp,
            sinr = sinr,
            rsrq = Int.MIN_VALUE,
            rssi = Int.MIN_VALUE,
        ),
    )

    fun reject(
        atNs: Long,
        protection: RejectReceived.Protection,
        legacy: Boolean = false,
        cause: Int = 7,
        sim: Int = 0,
    ) = base(sim, atNs).copy(
        reject_received = RejectReceived(
            procedure = RejectReceived.Procedure.PROCEDURE_TAU,
            cause = cause,
            protected_ = legacy,
            net_type = NetType.NET_TYPE_LTE,
            protection = protection,
        ),
    )

    fun modem(atNs: Long, from: ModemCrash.ModemState, to: ModemCrash.ModemState) = base(-1, atNs).copy(
        modem_crash = ModemCrash(subsystem = "mss", from_state = from, to_state = to),
    )

    fun gap(atNs: Long) = base(-1, atNs).copy(
        monitoring_gap = MonitoringGap(
            start_elapsed_ns = atNs - SECOND_NS,
            end_elapsed_ns = atNs,
            reason = MonitoringGap.Reason.REASON_BRIDGE_DOWN,
        ),
    )

    fun enforcement(atNs: Long, actionId: String, phase: EnforcementEvent.Phase, sim: Int = 0) = base(sim, atNs).copy(
        enforcement_event = EnforcementEvent(feature_id = actionId, action_id = actionId, txn_id = 1L, phase = phase),
    )

    fun radio(atNs: Long, airplane: Boolean, on: Boolean) = base(-1, atNs).copy(
        radio_power_changed = RadioPowerChanged(airplane_mode = airplane, radio_on = on),
    )

    fun sim(atNs: Long, change: SimChanged.Change, sim: Int = 0) = base(sim, atNs).copy(
        sim_changed = SimChanged(change = change),
    )
}
