package dev.nightjar.mast.app.wiring.readers

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.CellKeys
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.UserVerdict
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.entity.CellSample
import dev.nightjar.mast.core.api.model.entity.JournalRecord
import dev.nightjar.mast.core.api.model.policy.JournalState
import dev.nightjar.mast.core.api.read.ReadLimits
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.core.api.read.TimelineEventKind
import dev.nightjar.mast.core.api.store.ArrivalRecord
import java.util.Locale
import dev.nightjar.mast.dal.api.plugin.SimSlot
import dev.nightjar.mast.dal.api.plugin.TxnId
import nightjar.contract.v1.NetType
import org.junit.Test

class ReaderLogicTest {

    private val sim0 = SimSlot(0)

    private fun key(type: NetType, cid: Long) = CellKeys.global(checkNotNull(CellKeys.netTypeKey(type)), "001", "01", 7, cid)

    private fun sample(ts: Long, type: NetType, cid: Long) =
        CellSample(tsMs = ts, sim = sim0, netType = type, cellKey = key(type, cid), screenOn = true)

    private fun incident(id: Long, verdict: Verdict, startMs: Long, actions: List<TxnId> = emptyList(), sims: Set<SimSlot> = setOf(sim0)) =
        Incident(
            id = IncidentId(id),
            type = IncidentType.FORCED_2G,
            verdict = verdict,
            verdictBeforeGates = verdict,
            sims = sims,
            cells = emptyList(),
            startNs = 0L,
            endNs = 0L,
            startEpochMs = startMs,
            endEpochMs = startMs,
            open = true,
            foldCount = 1,
            signals = emptyList(),
            gatesApplied = emptySet(),
            actionsTaken = actions,
            userVerdict = UserVerdict.NONE,
            reviewed = false,
        )

    @Test
    fun aTrackMergesSegmentsAndMarksChangesAndTheLastSampleHoldsToTheEnd() {
        val list = listOf(
            sample(0, NetType.NET_TYPE_LTE, 1),
            sample(1_000, NetType.NET_TYPE_LTE, 1),
            sample(2_000, NetType.NET_TYPE_LTE, 2),
            sample(3_000, NetType.NET_TYPE_GSM, 3),
        )
        val built = buildTrack(sim0, list, endMs = 100_000)

        assertThat(built.track.segments.map { it.netType }).containsExactly(NetType.NET_TYPE_LTE, NetType.NET_TYPE_GSM).inOrder()
        assertThat(built.track.segments.first().span).isEqualTo(TimeSpan(0, 3_000))
        assertThat(built.track.segments.last().span).isEqualTo(TimeSpan(3_000, 100_000))
        assertThat(built.track.towers).hasSize(3)
        assertThat(built.events.map { it.kind }).containsExactly(
            TimelineEventKind.TOWER_CHANGE,
            TimelineEventKind.NETWORK_CHANGE,
            TimelineEventKind.TOWER_CHANGE,
        ).inOrder()
    }

    @Test
    fun aLongSilenceBetweenSamplesIsNotBlind() {
        val list = listOf(sample(0, NetType.NET_TYPE_LTE, 1), sample(3_600_000, NetType.NET_TYPE_LTE, 1))

        val built = buildTrack(sim0, list, endMs = 7_200_000)

        assertThat(built.track.segments.single().span).isEqualTo(TimeSpan(0, 7_200_000))
    }

    @Test
    fun noSamplesGiveAnEmptyTrackAndDuplicateTimesAreSkipped() {
        assertThat(buildTrack(sim0, emptyList(), 10).track.segments).isEmpty()
        val dup = listOf(sample(5, NetType.NET_TYPE_LTE, 1), sample(5, NetType.NET_TYPE_LTE, 1))
        val built = buildTrack(sim0, dup, endMs = 6)
        assertThat(built.track.segments.single().span).isEqualTo(TimeSpan(5, 6))
    }

    @Test
    fun anIncidentOnSeveralSimsIsADeviceEvent() {
        val event = incidentEvent(incident(1, Verdict.WORTH_A_LOOK, 50, sims = setOf(SimSlot(0), SimSlot(1))))
        assertThat(event.sim).isEqualTo(SimSlot.DEVICE)
        assertThat(event.kind).isEqualTo(TimelineEventKind.INCIDENT)
        assertThat(incidentEvent(incident(2, Verdict.INFO, 50, actions = listOf(TxnId(3)))).protectedByAction).isTrue()
    }

    @Test
    fun anArrivalIsATimelineEventWithTheCountryCodeAndNoPosition() {
        val named = arrivalEvent(ArrivalRecord(70, sim0, "424", "United Arab Emirates", "new_country", 200))
        assertThat(named.kind).isEqualTo(TimelineEventKind.ARRIVAL)
        assertThat(named.sim).isEqualTo(sim0)
        assertThat(named.arrivalMcc).isEqualTo("424")
        assertThat(named.arrivalPlace).isEqualTo("United Arab Emirates")
        val unnamed = arrivalEvent(ArrivalRecord(80, SimSlot.DEVICE, "525", " ", "far_away", 90))
        assertThat(unnamed.arrivalPlace).isNull()
        assertThat(unnamed.sim.isDevice).isTrue()
    }

    @Test
    fun aStoredRegionCodeIsNamedInTheLanguageOfTheReaderWhenTheRowIsRead() {
        val record = ArrivalRecord(70, sim0, "424", "AE", "new_country", 200)
        assertThat(arrivalEvent(record, Locale.ENGLISH).arrivalPlace).isEqualTo("United Arab Emirates")
        assertThat(arrivalEvent(record, Locale.forLanguageTag("hi")).arrivalPlace).isNotEqualTo("United Arab Emirates")
        // A code that the system cannot name gives no place: the row then shows the country code.
        assertThat(arrivalEvent(record.copy(placeName = "ZZ"), Locale.ENGLISH).arrivalPlace).isNull()
        // Any other stored text is a place name and stays as stored.
        assertThat(arrivalEvent(record.copy(placeName = "Dubai"), Locale.ENGLISH).arrivalPlace).isEqualTo("Dubai")
    }

    @Test
    fun aTowerUseFoldGivesTheSameUsesInPartsAndLeavesItselfUnchanged() {
        val cell = key(NetType.NET_TYPE_LTE, 1)
        val list = listOf(
            sample(0, NetType.NET_TYPE_LTE, 1),
            sample(10, NetType.NET_TYPE_LTE, 1),
            sample(20, NetType.NET_TYPE_LTE, 2),
            sample(30, NetType.NET_TYPE_LTE, 1),
        )
        val fold = TowerUseFold(sim0, cell)
        list.take(2).forEach(fold::add)

        assertThat(fold.snapshot(list.drop(2))).isEqualTo(towerUses(sim0, cell, list))
        // The tail was added to a copy only: the fold still holds the first two samples.
        assertThat(fold.snapshot(emptyList()).map { it.span }).containsExactly(TimeSpan(0, 10))
        assertThat(fold.snapshot(list.drop(2))).isEqualTo(towerUses(sim0, cell, list))
    }

    @Test
    fun towerUsesFollowTheServingPeriods() {
        val cell = key(NetType.NET_TYPE_LTE, 1)
        val list = listOf(
            sample(0, NetType.NET_TYPE_LTE, 1),
            sample(10, NetType.NET_TYPE_LTE, 1),
            sample(20, NetType.NET_TYPE_LTE, 2),
            sample(30, NetType.NET_TYPE_LTE, 1),
        )
        val uses = towerUses(sim0, cell, list)
        assertThat(uses.map { it.span }).containsExactly(TimeSpan(0, 20), TimeSpan(30, 30)).inOrder()
        assertThat(towerUses(sim0, cell, emptyList())).isEmpty()
    }

    @Test
    fun incidentsAreNewestFirstWithoutDuplicates() {
        val list = listOf(incident(1, Verdict.INFO, 10), incident(2, Verdict.INFO, 30), incident(1, Verdict.INFO, 10))
        assertThat(StoreIncidentReader.newestFirst(list).map { it.id.value }).containsExactly(2L, 1L).inOrder()
        assertThat(boundedLimit(0)).isEqualTo(1)
        assertThat(boundedLimit(Int.MAX_VALUE)).isEqualTo(ReadLimits.MAX_ITEMS)
    }

    private fun record(id: Long, state: JournalState, revertOf: Long? = null) = JournalRecord(
        txnId = TxnId(id),
        featureId = "f",
        actionId = "a",
        mechanism = "m",
        target = "t",
        state = state,
        trigger = "user",
        abortReason = if (state == JournalState.ABORTED) "x" else null,
        revertOf = revertOf?.let(::TxnId),
        begunMs = 1,
        committedMs = if (state == JournalState.COMMITTED || state == JournalState.REVERTED) 2 else null,
        revertedMs = if (state == JournalState.REVERTED) 3 else null,
    )

    @Test
    fun onlyCommittedRecordsThatNothingRevertsAreRevertible() {
        val records = listOf(
            record(1, JournalState.COMMITTED),
            record(2, JournalState.COMMITTED),
            record(3, JournalState.COMMITTED, revertOf = 2),
            record(4, JournalState.ABORTED),
        )
        assertThat(StoreJournalReader.revertibleOf(records).map { it.txnId.value }).containsExactly(1L)
    }

    @Test
    fun weekCountsCountBlockedAttacksAndWorthALook() {
        val counts = StoreWeekSummaryReader.countsOf(
            listOf(
                incident(1, Verdict.LIKELY_ATTACK, 1, actions = listOf(TxnId(9))),
                incident(2, Verdict.LIKELY_ATTACK, 2),
                incident(3, Verdict.WORTH_A_LOOK, 3),
            ),
            newTowers = -1,
        )
        assertThat(counts.attacksBlocked).isEqualTo(1)
        assertThat(counts.worthALook).isEqualTo(1)
        assertThat(counts.newTowers).isEqualTo(0)
    }
}
