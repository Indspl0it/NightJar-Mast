package dev.nightjar.mast.context.state

import dev.nightjar.mast.core.api.model.detection.NegotiatedAlgorithms
import dev.nightjar.mast.core.api.model.detection.knownOrNull
import dev.nightjar.mast.dal.api.model.Plmn
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.CellObserved
import nightjar.contract.v1.EnforcementEvent
import nightjar.contract.v1.ModemCrash
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NetTypeChanged
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RadioPowerChanged
import nightjar.contract.v1.RegistrationState
import nightjar.contract.v1.RejectReceived
import nightjar.contract.v1.SecurityModeObserved
import nightjar.contract.v1.SecurityState
import nightjar.contract.v1.SimChanged

/**
 * Applies normalized events to a [ContextRecord]. It is a pure function: the same record and event
 * always give the same result, and it never throws on event content. A value that an event does
 * not know stays as it was.
 *
 * @param netTypeActionIds the enforcement action IDs that change the allowed network types. Their
 *   applied, committed and reverted steps count as network type changes that NightJar made.
 */
class ContextReducer(
    private val netTypeActionIds: Set<String> = DEFAULT_NET_TYPE_ACTIONS,
) {
    /**
     * Returns [record] after [event]. An event for another SIM changes nothing. A device-wide
     * event (SIM -1) applies to every SIM.
     */
    fun reduce(record: ContextRecord, event: NormalizedEvent): ContextRecord {
        if (event.sim != record.sim.index && event.sim != DEVICE_SIM) return record
        val at = event.ts_elapsed_ns
        var next = record
        val security = SecurityStateMachine.next(record.securityState?.value, event, record.netType?.value)
        if (security != record.securityState?.value || isSecurityEvent(event)) {
            next = next.copy(securityState = security?.let { Stamped(it, at) })
        }
        if (record.lastAttachTrigger == null && record.lastEventNs == null && at in 0..BOOT_WINDOW_NS) {
            // The first event soon after boot: the phone attached because it started.
            next = next.copy(lastAttachTrigger = Stamped(AttachTrigger.BOOT, 0L))
        }
        next = applyBody(next, event, at)
        val movedTo2g = record.netType?.value != NetType.NET_TYPE_GSM && next.netType?.value == NetType.NET_TYPE_GSM
        val alreadyNone = next.securityState?.value == SecurityState.SECURITY_STATE_NONE
        if (movedTo2g && event.security_mode_observed == null && !alreadyNone) {
            // A cell or registration report showed the move to 2G: security waits for the 2G
            // ciphering indication.
            next = next.copy(securityState = Stamped(SecurityState.SECURITY_STATE_NONE, at))
        }
        if (next === record) return record
        return next.copy(lastEventNs = maxOf(at, record.lastEventNs ?: at))
    }

    private fun applyBody(record: ContextRecord, event: NormalizedEvent, at: Long): ContextRecord {
        event.cell_observed?.let { return onCell(record, it, at) }
        event.net_type_changed?.let { return onNetTypeChanged(record, it, at) }
        event.registration_state?.let { return onRegistration(record, it, at) }
        event.reject_received?.let { return onReject(record, it, at) }
        event.security_mode_observed?.let { return onSecurityMode(record, it, at) }
        event.enforcement_event?.let { return onEnforcement(record, it, at) }
        event.modem_crash?.let { crash ->
            val restarted = crash.to_state == ModemCrash.ModemState.MODEM_STATE_RUNNING &&
                SecurityStateMachine.isModemRestart(crash)
            return if (restarted) record.copy(lastAttachTrigger = Stamped(AttachTrigger.MODEM_RESTART, at)) else record
        }
        event.radio_power_changed?.let { return onRadioPower(record, it, at) }
        event.sim_changed?.let { return onSimChanged(record, it, at) }
        return record
    }

    /** Records the home network. It is kept in memory only. */
    fun withHomePlmn(record: ContextRecord, home: Plmn?): ContextRecord = record.copy(homePlmn = home)

    private fun isSecurityEvent(event: NormalizedEvent): Boolean =
        event.nas_procedure_observed != null || event.security_mode_observed != null

    private fun onCell(record: ContextRecord, cell: CellObserved, at: Long): ContextRecord {
        if (!cell.serving) return record
        val key = cell.cell
        var next = record
        if (key != null) {
            val type = key.net_type.knownOrNull()
            next = next.copy(
                cellKey = Stamped(key, at),
                // The contract field is unsigned 32 bit. Kotlin reads it as a signed Int.
                tac = Stamped(key.tac_or_lac.toLong() and UINT32_MASK, at),
                arfcn = key.arfcn?.let { Stamped(it, at) } ?: next.arfcn,
                band = key.band.takeIf { it.isNotBlank() }?.let { Stamped(it, at) } ?: next.band,
            )
            if (type != null) next = withNetType(next, type, at)
            plmnOf(key)?.let { plmn ->
                next = next.copy(servingPlmn = Stamped(plmn, at), countryMcc = Stamped(plmn.mcc, at))
            }
        }
        val rsrp = cell.rsrp.takeIf { it != ABSENT && it in RSRP_RANGE }
        val sinr = cell.sinr.takeIf { it != ABSENT && it in SINR_RANGE }
        if (rsrp != null) {
            next = next.copy(rsrpDbm = Stamped(rsrp, at))
            val type = next.netType?.value
            if (type != null) {
                next = next.copy(signalHistory = addSample(next.signalHistory, SignalSample(at, rsrp, type)))
            }
        }
        if (sinr != null) next = next.copy(sinrDb = Stamped(sinr.toDouble(), at))
        return next
    }

    private fun onNetTypeChanged(record: ContextRecord, change: NetTypeChanged, at: Long): ContextRecord {
        var next = record
        val to = change.to_net_type.knownOrNull()
        if (to != null) next = withNetType(next, to, at)
        val source = when (change.reason) {
            NetTypeChanged.Reason.REASON_USER_POLICY -> OwnChangeSource.USER
            NetTypeChanged.Reason.REASON_NIGHTJAR_ACTION -> OwnChangeSource.NIGHTJAR
            else -> null
        }
        if (source != null) {
            next = next.copy(ownNetTypeChanges = addOwnChange(next.ownNetTypeChanges, OwnNetTypeChange(at, source)))
        }
        return next
    }

    private fun withNetType(record: ContextRecord, type: NetType, at: Long): ContextRecord {
        val before = record.netType?.value
        val lostHigh = before in HIGH_NET_TYPES && type !in HIGH_NET_TYPES
        return record.copy(
            netType = Stamped(type, at),
            lastHighNetTypeLossNs = if (lostHigh) at else record.lastHighNetTypeLossNs,
        )
    }

    private fun onRegistration(record: ContextRecord, reg: RegistrationState, at: Long): ContextRecord {
        val state = reg.state.knownOrNull() ?: return record
        var next = record.copy(registrationState = Stamped(state, at))
        val roamingState = state == RegistrationState.State.STATE_REGISTERED_ROAMING
        if (state == RegistrationState.State.STATE_REGISTERED_HOME || roamingState) {
            next = next.copy(roaming = Stamped(roamingState || reg.roaming, at))
            plmnOrNull(reg.plmn_mcc, reg.plmn_mnc)?.let { plmn ->
                next = next.copy(servingPlmn = Stamped(plmn, at), countryMcc = Stamped(plmn.mcc, at))
            }
        }
        reg.net_type.knownOrNull()?.let { next = withNetType(next, it, at) }
        val lost = state in SecurityStateMachine.REGISTRATION_LOSS
        val registered = state in REGISTERED
        return when {
            lost && !next.disconnected -> {
                val (bounded, dropped) = boundDisconnects(next.disconnects + Disconnect(at, null), at)
                next.copy(disconnects = bounded, droppedDisconnects = next.droppedDisconnects + dropped)
            }
            registered && next.disconnected -> closeDisconnect(next, at)
            else -> {
                val (bounded, dropped) = boundDisconnects(next.disconnects, at)
                next.copy(disconnects = bounded, droppedDisconnects = next.droppedDisconnects + dropped)
            }
        }
    }

    private fun closeDisconnect(record: ContextRecord, at: Long): ContextRecord {
        val open = record.disconnects.last()
        val closed = Disconnect(open.startNs, maxOf(at, open.startNs))
        val list = record.disconnects.dropLast(1) + closed
        val long = (closed.durationNs ?: 0L) >= ContextTiming.LONG_DISCONNECT_NS
        val (bounded, dropped) = boundDisconnects(list, at)
        return record.copy(
            disconnects = bounded,
            droppedDisconnects = record.droppedDisconnects + dropped,
            lastLongDisconnect = if (long) closed else record.lastLongDisconnect,
        )
    }

    /** Drops finished disconnections older than one hour, then the oldest over the size limit. */
    private fun boundDisconnects(list: List<Disconnect>, at: Long): Pair<List<Disconnect>, Long> {
        val recent = list.filter { it.endNs == null || at - it.startNs <= ContextTiming.DISCONNECT_WINDOW_NS }
        val over = (recent.size - ContextTiming.MAX_DISCONNECTS).coerceAtLeast(0)
        return recent.drop(over) to over.toLong()
    }

    private fun onReject(record: ContextRecord, reject: RejectReceived, at: Long): ContextRecord {
        val protection = when (reject.protection) {
            RejectReceived.Protection.PROTECTION_PROTECTED -> RejectProtection.PROTECTED
            RejectReceived.Protection.PROTECTION_UNPROTECTED -> RejectProtection.UNPROTECTED
            // The older field: true means protected, false is the same as unset, so it is unknown.
            RejectReceived.Protection.PROTECTION_UNSPECIFIED ->
                if (reject.protected_) RejectProtection.PROTECTED else null
        }
        return record.copy(
            lastReject = RejectInfo(
                cause = reject.cause.takeIf { it != 0 },
                protection = protection,
                procedure = reject.procedure.knownOrNull(),
                atNs = at,
            ),
        )
    }

    private fun onSecurityMode(record: ContextRecord, smc: SecurityModeObserved, at: Long): ContextRecord {
        if (!smc.accepted && smc.ciphering_on == null) return record
        val layer = smc.layer.knownOrNull() ?: return record
        val type = smc.net_type.knownOrNull() ?: record.netType?.value ?: return record
        val algorithms = NegotiatedAlgorithms(cipher = smc.enc_alg.knownOrNull(), integrity = smc.int_alg.knownOrNull())
        val key = AlgorithmKey(layer, type)
        val map = LinkedHashMap(record.algorithms)
        map.remove(key)
        map[key] = Stamped(algorithms, at)
        while (map.size > ContextTiming.MAX_ALGORITHM_ENTRIES) map.remove(map.keys.first())
        return record.copy(algorithms = map)
    }

    private fun onEnforcement(record: ContextRecord, step: EnforcementEvent, at: Long): ContextRecord {
        if (step.action_id !in netTypeActionIds || step.phase !in OWN_CHANGE_PHASES) return record
        val change = OwnNetTypeChange(at, OwnChangeSource.NIGHTJAR)
        return record.copy(ownNetTypeChanges = addOwnChange(record.ownNetTypeChanges, change))
    }

    private fun onRadioPower(record: ContextRecord, power: RadioPowerChanged, at: Long): ContextRecord =
        if (!power.airplane_mode && power.radio_on) {
            record.copy(lastAttachTrigger = Stamped(AttachTrigger.AIRPLANE_OFF, at))
        } else {
            record
        }

    private fun onSimChanged(record: ContextRecord, change: SimChanged, at: Long): ContextRecord =
        when (change.change) {
            SimChanged.Change.CHANGE_INSERTED,
            SimChanged.Change.CHANGE_ESIM_PROFILE_ENABLED,
            SimChanged.Change.CHANGE_ICCID_CHANGED,
            SimChanged.Change.CHANGE_IMSI_CHANGED,
            -> record.copy(lastAttachTrigger = Stamped(AttachTrigger.SIM_INSERTED, at))
            else -> record
        }

    private fun addSample(list: List<SignalSample>, sample: SignalSample): List<SignalSample> {
        val recent = list.filter { sample.atNs - it.atNs <= ContextTiming.SIGNAL_WINDOW_NS } + sample
        return recent.takeLast(ContextTiming.MAX_SIGNAL_SAMPLES)
    }

    private fun addOwnChange(list: List<OwnNetTypeChange>, change: OwnNetTypeChange): List<OwnNetTypeChange> {
        val recent = list.filter { change.atNs - it.atNs <= ContextTiming.OWN_CHANGE_WINDOW_NS } + change
        return recent.takeLast(ContextTiming.MAX_OWN_CHANGES)
    }

    private fun plmnOf(key: CellKey): Plmn? = plmnOrNull(key.mcc, key.mnc)

    private fun plmnOrNull(mcc: String, mnc: String): Plmn? =
        if (mcc.length == 3 && mcc.all { it in '0'..'9' } && mnc.length in 2..3 && mnc.all { it in '0'..'9' }) {
            Plmn(mcc, mnc)
        } else {
            null
        }

    companion object {
        /** The SIM index of a device-wide event. */
        const val DEVICE_SIM: Int = -1

        /** The actions that change the allowed network types. */
        val DEFAULT_NET_TYPE_ACTIONS: Set<String> = setOf("block_2g", "block_3g")

        /** Events within 2 minutes after boot count as the boot attach. */
        const val BOOT_WINDOW_NS: Long = 2L * 60 * 1_000_000_000

        private const val ABSENT: Int = Int.MIN_VALUE
        private const val UINT32_MASK: Long = 0xFFFF_FFFFL
        private val RSRP_RANGE = -156..-31
        private val SINR_RANGE = -23..40

        private val HIGH_NET_TYPES = setOf(NetType.NET_TYPE_LTE, NetType.NET_TYPE_NR_NSA, NetType.NET_TYPE_NR_SA)

        private val REGISTERED = setOf(
            RegistrationState.State.STATE_REGISTERED_HOME,
            RegistrationState.State.STATE_REGISTERED_ROAMING,
            RegistrationState.State.STATE_CONNECTED,
            RegistrationState.State.STATE_IDLE,
        )

        private val OWN_CHANGE_PHASES = setOf(
            EnforcementEvent.Phase.PHASE_APPLIED,
            EnforcementEvent.Phase.PHASE_COMMITTED,
            EnforcementEvent.Phase.PHASE_REVERTED,
        )
    }
}
