package dev.nightjar.mast.backend.aosp.telephony

import nightjar.contract.v1.Confidence
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NetTypeChanged
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RegistrationState
import nightjar.contract.v1.Source
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SimTelephonyTrackerTest {

    private val window = SelfInducedNetTypeWindow(elapsedNanos = { now })
    private var now: Long = 100 * SECOND
    private val tracker = SimTelephonyTracker(slot = 1, stamper = testStamper(), selfInduced = window)

    private fun update(update: TelephonyUpdate): List<NormalizedEvent> = tracker.onUpdate(update, now)

    private fun channels(vararg channels: RawChannel): TelephonyUpdate = TelephonyUpdate.Channels(channels.toList())

    private fun List<NormalizedEvent>.change(): NetTypeChanged = firstNotNullOf { it.net_type_changed }

    private fun List<NormalizedEvent>.registration(): RegistrationState = firstNotNullOf { it.registration_state }

    private fun neighbour(pci: Int = 101): RawCell.Lte =
        lteCell(registered = false, connection = ConnectionStatus.NONE, pci = pci)

    // Cells

    @Test
    fun cellEventsCarrySourceFwConfidenceMediumAndTheSlot() {
        val event = update(TelephonyUpdate.Cells(listOf(nrCell()))).single()

        assertEquals(Source.SOURCE_FW, event.source)
        assertEquals(Confidence.CONFIDENCE_MEDIUM, event.confidence)
        assertEquals(1, event.sim)
        assertEquals("aosp", event.backend)
        assertEquals(NetType.NET_TYPE_NR_SA, event.cell_observed!!.cell!!.net_type)
    }

    @Test
    fun unchangedCellIsNotPublishedAgain() {
        update(TelephonyUpdate.Cells(listOf(nrCell(), neighbour())))

        val again = update(TelephonyUpdate.Cells(listOf(nrCell(), neighbour())))

        assertTrue(again.isEmpty())
    }

    @Test
    fun unchangedServingCellIsPublishedAgainAfterTheKeepalive() {
        update(TelephonyUpdate.Cells(listOf(nrCell(), neighbour())))

        now += SimTelephonyTracker.KEEPALIVE_NANOS - SECOND
        assertTrue(update(TelephonyUpdate.Cells(listOf(nrCell(), neighbour()))).isEmpty())

        now += SECOND
        val again = update(TelephonyUpdate.Cells(listOf(nrCell(), neighbour())))

        // Only the serving cell repeats: the neighbour stays quiet.
        assertEquals(1, again.size)
        assertTrue(again.single().cell_observed!!.serving)
        // The next repeat waits a full keepalive again.
        now += SECOND
        assertTrue(update(TelephonyUpdate.Cells(listOf(nrCell(), neighbour()))).isEmpty())
    }

    @Test
    fun changedCellValueIsPublished() {
        update(TelephonyUpdate.Cells(listOf(nrCell())))

        val changed = update(TelephonyUpdate.Cells(listOf(nrCell(signal = RawSignal.Nr(-90, -11, 12, UNAVAILABLE)))))

        assertEquals(-90, changed.single().cell_observed!!.rsrp)
    }

    @Test
    fun servingCellCountsItsNeighbours() {
        val events = update(
            TelephonyUpdate.Cells(
                listOf(
                    neighbour(pci = 1),
                    lteCell(),
                    neighbour(pci = 2),
                ),
            ),
        )

        val serving = events.map { it.cell_observed!! }.single { it.serving }
        assertEquals(2, serving.neighbour_count)
        assertEquals(2, events.count { !it.cell_observed!!.serving })
    }

    @Test
    fun nrLegOfNonStandaloneIsMarkedNonStandalone() {
        val events = update(
            TelephonyUpdate.Cells(
                listOf(lteCell(), nrCell(registered = false, connection = ConnectionStatus.SECONDARY)),
            ),
        )

        val nr = events.map { it.cell_observed!! }.single { it.cell!!.net_type != NetType.NET_TYPE_LTE }
        assertEquals(NetType.NET_TYPE_NR_NSA, nr.cell!!.net_type)
        assertEquals(false, nr.serving)
        // A secondary leg is not a neighbour.
        assertEquals(0, events.map { it.cell_observed!! }.single { it.serving }.neighbour_count)
    }

    @Test
    fun reportIsBoundedToTheCellLimit() {
        val cells = (0 until 100).map { neighbour(pci = it) }

        assertEquals(SimTelephonyTracker.MAX_CELLS, update(TelephonyUpdate.Cells(cells)).size)
    }

    @Test
    fun emptyReportPublishesNothing() {
        assertTrue(update(TelephonyUpdate.Cells(emptyList())).isEmpty())
    }

    // Serving cell

    private val noNrSignal = RawSignal.Nr(UNAVAILABLE, UNAVAILABLE, UNAVAILABLE, UNAVAILABLE)

    @Test
    fun registeredIdleCellWithoutConnectionIsTheServingCell() {
        // In idle mode the modem reports the camped 5G cell as registered with no connection.
        val events = update(
            TelephonyUpdate.Cells(listOf(neighbour(pci = 1), nrCell(connection = ConnectionStatus.NONE))),
        )

        val serving = events.map { it.cell_observed!! }.single { it.serving }
        assertEquals(NetType.NET_TYPE_NR_SA, serving.cell!!.net_type)
        assertEquals(1, serving.neighbour_count)
    }

    @Test
    fun primaryCellWinsOverAnotherRegisteredCell() {
        val events = update(
            TelephonyUpdate.Cells(
                listOf(
                    lteCell(connection = ConnectionStatus.NONE, pci = 7),
                    nrCell(connection = ConnectionStatus.PRIMARY),
                ),
            ),
        )

        val serving = events.map { it.cell_observed!! }.single { it.serving }
        assertEquals(NetType.NET_TYPE_NR_SA, serving.cell!!.net_type)
    }

    @Test
    fun serviceStateCellIsTheServingCellWhenTheReportHasNone() {
        update(TelephonyUpdate.Cells(listOf(neighbour(pci = 1))))

        val record = nrCell(connection = ConnectionStatus.UNKNOWN, signal = noNrSignal)
        val events = update(serviceState(registeredCell = record))

        val cell = events.firstNotNullOf { it.cell_observed }
        assertTrue(cell.serving)
        assertTrue(cell.registered)
        assertEquals(1, cell.neighbour_count)
        assertEquals(CellInfoMapper.ABSENT_SIGNAL, cell.rsrp)
    }

    @Test
    fun serviceStateCellBeforeAnyReportIsTheServingCell() {
        val events = update(serviceState(registeredCell = lteCell(connection = ConnectionStatus.UNKNOWN)))

        assertNotNullServing(events)
        assertEquals(RegistrationState.State.STATE_REGISTERED_HOME, events.registration().state)
    }

    @Test
    fun serviceStateCellIsIgnoredWhenTheReportHasAServingCell() {
        update(TelephonyUpdate.Cells(listOf(lteCell())))

        val events = update(serviceState(registeredCell = nrCell(connection = ConnectionStatus.UNKNOWN)))

        assertTrue(events.none { it.cell_observed != null })
    }

    @Test
    fun serviceStateCellIsIgnoredWithoutRegistration() {
        val events = update(
            serviceState(
                state = FrameworkServiceState.OUT_OF_SERVICE,
                registeredCell = nrCell(connection = ConnectionStatus.UNKNOWN),
            ),
        )

        assertTrue(events.none { it.cell_observed != null })
    }

    @Test
    fun serviceStateCellKeepsTheSignalOfTheSignalCallbacks() {
        val state = serviceState(registeredCell = nrCell(connection = ConnectionStatus.UNKNOWN, signal = noNrSignal))
        update(state)
        val signal = update(TelephonyUpdate.Signals(listOf(RawSignal.Nr(-95, -11, 12, UNAVAILABLE))))
        assertEquals(-95, signal.single().cell_observed!!.rsrp)

        // The same record again: no new event, and the signal values stay.
        assertTrue(update(state).isEmpty())
        val next = update(TelephonyUpdate.Signals(listOf(RawSignal.Nr(-90, -11, 12, UNAVAILABLE))))
        assertEquals(-90, next.single().cell_observed!!.rsrp)
    }

    // Satellite cell

    @Test
    fun satelliteServiceNamesTheServingCellOnce() {
        val record = lteCell(connection = ConnectionStatus.UNKNOWN)
        val events = update(serviceState(registeredCell = record, nonTerrestrial = true))

        val ntn = events.firstNotNullOf { it.ntn_cell }
        assertEquals(CellInfoMapper.keyOf(record), ntn.cell)
        assertEquals("", ntn.satellite_id)
        assertFalse(ntn.ta_reported)
        assertTrue(ntn.outside_sos)
        assertEquals(1, events.first { it.ntn_cell != null }.sim)

        // The same state again: nothing new.
        assertTrue(update(serviceState(registeredCell = record, nonTerrestrial = true)).none { it.ntn_cell != null })
    }

    @Test
    fun terrestrialServiceHasNoSatelliteCell() {
        val events = update(serviceState(registeredCell = lteCell(connection = ConnectionStatus.UNKNOWN)))

        assertTrue(events.none { it.ntn_cell != null })
    }

    @Test
    fun satelliteEmergencyServiceIsNotOutsideSos() {
        val events = update(
            serviceState(
                state = FrameworkServiceState.EMERGENCY_ONLY,
                registeredCell = lteCell(connection = ConnectionStatus.UNKNOWN),
                nonTerrestrial = true,
            ),
        )

        assertFalse(events.firstNotNullOf { it.ntn_cell }.outside_sos)
    }

    @Test
    fun satelliteWithoutACellOrRegistrationPublishesNothing() {
        assertTrue(update(serviceState(nonTerrestrial = true)).none { it.ntn_cell != null })
        val out = serviceState(
            state = FrameworkServiceState.OUT_OF_SERVICE,
            registeredCell = lteCell(connection = ConnectionStatus.UNKNOWN),
            nonTerrestrial = true,
        )
        assertTrue(update(out).none { it.ntn_cell != null })
    }

    @Test
    fun leavingTheSatelliteNetworkPublishesAgainOnReturn() {
        val record = lteCell(connection = ConnectionStatus.UNKNOWN)
        assertTrue(update(serviceState(registeredCell = record, nonTerrestrial = true)).any { it.ntn_cell != null })
        assertTrue(update(serviceState(registeredCell = record)).none { it.ntn_cell != null })

        assertTrue(update(serviceState(registeredCell = record, nonTerrestrial = true)).any { it.ntn_cell != null })
    }

    @Test
    fun aNewServingCellOnTheSatellitePublishesAgain() {
        update(serviceState(nonTerrestrial = true))
        val first = update(TelephonyUpdate.Cells(listOf(lteCell(pci = 7))))
        val second = update(TelephonyUpdate.Cells(listOf(lteCell(pci = 8))))

        assertEquals(1, first.count { it.ntn_cell != null })
        assertEquals(1, second.count { it.ntn_cell != null })
        assertTrue(first.first { it.ntn_cell != null }.ntn_cell!!.cell != second.first { it.ntn_cell != null }.ntn_cell!!.cell)
    }

    private fun assertNotNullServing(events: List<NormalizedEvent>) {
        assertTrue(events.any { it.cell_observed?.serving == true }, "A serving cell event")
    }

    // Signal

    @Test
    fun signalChangeUpdatesTheServingCell() {
        update(TelephonyUpdate.Cells(listOf(lteCell())))

        val events = update(TelephonyUpdate.Signals(listOf(RawSignal.Lte(-110, -15, 2, -80, 7))))

        val observed = events.single().cell_observed!!
        assertTrue(observed.serving)
        assertEquals(-110, observed.rsrp)
        assertEquals(7, observed.timing_advance)
    }

    @Test
    fun signalOfAnotherNetworkFamilyIsIgnored() {
        update(TelephonyUpdate.Cells(listOf(lteCell())))

        assertTrue(update(TelephonyUpdate.Signals(listOf(RawSignal.Gsm(-80, 1)))).isEmpty())
    }

    @Test
    fun signalWithoutServingCellIsIgnored() {
        assertTrue(update(TelephonyUpdate.Signals(listOf(RawSignal.Lte(-110, -15, 2, -80, 7)))).isEmpty())
    }

    @Test
    fun unchangedSignalIsNotPublishedAgain() {
        update(TelephonyUpdate.Cells(listOf(lteCell())))

        assertTrue(update(TelephonyUpdate.Signals(listOf(lteCell().signal))).isEmpty())
    }

    @Test
    fun signalBecomingUnavailableIsPublishedAsAbsent() {
        update(TelephonyUpdate.Cells(listOf(lteCell())))

        val unavailable = RawSignal.Lte(UNAVAILABLE, UNAVAILABLE, UNAVAILABLE, UNAVAILABLE, UNAVAILABLE)

        val events = update(TelephonyUpdate.Signals(listOf(unavailable)))

        val observed = events.single().cell_observed!!
        assertEquals(CellInfoMapper.ABSENT_SIGNAL, observed.rsrp)
        assertNull(observed.timing_advance)
    }

    // Bandwidth

    @Test
    fun allZeroPhysicalChannelBandwidthSetsNoBandwidth() {
        update(TelephonyUpdate.Channels(listOf(RawChannel(FrameworkNetworkType.NR, ConnectionStatus.PRIMARY, 503, 0))))

        val observed = update(TelephonyUpdate.Cells(listOf(nrCell()))).single().cell_observed!!

        assertNull(observed.bandwidth_khz)
    }

    @Test
    fun allZeroPhysicalChannelsWinOverTheIdentityBandwidth() {
        update(TelephonyUpdate.Channels(listOf(RawChannel(FrameworkNetworkType.LTE, ConnectionStatus.PRIMARY, 101, 0))))

        val observed = update(TelephonyUpdate.Cells(listOf(lteCell(bandwidthKhz = 20_000)))).single().cell_observed!!

        assertNull(observed.bandwidth_khz)
    }

    @Test
    fun primaryChannelGivesTheServingBandwidth() {
        update(
            TelephonyUpdate.Channels(
                listOf(
                    RawChannel(FrameworkNetworkType.NR, ConnectionStatus.SECONDARY, 7, 40_000),
                    RawChannel(FrameworkNetworkType.NR, ConnectionStatus.PRIMARY, 503, 100_000),
                ),
            ),
        )

        val observed = update(TelephonyUpdate.Cells(listOf(nrCell()))).single().cell_observed!!

        assertEquals(100_000, observed.bandwidth_khz)
    }

    @Test
    fun channelOfAnotherCellIsNotUsed() {
        update(channels(RawChannel(FrameworkNetworkType.NR, ConnectionStatus.PRIMARY, 12, 100_000)))

        val observed = update(TelephonyUpdate.Cells(listOf(nrCell(pci = 503)))).single().cell_observed!!

        assertNull(observed.bandwidth_khz)
    }

    @Test
    fun channelUpdateRepublishesTheServingCellWithItsBandwidth() {
        update(TelephonyUpdate.Cells(listOf(nrCell())))

        val events = update(channels(RawChannel(FrameworkNetworkType.NR, ConnectionStatus.PRIMARY, 503, 50_000)))

        assertEquals(50_000, events.single().cell_observed!!.bandwidth_khz)
    }

    @Test
    fun lteIdentityBandwidthIsUsedWhenNoChannelIsReported() {
        val observed = update(TelephonyUpdate.Cells(listOf(lteCell(bandwidthKhz = 20_000)))).single().cell_observed!!

        assertEquals(20_000, observed.bandwidth_khz)
    }

    @Test
    fun unavailableIdentityBandwidthSetsNoBandwidth() {
        val observed = update(TelephonyUpdate.Cells(listOf(lteCell()))).single().cell_observed!!

        assertNull(observed.bandwidth_khz)
    }

    // Network type

    @Test
    fun firstNetworkTypeIsABaselineWithoutChangeEvent() {
        val events = update(serviceState())

        assertTrue(events.none { it.net_type_changed != null })
    }

    @Test
    fun dataNetworkTypeChangePublishesFromAndTo() {
        update(serviceState())
        update(TelephonyUpdate.Display(FrameworkNetworkType.LTE, FrameworkOverrideType.NONE))

        val change = update(TelephonyUpdate.Display(FrameworkNetworkType.LTE, FrameworkOverrideType.NR_NSA))
            .single().net_type_changed!!

        assertEquals(NetType.NET_TYPE_LTE, change.from_net_type)
        assertEquals(NetType.NET_TYPE_NR_NSA, change.to_net_type)
        assertEquals(NetTypeChanged.Domain.DOMAIN_DATA, change.domain)
        assertEquals(NetTypeChanged.Reason.REASON_UNSPECIFIED, change.reason)
    }

    @Test
    fun voiceNetworkTypeChangeIsItsOwnDomain() {
        update(serviceState())

        val changes = update(serviceState(voiceNetworkType = FrameworkNetworkType.GSM))
            .mapNotNull { it.net_type_changed }

        val voice = changes.single()
        assertEquals(NetTypeChanged.Domain.DOMAIN_VOICE, voice.domain)
        assertEquals(NetType.NET_TYPE_LTE, voice.from_net_type)
        assertEquals(NetType.NET_TYPE_GSM, voice.to_net_type)
    }

    @Test
    fun changeWithinTenSecondsOfANightJarChangeIsNightJarAction() {
        update(serviceState())
        window.record(1)
        now += 9 * SECOND

        val change = update(serviceState(dataNetworkType = FrameworkNetworkType.HSPA)).change()

        assertEquals(NetTypeChanged.Reason.REASON_NIGHTJAR_ACTION, change.reason)
    }

    @Test
    fun nightJarChangeOnTheOtherSimDoesNotCount() {
        update(serviceState())
        window.record(0)

        val change = update(serviceState(dataNetworkType = FrameworkNetworkType.HSPA)).change()

        assertEquals(NetTypeChanged.Reason.REASON_UNSPECIFIED, change.reason)
    }

    @Test
    fun changeMoreThanTenSecondsAfterANightJarChangeIsUnknown() {
        update(serviceState())
        window.record(1)
        now += 11 * SECOND

        val change = update(serviceState(dataNetworkType = FrameworkNetworkType.HSPA)).change()

        assertEquals(NetTypeChanged.Reason.REASON_UNSPECIFIED, change.reason)
    }

    @Test
    fun observedAllowedNetworkTypesChangeIsUserPolicy() {
        tracker.onAllowedNetworkTypes(mapOf(0 to 0xFFFFL), now)
        update(serviceState())
        now += 2 * SECOND
        tracker.onAllowedNetworkTypes(mapOf(0 to 0x0FFFL), now)
        now += 3 * SECOND

        val change = update(serviceState(dataNetworkType = FrameworkNetworkType.HSPA)).change()

        assertEquals(NetTypeChanged.Reason.REASON_USER_POLICY, change.reason)
    }

    @Test
    fun allowedNetworkTypesChangeOlderThanTenSecondsDoesNotCount() {
        tracker.onAllowedNetworkTypes(mapOf(0 to 0xFFFFL), now)
        update(serviceState())
        tracker.onAllowedNetworkTypes(mapOf(0 to 0x0FFFL), now)
        now += 11 * SECOND

        val change = update(serviceState(dataNetworkType = FrameworkNetworkType.HSPA)).change()

        assertEquals(NetTypeChanged.Reason.REASON_UNSPECIFIED, change.reason)
    }

    @Test
    fun unreadableAllowedNetworkTypesNeverCountAsAChange() {
        tracker.onAllowedNetworkTypes(mapOf(0 to 0xFFFFL), now)
        tracker.onAllowedNetworkTypes(null, now)
        tracker.onAllowedNetworkTypes(mapOf(0 to 0xFFFFL), now)
        update(serviceState())

        val change = update(serviceState(dataNetworkType = FrameworkNetworkType.HSPA)).change()

        assertEquals(NetTypeChanged.Reason.REASON_UNSPECIFIED, change.reason)
    }

    @Test
    fun firstAllowedNetworkTypesReadIsABaseline() {
        update(serviceState())
        tracker.onAllowedNetworkTypes(mapOf(0 to 0x0FFFL), now)

        val change = update(serviceState(dataNetworkType = FrameworkNetworkType.HSPA)).change()

        assertEquals(NetTypeChanged.Reason.REASON_UNSPECIFIED, change.reason)
    }

    @Test
    fun losingServiceChangesTheTypeToNoneWithReasonNoService() {
        update(serviceState())

        val changes = update(noService()).mapNotNull { it.net_type_changed }

        assertEquals(2, changes.size)
        assertTrue(changes.all { it.to_net_type == NetType.NET_TYPE_NONE })
        assertTrue(changes.all { it.reason == NetTypeChanged.Reason.REASON_NO_SERVICE })
    }

    @Test
    fun unknownFrameworkTypeWithServiceStaysUnknownNotNone() {
        update(serviceState())

        val change = update(serviceState(dataNetworkType = FrameworkNetworkType.UNKNOWN)).change()

        assertEquals(NetType.NET_TYPE_UNSPECIFIED, change.to_net_type)
    }

    @Test
    fun displayInfoWinsOverTheServiceStateForData() {
        update(TelephonyUpdate.Display(FrameworkNetworkType.LTE, FrameworkOverrideType.NR_NSA))

        // The service state reports plain LTE for data. The display info keeps the 5G override.
        val events = update(serviceState())

        assertTrue(events.none { it.net_type_changed?.domain == NetTypeChanged.Domain.DOMAIN_DATA })
        assertEquals(NetType.NET_TYPE_NR_NSA, events.registration().net_type)
    }

    // Registration state

    @Test
    fun firstServiceStatePublishesTheRegistrationState() {
        val state = update(serviceState()).registration()

        assertEquals(RegistrationState.State.STATE_REGISTERED_HOME, state.state)
        assertEquals(NetType.NET_TYPE_LTE, state.net_type)
        assertEquals("001", state.plmn_mcc)
        assertEquals("01", state.plmn_mnc)
        assertEquals(false, state.roaming)
        assertEquals(true, state.sim_present)
        assertEquals(true, state.data_registered)
        assertEquals(0L, state.duration_in_prev_ms)
    }

    @Test
    fun roamingIsPublished() {
        update(serviceState())

        val state = update(serviceState(roaming = true, operatorNumeric = "00102")).registration()

        assertEquals(RegistrationState.State.STATE_REGISTERED_ROAMING, state.state)
        assertEquals(true, state.roaming)
        assertEquals("02", state.plmn_mnc)
    }

    @Test
    fun emergencyOnlyIsPublished() {
        update(serviceState())

        val state = update(serviceState(state = FrameworkServiceState.EMERGENCY_ONLY, operatorNumeric = null))
            .registration()

        assertEquals(RegistrationState.State.STATE_EMERGENCY_ONLY, state.state)
        assertEquals("", state.plmn_mcc)
    }

    @Test
    fun outOfServiceWithEmergencyAvailableIsEmergencyOnlyAndTheOutageIsMeasured() {
        update(serviceState())
        now += 2 * SECOND
        val emergencyOnly = serviceState(
            state = FrameworkServiceState.OUT_OF_SERVICE,
            operatorNumeric = null,
            voiceNetworkType = FrameworkNetworkType.UNKNOWN,
            dataNetworkType = FrameworkNetworkType.UNKNOWN,
            dataRegistered = false,
            searching = true,
            emergencyAvailable = true,
        )

        val entered = update(emergencyOnly).registration()
        now += 25 * SECOND
        val returned = update(serviceState()).registration()

        assertEquals(RegistrationState.State.STATE_EMERGENCY_ONLY, entered.state)
        assertEquals(2_000L, entered.duration_in_prev_ms)
        assertEquals(RegistrationState.State.STATE_REGISTERED_HOME, returned.state)
        assertEquals(25_000L, returned.duration_in_prev_ms)
    }

    @Test
    fun unchangedServiceStateIsNotPublishedAgain() {
        update(serviceState())

        assertTrue(update(serviceState()).isEmpty())
    }

    @Test
    fun unknownServiceStateIsNeverRegistered() {
        val state = update(serviceState(state = 42)).registration()

        assertEquals(RegistrationState.State.STATE_UNSPECIFIED, state.state)
    }

    @Test
    fun endOfAirplaneModeCarriesTheDisconnectDuration() {
        update(serviceState())
        now += 5 * SECOND
        update(airplaneMode())
        now += 42 * SECOND

        val state = update(serviceState()).registration()

        assertEquals(RegistrationState.State.STATE_REGISTERED_HOME, state.state)
        assertEquals(42_000L, state.duration_in_prev_ms)
    }

    @Test
    fun disconnectDurationCoversEveryStateWithoutService() {
        update(serviceState())
        update(noService())
        now += 10 * SECOND
        update(serviceState(state = FrameworkServiceState.OUT_OF_SERVICE, searching = true, operatorNumeric = null))
        now += 20 * SECOND
        update(serviceState(state = FrameworkServiceState.EMERGENCY_ONLY, operatorNumeric = null))
        now += 30 * SECOND

        val state = update(serviceState()).registration()

        assertEquals(60_000L, state.duration_in_prev_ms)
    }

    @Test
    fun otherStateChangesCarryTheTimeInThePreviousState() {
        update(serviceState())
        now += 7 * SECOND

        val state = update(noService()).registration()

        assertEquals(7_000L, state.duration_in_prev_ms)
    }

    @Test
    fun fieldChangeWithoutStateChangeCarriesZeroDuration() {
        update(serviceState())
        now += 7 * SECOND

        val state = update(serviceState(dataRegistered = false)).registration()

        assertEquals(0L, state.duration_in_prev_ms)
        assertEquals(false, state.data_registered)
    }

    @Test
    fun unknownStateInsideAnOutageKeepsTheOutageStart() {
        update(serviceState())
        update(noService())
        now += 10 * SECOND
        update(serviceState(state = 42, operatorNumeric = null))
        now += 5 * SECOND

        val state = update(serviceState()).registration()

        assertEquals(15_000L, state.duration_in_prev_ms)
    }

    @Test
    fun registrationAfterARegisteredStateCarriesTimeInThatState() {
        update(serviceState())
        now += 3 * SECOND

        val state = update(serviceState(roaming = true)).registration()

        assertEquals(3_000L, state.duration_in_prev_ms)
    }

    @Test
    fun outageThatStartsAtTheFirstEventIsMeasuredFromThatEvent() {
        update(airplaneMode())
        now += 4 * SECOND

        val state = update(serviceState()).registration()

        assertEquals(4_000L, state.duration_in_prev_ms)
    }

    @Test
    fun registrationStateFollowsTheNetworkTypeEvents() {
        update(serviceState())

        val events = update(
            serviceState(dataNetworkType = FrameworkNetworkType.HSPA, voiceNetworkType = FrameworkNetworkType.HSPA),
        )

        assertTrue(events.last().registration_state != null)
        assertEquals(NetType.NET_TYPE_UMTS, events.last().registration_state!!.net_type)
    }

    @Test
    fun aRejectCauseWithoutServiceIsTheDetachCause() {
        update(serviceState())

        val lost = update(serviceState(state = FrameworkServiceState.OUT_OF_SERVICE, operatorNumeric = null, dataRegistered = false, rejectCause = 7))

        assertEquals(RegistrationState.State.STATE_NO_SERVICE, lost.registration().state)
        assertEquals(7, lost.registration().detach_cause)
    }

    @Test
    fun noCauseAZeroCauseOrAnOutOfRangeCauseLeavesTheDetachCauseUnset() {
        update(serviceState())
        assertNull(update(noService()).registration().detach_cause)
        update(serviceState())
        assertNull(update(serviceState(state = FrameworkServiceState.OUT_OF_SERVICE, operatorNumeric = null, dataRegistered = false, rejectCause = 256)).registration().detach_cause)
    }

    @Test
    fun aRegisteredSimNeverCarriesADetachCause() {
        assertNull(update(serviceState(rejectCause = 7)).registration().detach_cause)
    }

    private companion object {
        const val SECOND: Long = 1_000_000_000L
    }
}
