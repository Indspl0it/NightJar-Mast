package dev.nightjar.mast.ui.map.ui

import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.model.detection.IncidentType
import dev.nightjar.mast.core.api.model.tower.TowerState
import dev.nightjar.mast.core.api.read.MapPosition
import dev.nightjar.mast.core.api.read.PositionSource
import dev.nightjar.mast.core.api.read.TrustReason
import dev.nightjar.mast.ui.map.cell.PlmnNames
import dev.nightjar.mast.ui.map.vm.MapCell
import nightjar.contract.v1.NetType
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en-rGB")
class CellRowTextTest {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val origin = MapPosition(12.9, 77.6)

    private fun cell(
        reason: TrustReason? = null,
        incident: IncidentType? = null,
        at: MapPosition? = null,
        plmn: String? = "404-90",
        source: PositionSource? = PositionSource.DATABASE,
    ) = MapCell(
        cellKey = "lte:404-90:1:7",
        cellId = 7,
        plmn = plmn,
        netType = NetType.NET_TYPE_LTE,
        state = TowerState.NEW,
        position = at,
        rangeM = null,
        placeName = null,
        linkedToIncident = incident != null,
        positionSource = source,
        trustReason = reason,
        incidentType = incident,
    )

    @Test
    fun compassSectorsCoverTheCircle() {
        assertThat(compassSector(0.0)).isEqualTo(0)
        assertThat(compassSector(44.0)).isEqualTo(1)
        assertThat(compassSector(90.0)).isEqualTo(2)
        assertThat(compassSector(180.0)).isEqualTo(4)
        assertThat(compassSector(270.0)).isEqualTo(6)
        assertThat(compassSector(359.0)).isEqualTo(0)
        assertThat(compassSector(-10.0)).isEqualTo(0)
    }

    @Test
    fun bearingAndDistanceAreRight() {
        val east = MapPosition(12.9, 77.61)
        assertThat(bearingBetweenDeg(origin, east)).isWithin(0.5).of(90.0)
        assertThat(distanceBetweenM(origin, east)).isWithin(30.0).of(1_083.0)
        assertThat(bearingBetweenDeg(origin, MapPosition(12.89, 77.6))).isWithin(0.5).of(180.0)
    }

    @Test
    fun distanceAndDirectionRead() {
        val west = MapPosition(12.9, 77.589)
        assertThat(distanceDirectionText(context, origin, cell(at = west))).isEqualTo("1.2 km west")
    }

    @Test
    fun noDistanceWithoutUserOrPosition() {
        assertThat(distanceDirectionText(context, null, cell(at = origin))).isNull()
        assertThat(distanceDirectionText(context, origin, cell(at = null))).isNull()
    }

    @Test
    fun seenTextForOpenAndShortSpans() {
        val t = 1_700_000_000_000L
        assertThat(seenText(context, null, null)).isNull()
        assertThat(seenText(context, t, null)).startsWith("since ")
        assertThat(seenText(context, t, t + 30_000L)).doesNotContain("since")
        assertThat(seenText(context, t, t + 30_000L)).doesNotContain("–")
        assertThat(seenText(context, t, t + 180_000L)).contains("–")
    }

    @Test
    fun aRangeThatEndsTodayAndStartedOnAnEarlierDayNamesTheDayAtBothEnds() {
        val end = System.currentTimeMillis()
        val start = end - 26L * 60L * 60L * 1000L
        val text = seenText(context, start, end)
        // An end with the time only reads as the day of the start ("Fri, 15:39–14:11").
        assertThat(text).isEqualTo("${dayTimeText(context, start)}–${dayTimeText(context, end)}")
        assertThat(dayTimeText(context, end)).isNotEqualTo(
            android.text.format.DateUtils.formatDateTime(context, end, android.text.format.DateUtils.FORMAT_SHOW_TIME),
        )
    }

    @Test
    fun reasonPhrasesAreNeutralOrStrong() {
        assertThat(reasonText(context, cell(TrustReason.NEW_CELL))).isEqualTo("New · seen on fewer than 3 days")
        assertThat(cell(TrustReason.NEW_CELL).reasonIsStrong()).isFalse()
        assertThat(reasonText(context, cell(TrustReason.FAMILIAR))).startsWith("Known")
        assertThat(reasonText(context, cell(TrustReason.LINKED_INCIDENT, IncidentType.FORCED_2G))).isEqualTo("Forced to 2G")
        assertThat(cell(TrustReason.LINKED_INCIDENT, IncidentType.FORCED_2G).reasonIsStrong()).isTrue()
        assertThat(reasonText(context, cell(null))).isNull()
    }

    @Test
    fun theStateReasonsReadForSuspectAndForTheAppMark() {
        assertThat(reasonText(context, cell(TrustReason.SUSPECT_EVIDENCE))).isEqualTo("Suspect · alert evidence on this tower")
        assertThat(cell(TrustReason.SUSPECT_EVIDENCE).reasonIsStrong()).isTrue()
        assertThat(reasonText(context, cell(TrustReason.APP_UNTRUSTED)))
            .isEqualTo("Untrusted · marked by NightJar, stays until you remove it")
        assertThat(cell(TrustReason.APP_UNTRUSTED).reasonIsStrong()).isTrue()
        assertThat(cell(TrustReason.FAMILIAR).reasonIsStrong()).isFalse()
    }

    @Test
    fun theStateWordFollowsTheState() {
        fun word(state: TowerState?) = context.getString(cellStateWordRes(cell().copy(state = state)))
        assertThat(word(TowerState.KNOWN)).isEqualTo("Known")
        assertThat(word(TowerState.NEW)).isEqualTo("New")
        assertThat(word(TowerState.SUSPECT)).isEqualTo("Suspect")
        assertThat(word(TowerState.UNTRUSTED)).isEqualTo("Untrusted")
        // No state: the cell is unrated.
        assertThat(word(null)).isEqualTo("Unrated")
    }

    @Test
    fun everyIncidentTypeHasAReason() {
        for (type in IncidentType.entries) {
            assertThat(reasonText(context, cell(TrustReason.LINKED_INCIDENT, type))).isNotEmpty()
        }
    }

    @Test
    fun carrierFromBundledListThenPlmn() {
        assertThat(carrierText(context, cell(plmn = "404-90"))).isEqualTo("Airtel")
        assertThat(carrierText(context, cell(plmn = "405-840"))).isEqualTo("Jio")
        assertThat(carrierText(context, cell(plmn = "001-01"))).isEqualTo("001-01")
        assertThat(carrierText(context, cell(plmn = null))).isNull()
    }

    @Test
    fun bundledListLoads() {
        assertThat(PlmnNames.bundled(context).nameOf("310-260")).isEqualTo("T-Mobile")
    }

    @Test
    fun estimatedPositionIsFlagged() {
        assertThat(cell(source = PositionSource.SIGNAL).positionIsEstimate).isTrue()
        assertThat(cell(source = PositionSource.DEFAULT).positionIsEstimate).isTrue()
        assertThat(cell(source = PositionSource.DATABASE).positionIsEstimate).isFalse()
        assertThat(cell(source = null).positionIsEstimate).isFalse()
    }
}
