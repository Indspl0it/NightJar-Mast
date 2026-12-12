package dev.nightjar.mast.ui.timeline.day.ui

import android.content.res.Resources
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.IncidentCategory
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.detection.Verdict
import dev.nightjar.mast.core.api.model.tower.TowerState
import dev.nightjar.mast.core.api.read.TimeSpan
import dev.nightjar.mast.core.api.read.TimelineEventKind
import dev.nightjar.mast.ui.timeline.day.TimelineFixtures
import dev.nightjar.mast.ui.timeline.day.TimelineFixtures.DAY_START
import dev.nightjar.mast.ui.timeline.day.TimelineFixtures.HOUR
import dev.nightjar.mast.ui.timeline.day.TimelineFixtures.MINUTE
import dev.nightjar.mast.ui.timeline.day.TimelineFixtures.NOW
import dev.nightjar.mast.ui.timeline.day.TimelineFixtures.TODAY
import dev.nightjar.mast.ui.timeline.day.vm.InfoRow
import dev.nightjar.mast.ui.timeline.day.vm.LoadedRange
import dev.nightjar.mast.ui.timeline.day.vm.TileKind
import dev.nightjar.mast.ui.timeline.day.vm.TimelineContent
import dev.nightjar.mast.ui.timeline.day.vm.TimelineControls
import dev.nightjar.mast.ui.timeline.day.vm.TimelineFilter
import dev.nightjar.mast.ui.timeline.day.vm.TimelineRange
import dev.nightjar.mast.ui.timeline.day.vm.TimelineRow
import dev.nightjar.mast.ui.timeline.day.vm.TimelineScope
import dev.nightjar.mast.ui.timeline.day.vm.TimelineTile
import dev.nightjar.mast.ui.timeline.day.vm.TimelineUiState
import dev.nightjar.mast.ui.timeline.day.vm.buildReady
import dev.nightjar.mast.ui.timeline.day.vm.foldEvents
import dev.nightjar.mast.ui.timeline.day.vm.mergeItems
import dev.nightjar.mast.ui.timeline.day.vm.windowOf
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Locale

/** The words of the timeline: tile values, row titles and sub-lines, labels, empty and limit text. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en-rGB")
class TimelineTextTest {
    private val resources: Resources = RuntimeEnvironment.getApplication().resources
    private val zone = ZoneOffset.UTC
    private val locale = Locale.UK

    private fun tile(kind: TileKind, value: Long, previous: Long? = null) = TimelineTile(kind, value, previous)

    private fun rowsOf(vararg events: dev.nightjar.mast.core.api.read.TimelineEvent): List<TimelineRow> =
        foldEvents(events.toList(), zone)

    @Test
    fun `a time tile reads in minutes under one hour and in hours above it`() {
        assertThat(tileText(tile(TileKind.TWO_G, 0), resources)).isEqualTo(TileText("0", "min"))
        assertThat(tileText(tile(TileKind.TWO_G, 30_000L), resources)).isEqualTo(TileText("<1", "min"))
        assertThat(tileText(tile(TileKind.TWO_G, 8 * MINUTE), resources)).isEqualTo(TileText("8", "min"))
        assertThat(tileText(tile(TileKind.TWO_G, 90 * MINUTE), resources)).isEqualTo(TileText("1.5", "h"))
        assertThat(tileText(tile(TileKind.TWO_G, 2 * HOUR), resources)).isEqualTo(TileText("2", "h"))
        assertThat(tileText(tile(TileKind.TWO_G, 14 * HOUR + 20 * MINUTE), resources)).isEqualTo(TileText("14", "h"))
        assertThat(tileText(tile(TileKind.INCIDENTS, 4), resources)).isEqualTo(TileText("4", null))
    }

    @Test
    fun `a tile label agrees with its count`() {
        assertThat(tileLabel(tile(TileKind.INCIDENTS, 1), resources)).isEqualTo("Alert")
        assertThat(tileLabel(tile(TileKind.INCIDENTS, 2), resources)).isEqualTo("Alerts")
        assertThat(tileLabel(tile(TileKind.NEW_CELLS, 1), resources)).isEqualTo("New tower")
        assertThat(tileLabel(tile(TileKind.TWO_G, 5), resources)).isEqualTo("On 2G")
    }

    @Test
    fun `the trend compares with the range before and says nothing when there is none`() {
        assertThat(tileTrend(tile(TileKind.INCIDENTS, 4), resources)).isNull()
        val up = tileTrend(tile(TileKind.INCIDENTS, 4, previous = 1), resources)
        assertThat(up?.direction?.name).isEqualTo("Up")
        assertThat(up?.amount).isEqualTo("3")
        val down = tileTrend(tile(TileKind.TWO_G, HOUR, previous = 3 * HOUR), resources)
        assertThat(down?.direction?.name).isEqualTo("Down")
        assertThat(down?.amount).isEqualTo("2 h")
        assertThat(tileTrend(tile(TileKind.NEW_CELLS, 2, previous = 2), resources)?.direction?.name).isEqualTo("Same")
    }

    @Test
    fun `a duration reads in hours and minutes`() {
        assertThat(durationText(10_000L, resources)).isEqualTo("<1 min")
        assertThat(durationText(12 * MINUTE, resources)).isEqualTo("12 min")
        assertThat(durationText(5 * HOUR, resources)).isEqualTo("5 h")
        assertThat(durationText(HOUR + 30 * MINUTE, resources)).isEqualTo("1 h 30 min")
    }

    @Test
    fun `the stepper label names the day, the 7 days or the month`() {
        val day = windowOf(TimelineRange.DAY, TODAY, TODAY)
        assertThat(windowLabel(day, TODAY, locale)).isEqualTo("Sat 21 Nov")
        val week = windowOf(TimelineRange.WEEK, TODAY, TODAY)
        assertThat(windowLabel(week, TODAY, locale)).isEqualTo("15–21 Nov")
        val crossing = windowOf(TimelineRange.WEEK, LocalDate.of(2026, 12, 2), LocalDate.of(2026, 12, 2))
        assertThat(windowLabel(crossing, LocalDate.of(2026, 12, 2), locale)).isEqualTo("26 Nov–2 Dec")
        val month = windowOf(TimelineRange.MONTH, TODAY, TODAY)
        assertThat(windowLabel(month, TODAY, locale)).isEqualTo("1–30 Nov")
        // Another year than today shows the year.
        assertThat(windowLabel(windowOf(TimelineRange.DAY, TODAY, TODAY), LocalDate.of(2027, 1, 5), locale))
            .isEqualTo("Sat 21 Nov 2026")
    }

    @Test
    fun `an incident row names the type, the verdict, the SIM and the action`() {
        val row = rowsOf(
            TimelineFixtures.incident(DAY_START + 14 * HOUR, 1, Verdict.LIKELY_ATTACK, IncidentType.ENCRYPTION_OFF, blocked = true),
        ).single()
        assertThat(rowTitle(row, resources)).isEqualTo("Encryption off")
        assertThat(rowSub(row, TimelineRange.DAY, zone, resources, locale)).isEqualTo("Threat · SIM 1 · Blocked")
        assertThat(rowEnd(row, TimelineRange.DAY, zone, locale)).isEqualTo("14:00")
        // The 7-day list puts rows under a day header: the time stays at the end.
        assertThat(rowSub(row, TimelineRange.WEEK, zone, resources, locale)).isEqualTo("Threat · SIM 1 · Blocked")
        assertThat(rowEnd(row, TimelineRange.WEEK, zone, locale)).isEqualTo("14:00")
        // The month has no headers: the time goes into the sub line and the date to the end.
        assertThat(rowSub(row, TimelineRange.MONTH, zone, resources, locale)).isEqualTo("Threat · SIM 1 · Blocked · 14:00")
        assertThat(rowEnd(row, TimelineRange.MONTH, zone, locale)).isEqualTo("21 Nov")
    }

    @Test
    fun `the 7 day list groups rows by local day, newest day first, under a header`() {
        val rows = rowsOf(
            TimelineFixtures.incident(DAY_START + 14 * HOUR, 1, Verdict.LIKELY_ATTACK),
            TimelineFixtures.incident(DAY_START + 2 * HOUR, 2, Verdict.WORTH_A_LOOK),
            TimelineFixtures.incident(DAY_START - 3 * HOUR, 3, Verdict.WORTH_A_LOOK),
        )
        val groups = groupByDay(mergeItems(rows, emptyList(), zone))
        assertThat(groups.map { it.first }).containsExactly(TODAY, TODAY.minusDays(1)).inOrder()
        assertThat(groups.map { it.second.size }).containsExactly(2, 1).inOrder()
        assertThat(dayHeader(TODAY, locale)).isEqualTo("Sat 21 Nov")
    }

    private fun info(
        day: LocalDate = TODAY,
        type: IncidentType = IncidentType.SIM_ID_REQUESTED,
        sims: List<Int> = listOf(0),
        count: Int = 1,
        firstMs: Long = DAY_START + 9 * HOUR + 12 * MINUTE,
        lastMs: Long = firstMs,
        incidentId: Long? = null,
    ) = InfoRow("info:$day:${type.key}", day, type, sims, count, firstMs, lastMs, incidentId)

    @Test
    fun `an Info row has the incident type as its title, never the word Info`() {
        IncidentType.entries.forEach { type ->
            assertThat(infoTitle(info(type = type), resources)).isNotEqualTo("Info")
        }
        assertThat(infoTitle(info(type = IncidentType.SIM_ID_REQUESTED), resources)).isEqualTo("Identity requests")
        // Even an alert lane mark without a type never reads Info.
        assertThat(resources.getString(incidentTitleRes(null))).isEqualTo("Alert")
    }

    @Test
    fun `an Info row names its layer, SIMs, count and time span`() {
        val one = info()
        assertThat(infoSub(one, zone, resources, locale)).isEqualTo("Info · SIM 1 · 09:12")
        val many = info(sims = listOf(0, 1), count = 14, lastMs = DAY_START + 17 * HOUR + 40 * MINUTE)
        assertThat(infoSub(many, zone, resources, locale)).isEqualTo("Info · SIM 1, SIM 2 · 14 times · 09:12–17:40")
        val device = info(sims = emptyList(), count = 2, lastMs = DAY_START + 9 * HOUR + 12 * MINUTE + 5 * MINUTE)
        assertThat(infoSub(device, zone, resources, locale)).isEqualTo("Info · Whole phone · 2 times · 09:12–09:17")
        // Findings inside one minute show one time.
        val burst = info(count = 5, lastMs = DAY_START + 9 * HOUR + 12 * MINUTE + 20_000L)
        assertThat(infoSub(burst, zone, resources, locale)).isEqualTo("Info · SIM 1 · 5 times · 09:12")
    }

    @Test
    fun `an Info row ends with the time of its last finding, and with the date in the month list`() {
        val row = info(lastMs = DAY_START + 17 * HOUR + 40 * MINUTE)
        assertThat(infoEnd(row, TimelineRange.DAY, zone, locale)).isEqualTo("17:40")
        assertThat(infoEnd(row, TimelineRange.WEEK, zone, locale)).isEqualTo("17:40")
        assertThat(infoEnd(row, TimelineRange.MONTH, zone, locale)).isEqualTo("21 Nov")
    }

    @Test
    fun `an Info row sits under its day after the alerts of that day`() {
        val alerts = rowsOf(
            TimelineFixtures.incident(DAY_START + 2 * HOUR, 1, Verdict.WORTH_A_LOOK),
            TimelineFixtures.incident(DAY_START - 3 * HOUR, 2, Verdict.LIKELY_ATTACK),
        )
        // The Info row is newer than the alert of the same day, and still comes after it.
        val items = mergeItems(alerts, listOf(info(lastMs = DAY_START + 20 * HOUR)), zone)
        assertThat(items.map { it::class.simpleName }).containsExactly("Event", "Info", "Event").inOrder()
        val groups = groupByDay(items)
        assertThat(groups.map { it.first }).containsExactly(TODAY, TODAY.minusDays(1)).inOrder()
        assertThat(groups.map { it.second.size }).containsExactly(2, 1).inOrder()
    }

    @Test
    fun `every category has a chip label`() {
        val labels = IncidentCategory.entries.map { resources.getString(categoryLabelRes(it)) }
        assertThat(labels).containsExactly(
            "Encryption", "Identity", "Towers", "Network", "Location", "SIM and calls", "Phone",
        ).inOrder()
        assertThat(emptyText(TimelineFilter.ALL, resources, IncidentCategory.TOWERS))
            .isEqualTo("Towers rows in this range: none.")
    }

    @Test
    fun `a day with a monitoring gap shows the same four tiles as any other day`() {
        val day = TimelineFixtures.day(blind = listOf(TimeSpan(DAY_START + 2 * HOUR, DAY_START + 7 * HOUR)))
        assertThat(ready(listOf(day)).tiles.map { it.kind })
            .containsExactly(TileKind.INCIDENTS, TileKind.TWO_G, TileKind.NEW_CELLS, TileKind.NIGHTJAR_CHANGES).inOrder()
    }

    @Test
    fun `an info incident shows its type and the info level`() {
        val row = rowsOf(
            TimelineFixtures.incident(DAY_START + HOUR, 3, Verdict.INFO, IncidentType.NETWORK_DOWNGRADED),
        ).single()
        assertThat(rowTitle(row, resources)).isEqualTo("Lower network type")
        assertThat(rowSub(row, TimelineRange.DAY, zone, resources, locale)).isEqualTo("Info · SIM 1")
    }

    @Test
    fun `a fold names its count and where it ends`() {
        val row = rowsOf(
            TimelineFixtures.cellChange(DAY_START + 9 * HOUR + 10 * MINUTE, sim = TimelineFixtures.SIM1),
            TimelineFixtures.cellChange(DAY_START + 10 * HOUR, sim = TimelineFixtures.SIM1),
            TimelineFixtures.cellChange(DAY_START + 11 * HOUR + 40 * MINUTE, sim = TimelineFixtures.SIM1),
        ).single()
        assertThat(rowTitle(row, resources)).isEqualTo("3 tower changes")
        assertThat(rowSub(row, TimelineRange.DAY, zone, resources, locale)).isEqualTo("Home · 4G · SIM 2 · until 11:40")
        assertThat(rowEnd(row, TimelineRange.DAY, zone, locale)).isEqualTo("11:40")
    }

    @Test
    fun `a cell change says new or untrusted, a network change says where it goes`() {
        val fresh = rowsOf(TimelineFixtures.cellChange(DAY_START + HOUR, TimelineFixtures.newCell)).single()
        assertThat(fresh.state).isEqualTo(TowerState.NEW)
        assertThat(rowTitle(fresh, resources)).isEqualTo("New tower")
        assertThat(rowSub(fresh, TimelineRange.DAY, zone, resources, locale)).isEqualTo("River Road · 2G · SIM 1")

        val network = rowsOf(
            TimelineFixtures.networkChange(DAY_START + HOUR, nightjar.contract.v1.NetType.NET_TYPE_GSM, nightjar.contract.v1.NetType.NET_TYPE_LTE),
        ).single()
        assertThat(rowTitle(network, resources)).isEqualTo("Changed to 4G")
        assertThat(rowSub(network, TimelineRange.DAY, zone, resources, locale)).isEqualTo("from 2G · SIM 1")
    }

    @Test
    fun `an arrival names the place, or the country code when the place is not known`() {
        val known = rowsOf(TimelineFixtures.arrival(DAY_START + HOUR)).single()
        assertThat(rowTitle(known, resources)).isEqualTo("Arrived: United Arab Emirates")
        assertThat(rowSub(known, TimelineRange.DAY, zone, resources, locale)).isEqualTo("Whole phone")
        val unknown = rowsOf(TimelineFixtures.arrival(DAY_START + 2 * HOUR, "525", null)).single()
        assertThat(rowTitle(unknown, resources)).isEqualTo("Arrived: country code 525")
    }

    @Test
    fun `a change that NightJar made names its feature, its SIMs, its outcome and its source`() {
        val row = rowsOf(TimelineFixtures.nightJarChange(DAY_START + HOUR)).single()
        assertThat(rowTitle(row, resources)).isEqualTo("NightJar change")
        assertThat(rowTitle(row, resources, featureTitle = "Block 2G")).isEqualTo("Block 2G")
        assertThat(rowSub(row, TimelineRange.DAY, zone, resources, locale)).isEqualTo("All SIMs · Applied · You")
    }

    @Test
    fun `the empty text names what is empty and the line under it gives the evidence`() {
        val watched = ready(listOf(TimelineFixtures.day()))
        assertThat(emptyText(TimelineFilter.INCIDENTS, resources)).isEqualTo("Alerts in this range: none.")
        assertThat(emptyText(TimelineFilter.ALL, resources)).isEqualTo("Events in this range: none.")
        // The encryption state is not known: no claim.
        assertThat(emptySub(watched, resources)).isNull()

        val noData = ready(listOf(TimelineFixtures.day(tracks = emptyList(), blind = listOf(TimeSpan(DAY_START, NOW)))))
        assertThat(emptyText(TimelineFilter.ALL, resources)).isEqualTo("Events in this range: none.")
        assertThat(emptySub(noData, resources)).isNull()
    }

    @Test
    fun `all time encrypted shows only with the state known, no unencrypted time and no new cell`() {
        val encrypted = TimelineFixtures.fourG().copy(encryptionSeen = true)
        val secure = ready(listOf(TimelineFixtures.day(tracks = listOf(encrypted))))
        assertThat(emptySub(secure, resources)).isEqualTo("All time encrypted. Known towers only.")

        val off = encrypted.copy(notEncrypted = listOf(TimeSpan(DAY_START + HOUR, DAY_START + 2 * HOUR)))
        assertThat(emptySub(ready(listOf(TimelineFixtures.day(tracks = listOf(off)))), resources))
            .isNull()

        val newCell = TimelineFixtures.day(
            tracks = listOf(encrypted),
            events = listOf(TimelineFixtures.cellChange(DAY_START + HOUR, TimelineFixtures.newCell)),
        )
        assertThat(emptySub(ready(listOf(newCell)), resources)).isNull()
    }

    @Test
    fun `the banner lists what the list is narrowed to`() {
        assertThat(scopeText(TimelineScope(incidentId = 4), resources)).isEqualTo("one alert")
        assertThat(scopeText(TimelineScope(simSlot = 1, checkId = "encryption"), resources)).isEqualTo("SIM 2, one check")
        assertThat(scopeText(TimelineScope.NONE, resources)).isEmpty()
    }

    @Test
    fun `a tap on the 7 day chart finds the row above the axis`() {
        // 7 rows share 200 px above a 20 px axis: each row is 200 / 7 px high.
        assertThat(weekRowAt(0f, 220f, 7, 20f)).isEqualTo(0)
        assertThat(weekRowAt(100f, 220f, 7, 20f)).isEqualTo(3)
        assertThat(weekRowAt(199f, 220f, 7, 20f)).isEqualTo(6)
        assertThat(weekRowAt(205f, 220f, 7, 20f)).isNull()
        assertThat(weekRowAt(-1f, 220f, 7, 20f)).isNull()
        assertThat(weekRowAt(10f, 10f, 7, 20f)).isNull()
        assertThat(weekRowAt(10f, 220f, 0, 20f)).isNull()
    }

    private fun ready(days: List<dev.nightjar.mast.core.api.read.TimelineDay>): TimelineContent.Ready {
        val window = windowOf(TimelineRange.DAY, TODAY, TODAY)
        val controls = TimelineControls(TimelineRange.DAY, TODAY, TimelineFilter.ALL, TimelineScope.NONE)
        return buildReady(window, controls, LoadedRange(days, null), zone, NOW, TODAY)
    }

    private fun stateOf(ready: TimelineContent.Ready): TimelineUiState {
        val window = windowOf(TimelineRange.DAY, TODAY, TODAY)
        return TimelineUiState(TimelineControls(TimelineRange.DAY, TODAY), window, ready)
    }
}
