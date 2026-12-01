package dev.nightjar.mast.context.travel

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.context.gates.ContextGateProvider
import dev.nightjar.mast.context.gates.GateKeys
import dev.nightjar.mast.context.gates.WitnessLog
import dev.nightjar.mast.context.state.ContextRecords
import dev.nightjar.mast.context.state.Ev
import dev.nightjar.mast.context.twog.OwnFix
import dev.nightjar.mast.context.twog.OwnPositionSource
import dev.nightjar.mast.core.api.model.detection.GateId
import dev.nightjar.mast.dal.api.model.Plmn
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.Confidence
import nightjar.contract.v1.IdentityRequested
import nightjar.contract.v1.IdentityType
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RegistrationState.State
import nightjar.contract.v1.Source
import org.junit.Test

// Synthetic data only: test networks 001 (home) and 002 (foreign), and made-up coordinates that
// are not real places.

private const val MIN: Long = TravelTiming.MINUTE_NS
private const val BASE_NS: Long = 60L * MIN
private const val BASE_WALL: Long = 1_800_000_000_000L

class TravelContextTest {
    private val sim0 = SimSlot(0)
    private val sim1 = SimSlot(1)
    private val records = ContextRecords(listOf(sim0, sim1))
    private val positions = FakePositions()
    private val entries = mutableListOf<ArrivalEntry>()
    private var nowNs = BASE_NS
    private var failTimeline = false

    private val travel = TravelContext(
        records = records,
        positions = positions,
        timeline = { if (failTimeline) error("Timeline is full.") else entries += it },
        wallMs = { BASE_WALL + (nowNs - BASE_NS) / 1_000_000L },
    )
    private val arrivalGate = ArrivalGate(travel)
    private val onBoardGate = OnBoardGate(travel)

    private fun wallAt(minute: Long): Long = BASE_WALL + minute * 60_000L

    private fun nsAt(minute: Long): Long = BASE_NS + minute * MIN

    private suspend fun feed(minute: Long, event: (Long) -> NormalizedEvent) {
        nowNs = nsAt(minute)
        val built = event(nowNs)
        records.apply(built)
        travel.onEvent(built)
    }

    private suspend fun registered(minute: Long, mcc: String, sim: Int = 0, roaming: Boolean = false) = feed(minute) {
        val state = if (roaming) State.STATE_REGISTERED_ROAMING else State.STATE_REGISTERED_HOME
        Ev.registration(it, state, sim = sim, mcc = mcc, roaming = roaming)
    }

    private suspend fun airplaneOn(minute: Long) = feed(minute) { Ev.radio(it, airplane = true, on = false) }

    private suspend fun identityRequest(minute: Long) = feed(minute) {
        NormalizedEvent(
            seq = it,
            ts_elapsed_ns = it,
            sim = 0,
            source = Source.SOURCE_OTA,
            confidence = Confidence.CONFIDENCE_HIGH,
            backend = "test",
            identity_requested = IdentityRequested(identity_type = IdentityType.IDENTITY_TYPE_IMSI),
        )
    }

    @Test
    fun aNewCountryAfterALongGapOpensTheArrivalGateOnEachSimForThirtyMinutes() = runTest {
        registered(0, "001")
        airplaneOn(1)
        registered(121, "002", roaming = true)

        assertThat(arrivalGate.evaluate(sim0, nsAt(121)).fired).isTrue()
        assertThat(arrivalGate.evaluate(sim1, nsAt(140)).fired).isTrue()
        assertThat(arrivalGate.evaluate(sim0, nsAt(152)).fired).isFalse()
        val entry = entries.single()
        assertThat(entry.mcc).isEqualTo("002")
        assertThat(entry.reason).isEqualTo(ArrivalReason.NEW_COUNTRY)
        assertThat(entry.offMinutes).isEqualTo(120)
        assertThat(entry.placeName).isNull()
        assertThat(arrivalGate.evaluate(sim0, nsAt(121)).evidence).containsEntry("reason", "new_country")
    }

    @Test
    fun aNoServiceGapCountsLikeAirplaneMode() = runTest {
        registered(0, "001")
        feed(5) { Ev.registration(it, State.STATE_NO_SERVICE, mcc = "", mnc = "") }
        registered(40, "002", roaming = true)
        assertThat(travel.arrivalAt(nsAt(40))).isNotNull()
    }

    @Test
    fun campingOnAForeignCellOpensTheGateBeforeTheAttachAsksForTheIdentity() = runTest {
        registered(0, "002", roaming = true)
        airplaneOn(1)
        // The test cell is on network 001-01.
        feed(121) { Ev.cell(it) }
        identityRequest(121)
        assertThat(arrivalGate.evaluate(sim0, nsAt(121)).fired).isTrue()
        assertThat(entries.single().mcc).isEqualTo("001")
    }

    @Test
    fun aShortGapIsNoArrival() = runTest {
        registered(0, "001")
        airplaneOn(1)
        registered(21, "002", roaming = true)
        assertThat(arrivalGate.evaluate(sim0, nsAt(21)).fired).isFalse()
        assertThat(entries).isEmpty()
    }

    @Test
    fun theSameCountryFarAwayOpensTheGate() = runTest {
        positions.fix = OwnFix(wallAt(0), 10.0, 10.0)
        registered(0, "001")
        airplaneOn(1)
        positions.fix = OwnFix(wallAt(90), 10.0, 14.0)
        registered(90, "001")

        val window = travel.arrivalAt(nsAt(90))
        assertThat(window?.reason).isEqualTo(ArrivalReason.FAR_AWAY)
        assertThat(window?.distanceKm).isAtLeast(300)
        assertThat(entries.single().reason).isEqualTo(ArrivalReason.FAR_AWAY)
    }

    @Test
    fun theSameCountryNearbyIsNoArrival() = runTest {
        positions.fix = OwnFix(wallAt(0), 10.0, 10.0)
        registered(0, "001")
        airplaneOn(1)
        positions.fix = OwnFix(wallAt(90), 10.0, 10.5)
        registered(90, "001")
        assertThat(travel.arrivalAt(nsAt(90))).isNull()
    }

    @Test
    fun theDistanceCheckWaitsForANewFixThenGivesUp() = runTest {
        positions.fix = OwnFix(wallAt(0), 10.0, 10.0)
        registered(0, "001")
        airplaneOn(1)
        registered(90, "001")
        assertThat(travel.arrivalAt(nsAt(90))).isNull()

        nowNs = nsAt(95)
        positions.fix = OwnFix(wallAt(95), 10.0, 14.0)
        travel.refresh(nowNs)
        assertThat(travel.arrivalAt(nsAt(95))?.openedNs).isEqualTo(nsAt(90))
    }

    @Test
    fun aFixAfterTheWaitTimeOpensNothing() = runTest {
        positions.fix = OwnFix(wallAt(0), 10.0, 10.0)
        registered(0, "001")
        airplaneOn(1)
        registered(90, "001")
        nowNs = nsAt(101)
        positions.fix = OwnFix(wallAt(101), 10.0, 14.0)
        travel.refresh(nowNs)
        assertThat(travel.arrivalAt(nsAt(101))).isNull()
    }

    @Test
    fun anOnBoardNetworkSetsItsGateAndDoesNotEndTheGap() = runTest {
        registered(0, "001")
        airplaneOn(1)
        registered(30, TravelTiming.ON_BOARD_MCC, roaming = true)

        assertThat(onBoardGate.evaluate(sim0, nsAt(31)).fired).isTrue()
        assertThat(travel.status(nsAt(31)).onBoard).containsExactly(sim0)
        assertThat(travel.towerChecksSkipped(sim0, nsAt(31))).isTrue()

        // The on-board registration did not end the gap: it still counts from minute 1.
        registered(150, "002", roaming = true)
        assertThat(travel.arrivalAt(nsAt(150))?.offMinutes).isEqualTo(149)
        assertThat(onBoardGate.evaluate(sim0, nsAt(150)).fired).isFalse()
    }

    @Test
    fun onlyTheFirstImsiRequestInTheWindowFiresTheGate() = runTest {
        registered(0, "001")
        airplaneOn(1)
        registered(121, "002", roaming = true)
        identityRequest(122)
        identityRequest(125)

        assertThat(arrivalGate.evaluate(sim0, nsAt(122)).fired).isTrue()
        val repeat = arrivalGate.evaluate(sim0, nsAt(125))
        assertThat(repeat.fired).isFalse()
        assertThat(repeat.evidence).containsEntry("reason", "repeated_identity_request")
        // An unknown tower at another moment is still covered.
        assertThat(arrivalGate.evaluate(sim0, nsAt(127)).fired).isTrue()
    }

    @Test
    fun aForeignNetworkAtTheBorderKeepsTheRoamingGateAndSkipsTowerChecks() = runTest {
        records.setHomePlmn(sim0, Plmn("001", "01"))
        positions.fix = OwnFix(wallAt(0), 10.0, 10.0)
        registered(0, "001")
        travel.refresh(nowNs)

        positions.fix = OwnFix(wallAt(10), 10.0, 10.2)
        registered(10, "002", roaming = true)
        travel.refresh(nowNs)

        val gates = ContextGateProvider(records, WitnessLog(), travelGates(travel)).gates(sim0)
        assertThat(gates.evaluate(GateId.ROAMING_FOREIGN_PLMN, nsAt(10)).fired).isTrue()
        assertThat(travel.borderCamping(sim0)).isTrue()
        assertThat(travel.towerChecksSkipped(sim0, nsAt(10))).isTrue()
        assertThat(travel.status(nsAt(10)).border).containsExactly(sim0)
        assertThat(gates.evaluate(GateId.ARRIVAL, nsAt(10)).fired).isFalse()
    }

    @Test
    fun aForeignNetworkFarFromHomeIsNoBorder() = runTest {
        records.setHomePlmn(sim0, Plmn("001", "01"))
        positions.fix = OwnFix(wallAt(0), 10.0, 10.0)
        registered(0, "001")
        travel.refresh(nowNs)
        positions.fix = OwnFix(wallAt(10), 10.0, 12.0)
        registered(10, "002", roaming = true)
        travel.refresh(nowNs)
        assertThat(travel.borderCamping(sim0)).isFalse()
    }

    @Test
    fun aHomeCountryAreaDecidesTheBorderWhenBound() = runTest {
        val withArea = TravelContext(records, positions, null, { BASE_WALL }, homeArea = { _, _ -> true })
        records.setHomePlmn(sim0, Plmn("001", "01"))
        positions.fix = OwnFix(BASE_WALL, 10.0, 12.0)
        nowNs = nsAt(0)
        val event = Ev.registration(nowNs, State.STATE_REGISTERED_ROAMING, mcc = "002", roaming = true)
        records.apply(event)
        withArea.onEvent(event)
        withArea.refresh(nowNs)
        assertThat(withArea.borderCamping(sim0)).isTrue()
    }

    @Test
    fun theGateIsOpenOnceAndASecondSimReturnDoesNotRecordAgain() = runTest {
        registered(0, "001")
        registered(0, "001", sim = 1)
        airplaneOn(1)
        registered(121, "002", roaming = true)
        registered(122, "002", sim = 1, roaming = true)
        assertThat(entries).hasSize(1)
        assertThat(travel.arrivalAt(nsAt(122))?.openedNs).isEqualTo(nsAt(121))
    }

    @Test
    fun withoutLocationOnlyANewCountryCounts() = runTest {
        positions.on = false
        positions.fix = OwnFix(wallAt(0), 10.0, 10.0)
        registered(0, "001")
        airplaneOn(1)
        positions.fix = OwnFix(wallAt(90), 10.0, 14.0)
        registered(90, "001")
        assertThat(travel.arrivalAt(nsAt(90))).isNull()
        assertThat(positions.fixReads).isEqualTo(0)
    }

    @Test
    fun aFailedTimelineWriteKeepsTheGateOpen() = runTest {
        failTimeline = true
        registered(0, "001")
        airplaneOn(1)
        registered(121, "002", roaming = true)
        assertThat(travel.arrivalAt(nsAt(121))).isNotNull()
        assertThat(travel.timelineFailures).isEqualTo(1)
    }

    @Test
    fun beforeAnyEventTheGateIsUnknown() {
        val result = arrivalGate.evaluate(sim0, nsAt(0))
        assertThat(result.fired).isFalse()
        assertThat(result.explanationKey).isEqualTo(GateKeys.UNKNOWN)
    }

    @Test
    fun theDistanceIsTheGreatCircle() {
        val km = TravelContext.distanceKm(OwnFix(0, 0.0, 0.0), OwnFix(0, 0.0, 1.0))
        assertThat(km).isWithin(0.5).of(111.2)
    }

    private class FakePositions : OwnPositionSource {
        var fix: OwnFix? = null
        var on = true
        var fixReads = 0

        override suspend fun locationUseOn(): Boolean = on

        override suspend fun latestFix(): OwnFix? {
            fixReads++
            return fix
        }
    }
}
