package dev.nightjar.mast.backend.aosp.telephony

import dev.nightjar.mast.backend.aosp.nfw.EventStamper
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.CellObserved
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NetTypeChanged
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.NtnCell
import nightjar.contract.v1.RegistrationState

/**
 * Turns the framework callbacks of one SIM into cell, network type and registration events.
 *
 * One instance serves one subscription in one SIM slot. It is not thread-safe: the collector
 * calls it from the one coroutine that collects the callbacks of that SIM, so the events of a
 * SIM keep the order of its callbacks.
 *
 * - Cells: each report publishes the cells that are new or changed since they were last
 *   published. A cell whose values did not change is not published again. At most [MAX_CELLS]
 *   cells per report and per memory are kept.
 * - Serving cell: the primary serving cell of the report, else the registered cell (in idle mode
 *   the camped cell has connection status "none"). When the report has neither, the cell of the
 *   registered record of the service state is the serving cell.
 * - Signal: a signal-strength callback updates the serving cell and publishes it when a value
 *   changed.
 * - Bandwidth: the serving cell takes the downlink bandwidth of the primary physical channel of
 *   its network type. When the framework reports physical channels but none has a bandwidth (all
 *   zero), the cell has no bandwidth. Only when no physical channel is reported does an LTE
 *   cell use the bandwidth of its identity.
 * - Network type: one value for data (display info with the 5G override, else the
 *   packet-switched registration) and one for voice (the circuit-switched registration). A change
 *   of either publishes a network type change. Its reason is "NightJar action" when NightJar
 *   changed the allowed network types of the SIM within [SELF_INDUCED_WINDOW_NANOS], "user
 *   policy" when the collector saw the allowed network types change in that time (the user, the
 *   shell or another app), "no service" when the new type is none, and unknown otherwise.
 * - Registration: each change of the service state publishes the registration state. When the SIM
 *   returns to normal service after a time without it (airplane mode, no service, searching,
 *   emergency only), the duration field holds the length of that whole time. On other state
 *   changes it holds the time in the previous state. It is 0 on the first event of a SIM and when
 *   only another field changed. `data_registered` is true only when the framework reports a
 *   registered packet-switched cellular record. It is false both when that record is not
 *   registered and when the framework reports no such record, so false does not prove that data
 *   is down. `detach_cause` holds the framework reject cause (1 to 255) of a record that is not
 *   registered, only while the SIM is not registered.
 * - Satellite cell: while the service state says that the SIM uses a satellite (NTN) network
 *   (Android 15 and later), a satellite-cell event names the serving cell. It is published again
 *   only when the cell or the service kind changes, and the next satellite time publishes again.
 *   The framework gives no satellite ID and no timing advance for it, so the satellite ID is
 *   empty and "timing advance reported" is false. "Outside SOS" is true when the SIM has normal
 *   service on the satellite, false when it has emergency service only.
 */
internal class SimTelephonyTracker(
    private val slot: Int,
    private val stamper: EventStamper,
    private val selfInduced: SelfInducedNetTypeWindow,
) {
    private val published = object : LinkedHashMap<CellKey, CellObserved>(INITIAL_CAPACITY, LOAD_FACTOR, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CellKey, CellObserved>?): Boolean =
            size > MAX_CELLS
    }
    private val publishedAtNanos = HashMap<CellKey, Long>()
    private var clockNanos: Long = 0L
    private var serving: CellObserved? = null
    private var reportHasServing: Boolean = false
    private var neighbourCount: Int = 0
    private var servingIdentityBandwidth: Int? = null
    private var channels: List<RawChannel>? = null

    private var service: RawServiceState? = null
    private var display: TelephonyUpdate.Display? = null
    private var dataNetType: NetType? = null
    private var voiceNetType: NetType? = null
    private var allowedTypes: Map<Int, Long>? = null
    private var allowedChangedAtNanos: Long? = null

    private var registration: RegistrationState? = null
    private var stateSinceNanos: Long = 0L
    private var disconnectedSinceNanos: Long? = null
    private var lastNtn: NtnCell? = null

    /** Returns the events for one framework callback, in publishing order. */
    fun onUpdate(update: TelephonyUpdate, nowNanos: Long): List<NormalizedEvent> {
        clockNanos = nowNanos
        return handle(update, nowNanos)
    }

    private fun handle(update: TelephonyUpdate, nowNanos: Long): List<NormalizedEvent> = when (update) {
        is TelephonyUpdate.Cells -> onCells(update.cells) + listOfNotNull(ntnEvent())
        is TelephonyUpdate.Signals -> listOfNotNull(onSignals(update.signals))
        is TelephonyUpdate.Channels -> listOfNotNull(onChannels(update.channels))
        is TelephonyUpdate.Service -> {
            service = update.state
            netTypeEvents(nowNanos) +
                listOfNotNull(registrationEvent(nowNanos), registeredCellEvent(serving), ntnEvent())
        }
        is TelephonyUpdate.Display -> {
            display = update
            netTypeEvents(nowNanos)
        }
        is TelephonyUpdate.Listeners -> emptyList()
    }

    /**
     * Takes the allowed network types of the SIM, read just before a service state or display
     * callback. [types] maps each reason to its network type bit mask, or is null when they could
     * not be read. The first read is the baseline. A later read that differs records a change at
     * [nowNanos].
     */
    fun onAllowedNetworkTypes(types: Map<Int, Long>?, nowNanos: Long) {
        if (types == null) return
        val previous = allowedTypes
        allowedTypes = types
        if (previous != null && previous != types) allowedChangedAtNanos = nowNanos
    }

    private fun onCells(reported: List<RawCell>): List<NormalizedEvent> {
        val cells = reported.take(MAX_CELLS)
        // 5G non-standalone: the phone is registered on LTE and the NR cell is a secondary leg.
        val onLte = cells.any { it is RawCell.Lte && it.registered }
        val nrNetType = if (onLte) NetType.NET_TYPE_NR_NSA else NetType.NET_TYPE_NR_SA
        val servingCell = CellInfoMapper.servingOf(cells)
        neighbourCount = cells.count { it !== servingCell && it.connection != ConnectionStatus.SECONDARY }
        reportHasServing = servingCell != null
        servingIdentityBandwidth = (servingCell as? RawCell.Lte)?.bandwidthKhz
        val previous = serving
        serving = null
        val events = ArrayList<NormalizedEvent>(cells.size + 1)
        for (cell in cells) {
            val observed = if (cell === servingCell) {
                val key = CellInfoMapper.keyOf(cell, nrNetType)
                CellInfoMapper.map(cell, nrNetType, servingBandwidth(key), neighbourCount, serving = true)
            } else {
                CellInfoMapper.map(cell, nrNetType, serving = false)
            }
            if (cell === servingCell) serving = observed
            publish(observed)?.let(events::add)
        }
        if (servingCell == null) registeredCellEvent(previous)?.let(events::add)
        return events
    }

    /** The cell identity that the service state names as the registered cell, or null. */
    fun registeredCellKey(): CellKey? = service?.registeredCell?.let { CellInfoMapper.keyOf(it) }

    /**
     * The serving cell from the registered record of the service state, for a SIM whose cell
     * reports name no serving cell. On a dual-SIM phone the framework often reports only stale
     * neighbour cells for the SIM that does not carry data, while its service state still names
     * the cell it is registered on. Null when the last cell report had a serving cell, when the SIM
     * is not registered, or when the service state has no cell.
     *
     * The record has no signal values. When [previous] is the same cell, it stays the serving cell
     * with the signal values that the signal callbacks gave it. Nothing is published, except the
     * keepalive of an unchanged serving cell.
     */
    private fun registeredCellEvent(previous: CellObserved?): NormalizedEvent? {
        if (reportHasServing) return null
        val state = service ?: return null
        if (!registrationStateOf(state).isRegistered()) return null
        val cell = state.registeredCell ?: return null
        val key = CellInfoMapper.keyOf(cell)
        if (previous != null && previous.cell == key) {
            serving = previous
            // Unchanged: only the keepalive can publish it again.
            return publish(previous)
        }
        val observed = CellInfoMapper.map(
            cell = cell,
            bandwidthKhz = servingBandwidth(key),
            neighbourCount = neighbourCount,
            serving = true,
        )
        serving = observed
        return publish(observed)
    }

    private fun onSignals(signals: List<RawSignal>): NormalizedEvent? {
        val current = serving ?: return null
        val cell = current.cell ?: return null
        val signal = signals.firstOrNull { CellInfoMapper.signalFits(cell, it) } ?: return null
        val updated = CellInfoMapper.withSignal(current, signal)
        serving = updated
        return publish(updated)
    }

    private fun onChannels(reported: List<RawChannel>): NormalizedEvent? {
        channels = reported.take(MAX_CELLS)
        val current = serving ?: return null
        val cell = current.cell ?: return null
        val updated = current.copy(bandwidth_khz = servingBandwidth(cell))
        serving = updated
        return publish(updated)
    }

    private fun servingBandwidth(cell: CellKey): Int? {
        val family = channels?.filter { channelFits(it, cell) }.orEmpty()
        if (family.isNotEmpty()) {
            val primary = family.filter {
                it.connection == ConnectionStatus.PRIMARY || it.connection == ConnectionStatus.UNKNOWN
            }
            val match = primary.firstOrNull { channel ->
                val cellPci = cell.pci
                cellPci == null || channel.pci !in CHANNEL_PCI || channel.pci == cellPci
            }
            return match?.bandwidthDownlinkKhz?.takeIf { it in CellInfoMapper.BANDWIDTH_KHZ }
        }
        if (cell.net_type != NetType.NET_TYPE_LTE) return null
        return servingIdentityBandwidth?.takeIf { it in CellInfoMapper.BANDWIDTH_KHZ }
    }

    private fun channelFits(channel: RawChannel, cell: CellKey): Boolean = when (channel.networkType) {
        FrameworkNetworkType.LTE, FrameworkNetworkType.LTE_CA -> cell.net_type == NetType.NET_TYPE_LTE
        FrameworkNetworkType.NR -> cell.net_type == NetType.NET_TYPE_NR_SA || cell.net_type == NetType.NET_TYPE_NR_NSA
        else -> false
    }

    /**
     * The satellite-cell event, or null when the SIM does not use a satellite network, is not
     * registered, has no known serving cell, or the same satellite cell was already published.
     * Leaving the satellite network clears the memory, so the next satellite time publishes again.
     */
    private fun ntnEvent(): NormalizedEvent? {
        val state = service
        if (state == null || !state.nonTerrestrial) {
            lastNtn = null
            return null
        }
        val registrationState = registrationStateOf(state)
        val emergencyOnly = registrationState == RegistrationState.State.STATE_EMERGENCY_ONLY
        if (!registrationState.isRegistered() && !emergencyOnly) return null
        val key = serving?.cell ?: state.registeredCell?.let { CellInfoMapper.keyOf(it) } ?: return null
        val body = NtnCell(cell = key, satellite_id = "", ta_reported = false, outside_sos = !emergencyOnly)
        if (body == lastNtn) return null
        lastNtn = body
        return stamper.envelope(sim = slot).copy(ntn_cell = body)
    }

    /**
     * Returns the event for [observed], or null when the same cell was published with the same
     * values. The serving cell is published again after [KEEPALIVE_NANOS] without a change: the
     * values are still true, and the recorder and the charts need a recent report to keep
     * sampling a phone that stands still with steady signal.
     */
    private fun publish(observed: CellObserved): NormalizedEvent? {
        val key = observed.cell ?: return null
        if (published[key] == observed) {
            val at = publishedAtNanos[key]
            val due = observed.serving && at != null && clockNanos - at >= KEEPALIVE_NANOS
            if (!due) return null
        }
        published[key] = observed
        publishedAtNanos[key] = clockNanos
        if (publishedAtNanos.size > MAX_CELLS * 2) publishedAtNanos.keys.retainAll(published.keys)
        return stamper.envelope(sim = slot).copy(cell_observed = observed)
    }

    private fun netTypeEvents(nowNanos: Long): List<NormalizedEvent> {
        val events = ArrayList<NormalizedEvent>(2)
        val data = currentDataNetType()
        val voice = currentVoiceNetType()
        val previousData = dataNetType
        if (data != null) {
            if (previousData != null && previousData != data) {
                events += netTypeChanged(previousData, data, NetTypeChanged.Domain.DOMAIN_DATA, nowNanos)
            }
            dataNetType = data
        }
        val previousVoice = voiceNetType
        if (voice != null) {
            if (previousVoice != null && previousVoice != voice) {
                events += netTypeChanged(previousVoice, voice, NetTypeChanged.Domain.DOMAIN_VOICE, nowNanos)
            }
            voiceNetType = voice
        }
        return events
    }

    /** The data network type, or null before the first service state or display callback. */
    private fun currentDataNetType(): NetType? {
        val state = service
        val shown = display
        val noData = state?.state == FrameworkServiceState.POWER_OFF || state?.dataRegistered == false
        if (shown != null) return netTypeOf(shown.networkType, shown.overrideNetworkType, noData)
        if (state == null) return null
        return netTypeOf(state.dataNetworkType, noService = noData)
    }

    /** The voice network type, or null before the first service state callback. */
    private fun currentVoiceNetType(): NetType? {
        val state = service ?: return null
        val noService = state.state == FrameworkServiceState.OUT_OF_SERVICE ||
            state.state == FrameworkServiceState.POWER_OFF
        return netTypeOf(state.voiceNetworkType, noService = noService)
    }

    private fun netTypeChanged(
        from: NetType,
        to: NetType,
        domain: NetTypeChanged.Domain,
        nowNanos: Long,
    ): NormalizedEvent =
        stamper.envelope(sim = slot).copy(
            net_type_changed = NetTypeChanged(
                from_net_type = from,
                to_net_type = to,
                reason = reasonFor(to, nowNanos),
                domain = domain,
            ),
        )

    private fun reasonFor(to: NetType, nowNanos: Long): NetTypeChanged.Reason {
        if (selfInduced.isWithin(slot, nowNanos, SELF_INDUCED_WINDOW_NANOS)) {
            return NetTypeChanged.Reason.REASON_NIGHTJAR_ACTION
        }
        val allowedChange = allowedChangedAtNanos
        val allowedChangedRecently = allowedChange != null && nowNanos >= allowedChange &&
            nowNanos - allowedChange <= SELF_INDUCED_WINDOW_NANOS
        if (allowedChangedRecently) {
            return NetTypeChanged.Reason.REASON_USER_POLICY
        }
        if (to == NetType.NET_TYPE_NONE) return NetTypeChanged.Reason.REASON_NO_SERVICE
        return NetTypeChanged.Reason.REASON_UNSPECIFIED
    }

    private fun registrationEvent(nowNanos: Long): NormalizedEvent? {
        val state = service ?: return null
        val registrationState = registrationStateOf(state)
        val plmn = plmnOfNumeric(state.operatorNumeric)
        val knownData = dataNetType?.takeIf { it != NetType.NET_TYPE_NONE && it != NetType.NET_TYPE_UNSPECIFIED }
        val body = RegistrationState(
            state = registrationState,
            net_type = knownData ?: voiceNetType ?: NetType.NET_TYPE_UNSPECIFIED,
            plmn_mcc = plmn?.mcc.orEmpty(),
            plmn_mnc = plmn?.mnc.orEmpty(),
            roaming = state.roaming,
            sim_present = true,
            data_registered = state.dataRegistered == true,
            detach_cause = state.rejectCause?.takeIf { it in 1..MAX_NAS_CAUSE && !registrationState.isRegistered() },
        )
        val previous = registration
        if (previous == body) return null
        val stateChanged = previous == null || previous.state != registrationState
        val since = disconnectedSinceNanos
        val durationNanos = when {
            previous == null || !stateChanged -> 0L
            registrationState.isRegistered() && since != null -> nowNanos - since
            else -> nowNanos - stateSinceNanos
        }
        if (stateChanged) {
            stateSinceNanos = nowNanos
            if (registrationState.isDisconnected()) {
                if (since == null) disconnectedSinceNanos = nowNanos
            } else if (registrationState.isRegistered()) {
                disconnectedSinceNanos = null
            }
        }
        registration = body
        return stamper.envelope(sim = slot).copy(
            registration_state = body.copy(duration_in_prev_ms = durationNanos.coerceAtLeast(0L) / NANOS_PER_MILLI),
        )
    }

    companion object {
        /** A network type change this soon after an allowed network types change is self-induced. */
        const val SELF_INDUCED_WINDOW_NANOS: Long = 10_000_000_000L

        /** The most cells kept from one report, and the most published cells remembered. */
        const val MAX_CELLS: Int = 64

        /** An unchanged serving cell is published again after this time: 1 minute, inside the 2 minutes after which the live view marks a report stale. */
        const val KEEPALIVE_NANOS: Long = 60L * 1_000_000_000L

        private const val NANOS_PER_MILLI: Long = 1_000_000L

        /** The largest 3GPP NAS cause: the cause is one octet. */
        private const val MAX_NAS_CAUSE: Int = 255
        private const val INITIAL_CAPACITY: Int = 16
        private const val LOAD_FACTOR: Float = 0.75f
        private val CHANNEL_PCI: IntRange = 0..1007
    }
}
