package dev.nightjar.mast.ui.map.cell

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.entity.TowerRecord
import dev.nightjar.mast.core.api.read.CheckResult
import dev.nightjar.mast.core.api.read.MapPosition
import dev.nightjar.mast.core.api.read.PositionSource
import dev.nightjar.mast.core.api.read.TowerDetail
import dev.nightjar.mast.core.api.read.TowerRef
import dev.nightjar.mast.core.api.read.TrustCheck
import dev.nightjar.mast.core.api.read.TrustCheckKind
import dev.nightjar.mast.ui.map.tower.TowerIdentifiers
import dev.nightjar.mast.ui.map.tower.TowerUiState
import dev.nightjar.mast.ui.map.tower.TowerUseItem
import dev.nightjar.mast.core.api.model.tower.TowerState
import dev.nightjar.mast.core.api.model.tower.TowerStateSetter
import dev.nightjar.mast.ui.map.tower.TowerVerdict
import dev.nightjar.mast.ui.map.tower.TrustRow
import dev.nightjar.mast.ui.map.tower.TrustSave
import dev.nightjar.mast.ui.map.tower.toState
import nightjar.contract.v1.NetType
import org.junit.Test
import java.time.ZoneOffset

class CellModelTest {
    // Saturday 2026-11-21 14:00 UTC.
    private val now = 1_795_269_600_000L
    private val day = 86_400_000L
    private val hour = 3_600_000L
    private val zone = ZoneOffset.UTC

    private fun use(startAgoMs: Long, lengthMs: Long, sim: Int = 0) =
        TowerUseItem(sim, now - startAgoMs, now - startAgoMs + lengthMs, NetType.NET_TYPE_LTE)

    private fun ready(
        uses: List<TowerUseItem> = emptyList(),
        checks: List<TrustRow> = emptyList(),
        lastSeenMs: Long? = null,
    ) = TowerUiState.Ready(
        cellKey = "lte:001-01:1:7",
        trusted = false,
        isNew = false,
        placeName = null,
        checks = checks,
        linkedIncident = null,
        uses = uses,
        claimedMetres = null,
        measuredMetres = null,
        identifiers = TowerIdentifiers(NetType.NET_TYPE_LTE, "001-01", 1L, 7L, null, null, null, null),
        trustSave = TrustSave.IDLE,
        nowMs = now,
        lastSeenMs = lastSeenMs,
    )

    @Test
    fun theStripHasFourteenLocalDaysEndingToday() {
        val cu = cellUse(ready(), zone)
        assertThat(cu.perDayMs).hasSize(USE_DAYS)
        assertThat(cu.lastDay.toString()).isEqualTo("2026-11-21")
        assertThat(cu.firstDay.toString()).isEqualTo("2026-11-08")
        assertThat(cu.isEmpty).isTrue()
    }

    @Test
    fun useIsSplitAtLocalMidnight() {
        // 23:00 on the 20th to 01:00 on the 21st: one hour on each day.
        val start = now - 15 * hour
        val split = TowerUseItem(0, start, start + 2 * hour, NetType.NET_TYPE_LTE)
        val cu = cellUse(listOf(split), now, zone)
        assertThat(cu.perDayMs[USE_DAYS - 2]).isEqualTo(hour)
        assertThat(cu.perDayMs[USE_DAYS - 1]).isEqualTo(hour)
        assertThat(cu.daysUsed).isEqualTo(2)
        assertThat(cu.totalMs).isEqualTo(2 * hour)
    }

    @Test
    fun useOutsideTheWindowIsNotCounted() {
        val old = use(startAgoMs = 20 * day, lengthMs = hour)
        val cu = cellUse(listOf(old), now, zone)
        assertThat(cu.totalMs).isEqualTo(0L)
        assertThat(cu.useCount).isEqualTo(0)
    }

    @Test
    fun twoSimsOnTheCellCountTwice() {
        val cu = cellUse(listOf(use(2 * hour, hour, sim = 0), use(2 * hour, hour, sim = 1)), now, zone)
        assertThat(cu.totalMs).isEqualTo(2 * hour)
        assertThat(cu.daysUsed).isEqualTo(1)
        assertThat(cu.useCount).isEqualTo(2)
        assertThat(cu.maxMs).isEqualTo(2 * hour)
    }

    @Test
    fun lastSeenFallsBackToTheLatestUse() {
        val state = ready(uses = listOf(use(5 * hour, hour), use(3 * hour, hour)))
        assertThat(state.lastSeen()).isEqualTo(now - 2 * hour)
        assertThat(state.firstSeen()).isEqualTo(now - 5 * hour)
        assertThat(state.seenNow()).isFalse()
    }

    @Test
    fun aRecentRecordTimeReadsNow() {
        assertThat(ready(lastSeenMs = now - 5 * 60_000L).seenNow()).isTrue()
        assertThat(ready(lastSeenMs = now - 11 * 60_000L).seenNow()).isFalse()
        assertThat(ready().seenNow()).isFalse()
    }

    @Test
    fun trustCountsSeparatePassedFailedAndNotMeasured() {
        val state = ready(
            checks = listOf(
                TrustRow(TrustCheckKind.SEEN_BEFORE, CheckResult.PASS),
                TrustRow(TrustCheckKind.DISTANCE, CheckResult.NOT_CHECKED, notMeasuredOn5g = true),
                TrustRow(TrustCheckKind.BAND, CheckResult.FAIL),
                TrustRow(TrustCheckKind.NEIGHBOURS, CheckResult.PASS),
                TrustRow(TrustCheckKind.ENCRYPTION, CheckResult.PASS),
            ),
        )
        val counts = state.trustCounts()
        assertThat(counts.passed).isEqualTo(3)
        assertThat(counts.failed).isEqualTo(1)
        assertThat(counts.total).isEqualTo(5)
    }

    @Test
    fun theHeaderFollowsTheVerdict() {
        val unchecked = ready(checks = TrustCheckKind.entries.map { TrustRow(it, CheckResult.NOT_CHECKED) })
        assertThat(unchecked.verdict).isEqualTo(TowerVerdict.NOT_CHECKED)
        assertThat(unchecked.header()).isEqualTo(CellHeader.NOT_CHECKED)
        assertThat(unchecked.copy(trusted = true).header()).isEqualTo(CellHeader.KNOWN)
        assertThat(unchecked.copy(userUntrusted = true).header()).isEqualTo(CellHeader.UNTRUSTED)
        val failed = ready(checks = listOf(TrustRow(TrustCheckKind.BAND, CheckResult.FAIL)))
        assertThat(failed.header()).isEqualTo(CellHeader.UNTRUSTED)
    }

    @Test
    fun theStateDecidesTheVerdictBeforeTheChecks() {
        val unchecked = ready(checks = TrustCheckKind.entries.map { TrustRow(it, CheckResult.NOT_CHECKED) })
        // An untrusted state (an app mark, or Threat-level evidence) is untrusted with no failed check.
        val untrusted = unchecked.copy(state = TowerState.UNTRUSTED, stateSetBy = TowerStateSetter.APP)
        assertThat(untrusted.verdict).isEqualTo(TowerVerdict.UNTRUSTED)
        assertThat(untrusted.header()).isEqualTo(CellHeader.UNTRUSTED)
        // A suspect tower is its own verdict and never reads as untrusted.
        val suspect = unchecked.copy(state = TowerState.SUSPECT, stateSetBy = TowerStateSetter.APP)
        assertThat(suspect.verdict).isEqualTo(TowerVerdict.SUSPECT)
        assertThat(suspect.header()).isEqualTo(CellHeader.SUSPECT)
        // A known tower with a state is trusted, a new one is new.
        assertThat(unchecked.copy(trusted = true, state = TowerState.KNOWN).header()).isEqualTo(CellHeader.KNOWN)
        assertThat(unchecked.copy(isNew = true, state = TowerState.NEW).header()).isEqualTo(CellHeader.NEW)
        // The user's mark wins over a state of the app.
        assertThat(unchecked.copy(userUntrusted = true, state = TowerState.KNOWN).header()).isEqualTo(CellHeader.UNTRUSTED)
    }

    @Test
    fun hexIsUpperCase() {
        assertThat(hexOf(31205)).isEqualTo("79E5")
    }

    @Test
    fun theReadModelGivesThePositionAndItsUncertainty() {
        val record = TowerRecord(
            radio = NetType.NET_TYPE_LTE,
            mcc = 1,
            mnc = 1,
            area = 1,
            cid = 7,
            lat = 12.91,
            lon = 77.61,
            rangeM = 900,
            lastSeenMs = now - 1_000L,
        )
        val detail = TowerDetail(
            tower = TowerRef("lte:001-01:1:7", NetType.NET_TYPE_LTE, state = TowerState.KNOWN),
            record = record,
            checks = listOf(TrustCheck(TrustCheckKind.SEEN_BEFORE, CheckResult.PASS)),
            positionUncertaintyM = 400,
            // The placed position, not the record's fix average: the read model sets it.
            position = MapPosition(12.91, 77.61),
            positionSource = PositionSource.DATABASE,
        )
        val state = detail.toState(TrustSave.IDLE, now)
        assertThat(state.position).isEqualTo(MapPosition(12.91, 77.61))
        assertThat(state.uncertaintyM).isEqualTo(400)
        assertThat(state.lastSeenMs).isEqualTo(now - 1_000L)
        // Without a placed position there is no figure: the record range came from the user's own fixes.
        assertThat(detail.let { TowerDetail(it.tower, it.record, it.checks) }.toState(TrustSave.IDLE, now).uncertaintyM)
            .isNull()
    }

    @Test
    fun aCellWithNoRecordHasNoPosition() {
        val detail = TowerDetail(
            tower = TowerRef("lte:001-01:1:7", NetType.NET_TYPE_LTE),
            record = null,
            checks = emptyList(),
        )
        val state = detail.toState(TrustSave.IDLE, now)
        assertThat(state.position).isNull()
        assertThat(state.uncertaintyM).isNull()
    }
}
