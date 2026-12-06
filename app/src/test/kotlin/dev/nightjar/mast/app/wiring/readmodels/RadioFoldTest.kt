package dev.nightjar.mast.app.wiring.readmodels

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.dal.api.plugin.SimSlot
import nightjar.contract.v1.CellKey
import nightjar.contract.v1.CellObserved
import nightjar.contract.v1.CipherAlg
import nightjar.contract.v1.NetType
import nightjar.contract.v1.NormalizedEvent
import nightjar.contract.v1.RegistrationState
import nightjar.contract.v1.SecurityModeObserved
import org.junit.Test

class RadioFoldTest {

    private val sim0 = SimSlot(0)

    private fun lteKey(cid: Long, pci: Int = 1) = CellKey(
        net_type = NetType.NET_TYPE_LTE,
        mcc = "001",
        mnc = "01",
        tac_or_lac = 7,
        cell_id = cid,
        pci = pci,
        arfcn = 1300,
        band = "B3",
    )

    private fun cell(key: CellKey, serving: Boolean, rsrp: Int = -95, atMs: Long = 1_000L, sim: Int = 0) = NormalizedEvent(
        seq = atMs,
        sim = sim,
        ts_wall_ms = atMs,
        cell_observed = CellObserved(cell = key, serving = serving, registered = serving, rsrp = rsrp, operator_long = "Test Net"),
    )

    @Test
    fun aServingReportGivesTheLiveCellAndTower() {
        val fold = RadioFold()
        assertThat(fold.apply(cell(lteKey(100), serving = true), nowMs = 1_000L)).isTrue()

        val live = fold.live(sim0, nowMs = 2_000L, staleAfterMs = 60_000L)

        assertThat(live).isNotNull()
        assertThat(live!!.serving?.netType).isEqualTo(NetType.NET_TYPE_LTE)
        assertThat(live.serving?.rsrp).isEqualTo(-95.0)
        assertThat(live.tower?.netType).isEqualTo(NetType.NET_TYPE_LTE)
        assertThat(live.carrierName).isEqualTo("Test Net")
        assertThat(live.carriers.single().primary).isTrue()
        assertThat(live.stale).isFalse()
        assertThat(live.encrypted).isNull()
    }

    @Test
    fun theSummaryNamesEachSimWithoutCellIdentities() {
        val fold = RadioFold()
        assertThat(fold.summary()).isEmpty()
        fold.apply(cell(lteKey(100), serving = true, sim = 1), 1_000L)
        fold.apply(cell(lteKey(200, pci = 7), serving = false, sim = 0), 1_000L)

        assertThat(fold.summary()).isEqualTo(
            "SIM 1: serving=none registration=none type=none neighbours=yes; " +
                "SIM 2: serving=NET_TYPE_LTE registration=none type=none neighbours=no",
        )
        assertThat(fold.summary()).doesNotContain("100")
    }

    @Test
    fun theSummaryNamesTheNetworkTypeOfTheRegistration() {
        val fold = RadioFold()
        fold.apply(
            NormalizedEvent(
                seq = 1L,
                sim = 0,
                ts_wall_ms = 1_000L,
                registration_state = RegistrationState(
                    state = RegistrationState.State.STATE_REGISTERED_HOME,
                    net_type = NetType.NET_TYPE_NR_SA,
                ),
            ),
            1_000L,
        )

        assertThat(fold.summary()).isEqualTo(
            "SIM 1: serving=none registration=STATE_REGISTERED_HOME type=NET_TYPE_NR_SA neighbours=no",
        )
    }

    @Test
    fun theServingCellIsNoLongerANeighbour() {
        val fold = RadioFold()
        fold.apply(cell(lteKey(200, pci = 7), serving = false), 1_000L)
        fold.apply(cell(lteKey(200, pci = 7), serving = true), 2_000L)

        val live = fold.live(sim0, 2_000L, 60_000L)!!
        assertThat(live.serving).isNotNull()
        assertThat(live.neighbours).isEmpty()
    }

    @Test
    fun noReportGivesNoLiveStateAndUnknownService() {
        val fold = RadioFold()
        assertThat(fold.live(sim0, 0L, 1L)).isNull()
        assertThat(fold.inService(sim0)).isNull()
        assertThat(fold.netType(sim0)).isNull()
    }

    @Test
    fun neighboursAreKeptBoundedAndAgeOut() {
        val fold = RadioFold()
        fold.apply(cell(lteKey(100), serving = true), 1_000L)
        repeat(RadioFold.MAX_NEIGHBOURS + 5) { i -> fold.apply(cell(lteKey(200L + i, pci = i), serving = false), 1_000L) }

        val now = fold.live(sim0, 1_000L, 60_000L)!!
        assertThat(now.neighbours).hasSize(RadioFold.MAX_NEIGHBOURS)

        val later = fold.live(sim0, 1_000L + RadioFold.NEIGHBOUR_TTL_MS + 1, Long.MAX_VALUE)!!
        assertThat(later.neighbours).isEmpty()
    }

    @Test
    fun theNeighbourCountComesFromTheServingReportAndTheNeighbourList() {
        val fold = RadioFold()
        assertThat(fold.live(sim0, 1_000L, 60_000L)).isNull()

        // Only a registration: no serving cell, so no count.
        fold.apply(
            NormalizedEvent(
                seq = 1L,
                sim = 0,
                ts_wall_ms = 1_000L,
                registration_state = RegistrationState(state = RegistrationState.State.STATE_REGISTERED_HOME),
            ),
            1_000L,
        )
        assertThat(fold.live(sim0, 1_000L, 60_000L)!!.neighbourCount).isNull()

        // A serving report that lists no neighbour: 0, a known fact.
        fold.apply(cell(lteKey(100), serving = true), 1_000L)
        assertThat(fold.live(sim0, 1_000L, 60_000L)!!.neighbourCount).isEqualTo(0)
        assertThat(fold.summary()).endsWith("neighbours=no")

        // The serving report counts 3 neighbours; unchanged neighbours are not sent again, so the list is empty.
        val withCount = cell(lteKey(100), serving = true).let { it.copy(cell_observed = it.cell_observed!!.copy(neighbour_count = 3)) }
        fold.apply(withCount, 2_000L)
        assertThat(fold.live(sim0, 2_000L, 60_000L)!!.neighbourCount).isEqualTo(3)
        assertThat(fold.summary()).endsWith("neighbours=yes")

        // A longer neighbour list than the serving count wins.
        repeat(5) { i -> fold.apply(cell(lteKey(300L + i, pci = 20 + i), serving = false), 2_000L) }
        assertThat(fold.live(sim0, 2_000L, 60_000L)!!.neighbourCount).isEqualTo(5)
    }

    @Test
    fun anOldReportIsStale() {
        val fold = RadioFold()
        fold.apply(cell(lteKey(100), serving = true, atMs = 1_000L), 1_000L)
        assertThat(fold.live(sim0, 100_000L, 60_000L)!!.stale).isTrue()
    }

    @Test
    fun cipheringIsKnownOnlyWhenReported() {
        val fold = RadioFold()
        val noFlag = NormalizedEvent(sim = 0, ts_wall_ms = 5L, security_mode_observed = SecurityModeObserved())
        assertThat(fold.apply(noFlag, 5L)).isFalse()

        fold.apply(NormalizedEvent(sim = 0, ts_wall_ms = 6L, security_mode_observed = SecurityModeObserved(ciphering_on = false)), 6L)
        assertThat(fold.live(sim0, 6L, 60_000L)!!.encrypted).isFalse()
    }

    @Test
    fun theAlgorithmOfA4gOr5gRadioGivesTheCipheringState() {
        val fold = RadioFold()
        fun smc(alg: CipherAlg, at: Long) =
            NormalizedEvent(sim = 0, ts_wall_ms = at, security_mode_observed = SecurityModeObserved(enc_alg = alg))

        assertThat(fold.apply(smc(CipherAlg.CIPHER_ALG_NOT_SIGNALLED, 5L), 5L)).isFalse()
        assertThat(fold.live(sim0, 5L, 60_000L)).isNull()

        assertThat(fold.apply(smc(CipherAlg.CIPHER_ALG_EEA2, 6L), 6L)).isTrue()
        assertThat(fold.live(sim0, 6L, 60_000L)!!.encrypted).isTrue()

        fold.apply(smc(CipherAlg.CIPHER_ALG_NEA0, 7L), 7L)
        assertThat(fold.live(sim0, 7L, 60_000L)!!.encrypted).isFalse()

        fold.apply(smc(CipherAlg.CIPHER_ALG_NEA1, 8L), 8L)
        assertThat(fold.live(sim0, 8L, 60_000L)!!.encrypted).isTrue()
    }

    @Test
    fun registrationGivesServiceAndNetworkType() {
        val fold = RadioFold()
        fold.apply(
            NormalizedEvent(
                sim = 1,
                ts_wall_ms = 9L,
                registration_state = RegistrationState(state = RegistrationState.State.STATE_NO_SERVICE, net_type = NetType.NET_TYPE_UMTS),
            ),
            9L,
        )
        assertThat(fold.inService(SimSlot(1))).isFalse()
        assertThat(fold.netType(SimSlot(1))).isEqualTo(NetType.NET_TYPE_UMTS)
        assertThat(fold.slots).containsExactly(SimSlot(1))
    }

    @Test
    fun deviceWideAndUnrelatedEventsChangeNothing() {
        val fold = RadioFold()
        assertThat(fold.apply(NormalizedEvent(sim = -1, cell_observed = CellObserved(cell = lteKey(1), serving = true)), 1L)).isFalse()
        assertThat(fold.apply(NormalizedEvent(sim = 0), 1L)).isFalse()
        assertThat(fold.slots).isEmpty()
    }

    @Test
    fun theFoldKeepsAtMostEightSims() {
        val fold = RadioFold()
        repeat(RadioFold.MAX_SIMS + 2) { i -> fold.apply(cell(lteKey(100), serving = true, sim = i), 1L) }
        assertThat(fold.slots).hasSize(RadioFold.MAX_SIMS)
    }

    @Test
    fun aTowerReferenceNeedsAMatchingNetworkType() {
        val key = checkNotNull(dev.nightjar.mast.core.api.model.CellKeys.fromProto(lteKey(5)))
        assertThat(RadioFold.towerRef(key, NetType.NET_TYPE_LTE)).isNotNull()
        assertThat(RadioFold.towerRef(key, NetType.NET_TYPE_GSM)).isNull()
        assertThat(RadioFold.towerRef(key, null)).isNull()
        assertThat(RadioFold.towerRef("not a key", NetType.NET_TYPE_LTE)).isNull()
    }
}
