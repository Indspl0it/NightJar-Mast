package dev.nightjar.mast.context.twog

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.context.state.ContextRecords
import dev.nightjar.mast.core.api.model.detection.Incident
import dev.nightjar.mast.core.api.model.detection.IncidentId
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.TwoGPresence
import dev.nightjar.mast.core.api.model.detection.UserVerdict
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.entity.TwoGPresenceRecord
import dev.nightjar.mast.core.api.read.IncidentChange
import dev.nightjar.mast.core.api.read.IncidentUpdate
import dev.nightjar.mast.core.api.service.platform.Clock
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.coroutines.test.runTest
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.CellObserved
import nightjar.contract.v1.IntegrityAlg
import nightjar.contract.v1.Layer
import nightjar.contract.v1.NasProcedureObserved
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RegistrationState
import nightjar.contract.v1.SecurityModeObserved
import nightjar.contract.v1.SystemInfoObserved
import org.junit.Test
import java.time.ZoneOffset

/** The learned 2G presence per network and place: both rules, incidents, the place key and restart. */
class TwoGPresenceLearnerTest {

    private val clock = object : Clock {
        var elapsedNs = 0L
        var wallMs = WALL0
        override fun elapsedNs(): Long = elapsedNs
        override fun wallMs(): Long = wallMs
    }
    private val store = FakeRecords()
    private val position = FakePosition()
    private var records = ContextRecords(listOf(SimSlot(0), SimSlot(1)))
    private var learner = newLearner()

    private fun newLearner() = TwoGPresenceLearner(records, store, position, clock) { ZoneOffset.UTC }

    // Rule (a): GERAN neighbours on a secured LTE cell.

    @Test
    fun `SIB7 GERAN neighbours on a secured LTE cell make 2G normal with reason sib_geran`() = runTest {
        camp(PLMN_A)
        secure()
        feed(sib7(PLMN_A))
        val state = learner.state("001-01", placeP())
        assertThat(state).isEqualTo(TwoGState(TwoGPresence.TWO_G_NORMAL_HERE, TwoGReason.SIB_GERAN, 0))
        assertThat(state.evidence).isEqualTo("sib_geran")
        assertThat(store.rows.getValue("001-01" to placeP()).sibGeranSeen).isTrue()
        assertThat(context(0)).isEqualTo(TwoGPresence.TWO_G_NORMAL_HERE)
    }

    @Test
    fun `a framework 2G neighbour of the same network counts, of another network or without one does not`() = runTest {
        camp(PLMN_A)
        secure()
        feed(gsmNeighbour(mcc = "001", mnc = "02"))
        feed(gsmNeighbour(mcc = "", mnc = ""))
        assertThat(learner.state("001-01", placeP()).presence).isEqualTo(TwoGPresence.NOT_LEARNED)
        feed(gsmNeighbour(mcc = "001", mnc = "01"))
        assertThat(learner.state("001-01", placeP()).reason).isEqualTo(TwoGReason.SIB_GERAN)
    }

    @Test
    fun `GERAN neighbours without security or during authentication teach nothing`() = runTest {
        camp(PLMN_A)
        feed(event(nas = NasProcedureObserved(procedure = NasProcedureObserved.Procedure.PROCEDURE_AUTH_REQUEST)))
        feed(sib7(PLMN_A))
        assertThat(learner.state("001-01", placeP())).isEqualTo(TwoGState.NOT_LEARNED)
        assertThat(store.rows).isEmpty()
    }

    @Test
    fun `without a security state, registration with data attached counts as secured`() = runTest {
        camp(PLMN_A)
        feed(registration(NetType.NET_TYPE_LTE, data = false))
        feed(sib7(PLMN_A))
        assertThat(learner.state("001-01", placeP()).presence).isEqualTo(TwoGPresence.NOT_LEARNED)
        feed(registration(NetType.NET_TYPE_LTE, data = true))
        feed(sib7(PLMN_A))
        assertThat(learner.state("001-01", placeP()).reason).isEqualTo(TwoGReason.SIB_GERAN)
    }

    @Test
    fun `a SIB7 of a 2G cell or of another network's cell does not count`() = runTest {
        camp(PLMN_A)
        secure()
        feed(event(sib = SystemInfoObserved(sib = "SIB7", neighbour_count = 2, cell = lteCell("001", "02"))))
        feed(event(sib = SystemInfoObserved(sib = "SIB7", neighbour_count = 2, cell = CellKey(net_type = NetType.NET_TYPE_GSM))))
        feed(event(sib = SystemInfoObserved(sib = "SIB7", neighbour_count = 0, cell = lteCell("001", "01"))))
        assertThat(store.rows).isEmpty()
    }

    // Rule (b): days of 2G use.

    @Test
    fun `2G use on two days is not learned, a third day with no incident is`() = runTest {
        useTwoG(day = 0)
        useTwoG(day = 0, offsetMinutes = 30) // The same day counts once.
        useTwoG(day = 1)
        assertThat(learner.state("001-01", placeP())).isEqualTo(TwoGState(TwoGPresence.NOT_LEARNED, null, 2))
        useTwoG(day = 3)
        val state = learner.state("001-01", placeP())
        assertThat(state).isEqualTo(TwoGState(TwoGPresence.TWO_G_NORMAL_HERE, TwoGReason.DAYS_USED, 3))
        assertThat(state.evidence).isEqualTo("days_used days_seen=3")
        assertThat(store.rows.getValue("001-01" to placeP()))
            .isEqualTo(TwoGPresenceRecord("001-01", placeP(), daysSeen = 3, firstDay = DAY0, lastDay = DAY0 + 3))
    }

    @Test
    fun `a day with an incident does not count and the incident time is kept`() = runTest {
        useTwoG(day = 0)
        useTwoG(day = 1)
        learner.onIncident(incident(Verdict.WORTH_A_LOOK, atMs = dayMs(1) + 60_000))
        learner.onIncident(incident(Verdict.WORTH_A_LOOK, atMs = dayMs(1) + 60_000, change = IncidentChange.UPDATED))
        useTwoG(day = 1, offsetMinutes = 30)
        val row = store.rows.getValue("001-01" to placeP())
        assertThat(row.daysSeen).isEqualTo(1)
        assertThat(row.lastIncidentMs).isEqualTo(dayMs(1) + 60_000)
        useTwoG(day = 2)
        assertThat(learner.state("001-01", placeP()).presence).isEqualTo(TwoGPresence.NOT_LEARNED)
    }

    @Test
    fun `an incident before the 2G use of the day also stops that day from counting`() = runTest {
        useTwoG(day = 0)
        clockTo(day = 1, offsetMinutes = 0)
        position.fix = OwnFix(clock.wallMs, LAT_P, LON_P)
        // A serving cell report keeps the network fresh. Without a fresh registration it is no 2G use.
        feed(event(cell = CellObserved(cell = CellKey(net_type = NetType.NET_TYPE_GSM, mcc = "001", mnc = "01", tac_or_lac = 1, cell_id = 5), serving = true)))
        learner.onIncident(incident(Verdict.LIKELY_ATTACK, atMs = dayMs(1)))
        assertThat(store.rows.getValue("001-01" to placeP()).lastIncidentMs).isEqualTo(dayMs(1))
        useTwoG(day = 1, offsetMinutes = 10)
        assertThat(store.rows.getValue("001-01" to placeP()).daysSeen).isEqualTo(1)
    }

    @Test
    fun `an Info incident changes nothing`() = runTest {
        useTwoG(day = 0)
        learner.onIncident(incident(Verdict.INFO, atMs = dayMs(0)))
        assertThat(store.rows.getValue("001-01" to placeP()).lastIncidentMs).isNull()
        assertThat(store.rows.getValue("001-01" to placeP()).daysSeen).isEqualTo(1)
    }

    // Isolation and the place key.

    @Test
    fun `learning never carries over to another network or another place`() = runTest {
        camp(PLMN_A)
        secure()
        feed(sib7(PLMN_A))
        assertThat(learner.state("001-02", placeP())).isEqualTo(TwoGState.NOT_LEARNED)
        assertThat(learner.state("001-01", placeQ())).isEqualTo(TwoGState.NOT_LEARNED)
        clockTo(day = 0, offsetMinutes = 5)
        position.fix = OwnFix(clock.wallMs, LAT_Q, LON_Q)
        feed(event(cell = CellObserved(cell = lteCell("001", "01"), serving = true)))
        assertThat(context(0)).isEqualTo(TwoGPresence.NOT_LEARNED)
    }

    @Test
    fun `no recent fix or Use location off gives no place key, not learned and no row`() = runTest {
        position.useLocation = false
        camp(PLMN_A)
        secure()
        feed(sib7(PLMN_A))
        assertThat(learner.placeKey()).isNull()
        assertThat(context(0)).isEqualTo(TwoGPresence.NOT_LEARNED)
        assertThat(store.rows).isEmpty()

        position.useLocation = true
        position.fix = OwnFix(clock.wallMs - 11 * 60_000L, LAT_P, LON_P)
        clockTo(day = 0, offsetMinutes = 1)
        feed(sib7(PLMN_A))
        assertThat(store.rows).isEmpty()
    }

    @Test
    fun `place keys are geohash-7 cells and refuse positions that are not valid`() {
        assertThat(PlaceKeys.geohash(57.64911, 10.40744, 7)).isEqualTo("u4pruyd")
        assertThat(PlaceKeys.geohash(Double.NaN, 0.0, 7)).isNull()
        assertThat(PlaceKeys.geohash(91.0, 0.0, 7)).isNull()
        assertThat(PlaceKeys.of(OwnFix(0, 10.0, 10.0), nowMs = PlaceKeys.MAX_FIX_AGE_MS + 1)).isNull()
        assertThat(PlaceKeys.of(OwnFix(0, 10.0, 10.0), nowMs = PlaceKeys.MAX_FIX_AGE_MS)).hasLength(7)
    }

    // Persistence and failures.

    @Test
    fun `after a restart every state reads back the same`() = runTest {
        camp(PLMN_A)
        secure()
        feed(sib7(PLMN_A))
        useTwoG(day = 0, plmn = PLMN_B)
        val before = listOf(learner.state("001-01", placeP()), learner.state("001-02", placeP()))
        records = ContextRecords(listOf(SimSlot(0), SimSlot(1)))
        learner = newLearner()
        assertThat(listOf(learner.state("001-01", placeP()), learner.state("001-02", placeP()))).isEqualTo(before)
    }

    @Test
    fun `a failed read writes nothing and reads as not learned`() = runTest {
        store.rows["001-01" to placeP()] = TwoGPresenceRecord("001-01", placeP(), daysSeen = 5, firstDay = 1, lastDay = 9)
        store.failReads = true
        useTwoG(day = 0)
        assertThat(learner.state("001-01", placeP())).isEqualTo(TwoGState.NOT_LEARNED)
        assertThat(store.rows.getValue("001-01" to placeP()).daysSeen).isEqualTo(5)
        assertThat(learner.failures).isAtLeast(1)
        store.failReads = false
        assertThat(learner.state("001-01", placeP()).reason).isEqualTo(TwoGReason.DAYS_USED)
    }

    // Helpers.

    private class FakeRecords : TwoGPresenceRecords {
        val rows = LinkedHashMap<Pair<String, String>, TwoGPresenceRecord>()
        var failReads = false

        override suspend fun get(plmn: String, placeKey: String): TwoGPresenceRecord? {
            if (failReads) error("read failed")
            return rows[plmn to placeKey]
        }

        override suspend fun put(record: TwoGPresenceRecord) {
            rows[record.plmn to record.placeKey] = record
        }
    }

    private inner class FakePosition : OwnPositionSource {
        var useLocation = true
        var fix: OwnFix? = OwnFix(WALL0, LAT_P, LON_P)

        override suspend fun locationUseOn(): Boolean = useLocation

        override suspend fun latestFix(): OwnFix? = fix
    }

    private fun placeP(): String = PlaceKeys.geohash(LAT_P, LON_P, 7)!!

    private fun placeQ(): String = PlaceKeys.geohash(LAT_Q, LON_Q, 7)!!

    private fun context(sim: Int): TwoGPresence? = records.record(SimSlot(sim))?.value?.twoGPresence?.value

    private suspend fun feed(event: NormalizedEvent) {
        records.apply(event)
        learner.onEvent(event)
    }

    private suspend fun camp(plmn: Pair<String, String>) {
        feed(event(cell = CellObserved(cell = lteCell(plmn.first, plmn.second), serving = true)))
        feed(registration(NetType.NET_TYPE_LTE, data = true, plmn = plmn))
    }

    private suspend fun secure() {
        feed(
            event(
                smc = SecurityModeObserved(
                    layer = Layer.LAYER_NAS,
                    net_type = NetType.NET_TYPE_LTE,
                    int_alg = IntegrityAlg.INTEGRITY_ALG_EIA2,
                    accepted = true,
                ),
            ),
        )
    }

    private suspend fun useTwoG(day: Int, offsetMinutes: Long = 0, plmn: Pair<String, String> = PLMN_A) {
        clockTo(day, offsetMinutes)
        position.fix = OwnFix(clock.wallMs, LAT_P, LON_P)
        feed(event(cell = CellObserved(cell = CellKey(net_type = NetType.NET_TYPE_GSM, mcc = plmn.first, mnc = plmn.second, tac_or_lac = 1, cell_id = 5), serving = true)))
        feed(registration(NetType.NET_TYPE_GSM, data = false, plmn = plmn))
    }

    private fun clockTo(day: Int, offsetMinutes: Long) {
        clock.wallMs = dayMs(day) + offsetMinutes * 60_000L
        clock.elapsedNs = (clock.wallMs - WALL0) * 1_000_000L + 1_000_000_000L
    }

    private fun dayMs(day: Int): Long = WALL0 + day * 86_400_000L

    private fun sib7(plmn: Pair<String, String>) =
        event(sib = SystemInfoObserved(sib = "SIB7", neighbour_count = 3, cell = lteCell(plmn.first, plmn.second)))

    private fun gsmNeighbour(mcc: String, mnc: String) =
        event(cell = CellObserved(cell = CellKey(net_type = NetType.NET_TYPE_GSM, mcc = mcc, mnc = mnc, tac_or_lac = 2, cell_id = 9), serving = false))

    private fun registration(type: NetType, data: Boolean, plmn: Pair<String, String> = PLMN_A) = event(
        registration = RegistrationState(
            state = RegistrationState.State.STATE_REGISTERED_HOME,
            net_type = type,
            plmn_mcc = plmn.first,
            plmn_mnc = plmn.second,
            data_registered = data,
        ),
    )

    private fun lteCell(mcc: String, mnc: String) = CellKey(net_type = NetType.NET_TYPE_LTE, mcc = mcc, mnc = mnc, tac_or_lac = 1, cell_id = 7)

    private fun event(
        cell: CellObserved? = null,
        registration: RegistrationState? = null,
        smc: SecurityModeObserved? = null,
        sib: SystemInfoObserved? = null,
        nas: NasProcedureObserved? = null,
        sim: Int = 0,
    ): NormalizedEvent {
        clock.elapsedNs += 1_000_000L
        return NormalizedEvent(
            seq = clock.elapsedNs,
            ts_elapsed_ns = clock.elapsedNs,
            ts_wall_ms = clock.wallMs,
            sim = sim,
            cell_observed = cell,
            registration_state = registration,
            security_mode_observed = smc,
            system_info_observed = sib,
            nas_procedure_observed = nas,
        )
    }

    private fun incident(verdict: Verdict, atMs: Long, change: IncidentChange = IncidentChange.OPENED) = IncidentUpdate(
        incident = Incident(
            id = IncidentId(1),
            type = IncidentType.FORCED_2G,
            verdict = verdict,
            verdictBeforeGates = verdict,
            sims = setOf(SimSlot(0)),
            cells = emptyList(),
            startNs = 0,
            endNs = 0,
            startEpochMs = atMs,
            endEpochMs = atMs,
            open = true,
            foldCount = 1,
            signals = emptyList(),
            gatesApplied = emptySet(),
            actionsTaken = emptyList(),
            userVerdict = UserVerdict.NONE,
            reviewed = false,
        ),
        change = change,
        previousVerdict = if (change == IncidentChange.OPENED) null else verdict,
    )

    private companion object {
        /** Midnight UTC, so test days start at local day boundaries. */
        const val WALL0 = 1_789_948_800_000L
        val DAY0 = WALL0 / 86_400_000L
        val PLMN_A = "001" to "01"
        val PLMN_B = "001" to "02"
        // Synthetic places in the open sea, about 2.6 km apart.
        const val LAT_P = 13.3716
        const val LON_P = 63.4146
        const val LAT_Q = 13.3900
        const val LON_Q = 63.4300
    }
}
