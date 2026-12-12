package dev.nightjar.mast.ui.design.chart.tower

import android.content.res.Resources
import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.ui.design.component.protect.TowerPinKind
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The TalkBack summary sentence of every tower chart, built from its data in the current locale. The design
 * fixtures give the design sentence pattern. The other cases cover unknown, empty and boundary data.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TowerSummaryTest {
    private val res: Resources get() = RuntimeEnvironment.getApplication().resources

    // Tower map

    @Test
    fun towerMapGivesTheDesignSentences() {
        assertThat(towerMapSummary(TowerFixtures.map, res)).isEqualTo(
            "Map of Test Area. You are near Market Street. GPS accurate to 8 metres. " +
                "SIM 1 uses Home tower, 340 metres south-west. " +
                "One new tower, not seen before, 440 metres north-east. " +
                "5 towers seen by this phone on this map.",
        )
    }

    @Test
    fun towerMapNamesTheAlertTheNearestNewTowerAndTheTiming() {
        assertThat(towerMapSummary(TowerFixtures.alertMap, res)).isEqualTo(
            "Map of Test Area. You are near Market Street. GPS accurate to 8 metres. " +
                "SIM 1 uses Home tower, 340 metres south-west. " +
                "An unnamed tower is linked to an alert, 440 metres north-east. " +
                "2 new towers, not seen before. The nearest is 460 metres east. " +
                "1 other tower used before. " +
                "Signal timing puts the serving tower about 2.2 kilometres away.",
        )
    }

    @Test
    fun towerMapWithoutALocationGivesNoDistances() {
        assertThat(towerMapSummary(TowerFixtures.noLocationMap, res)).isEqualTo(
            "Map of Test Area. Your location is not known, so distances are not shown. " +
                "SIM 1 uses Home tower. One new tower, not seen before. " +
                "5 towers seen by this phone on this map.",
        )
    }

    @Test
    fun towerMapWithNoTowersAndNoNamesStillSaysWhatItShows() {
        val data = TowerMapData(
            areaName = " ",
            user = MapUser(TowerFixtures.userPosition),
            towers = emptyList(),
        )
        assertThat(towerMapSummary(data, res)).isEqualTo("Map of the area near you. Your location is on the map.")
    }

    @Test
    fun towerMapListsBothSimsInSlotOrder() {
        val data = TowerFixtures.map.copy(
            towers = listOf(
                TowerFixtures.homeTower.copy(servingSims = setOf(2)),
                MapTower(TowerFixtures.userPosition, TowerPinKind.Known, servingSims = setOf(1)),
            ),
            seenCells = emptyList(),
        )
        assertThat(towerMapSummary(data, res)).isEqualTo(
            "Map of Test Area. You are near Market Street. GPS accurate to 8 metres. " +
                "SIM 1 uses an unnamed tower, at your location. " +
                "SIM 2 uses Home tower, 340 metres south-west.",
        )
    }

    @Test
    fun towerMapCountsNewTowersWithoutALocation() {
        val data = TowerFixtures.alertMap.copy(user = null)
        val summary = towerMapSummary(data, res)
        assertThat(summary).contains("An unnamed tower is linked to an alert.")
        assertThat(summary).contains("2 new towers, not seen before.")
        // The timing ring needs the phone, so the timing sentence goes too.
        assertThat(summary).doesNotContain("Signal timing")
    }

    @Test
    fun towerMapRefusesTwoFocusTowersAndOneSimOnTwoTowers() {
        val focus = TowerFixtures.newTower.copy(focus = true)
        assertThat(runCatching { TowerFixtures.map.copy(towers = listOf(focus, focus)) }.isFailure).isTrue()
        val twice = TowerFixtures.homeTower
        assertThat(runCatching { TowerFixtures.map.copy(towers = listOf(twice, twice)) }.isFailure).isTrue()
        val thirdSim = runCatching {
            MapTower(TowerFixtures.userPosition, TowerPinKind.Known, servingSims = setOf(3))
        }
        assertThat(thirdSim.isFailure).isTrue()
    }

    // Trust strip

    @Test
    fun trustStripGivesTheDesignSentence() {
        assertThat(trustStripSummary(TowerFixtures.trust, res)).isEqualTo(
            "Trust check: 4 of 5 failed. Seen before failed, Distance failed, Band passed, " +
                "Neighbours failed and Encryption failed.",
        )
    }

    @Test
    fun trustStripCountsOnlyMeasuredChecks() {
        val data = TrustStripData(
            mapOf(TrustStage.SeenBefore to TrustResult.Failed, TrustStage.Band to TrustResult.Passed),
        )
        assertThat(trustStripSummary(data, res)).isEqualTo(
            "Trust check: 1 of 2 failed. Seen before failed, Distance not measured, Band passed, " +
                "Neighbours not measured and Encryption not measured.",
        )
    }

    @Test
    fun trustStripWithNoResultsNeverReadsAsPassed() {
        assertThat(trustStripSummary(TrustStripData(emptyMap()), res)).isEqualTo(
            "Trust check: no check is measured yet. Seen before not measured, Distance not measured, " +
                "Band not measured, Neighbours not measured and Encryption not measured.",
        )
    }

    // Distances and directions

    @Test
    fun distancesRoundToTenMetresThenToTenthsOfAKilometre() {
        assertThat(spokenDistance(1.0, res)).isEqualTo("0 metres")
        assertThat(spokenDistance(5.0, res)).isEqualTo("10 metres")
        assertThat(spokenDistance(994.0, res)).isEqualTo("990 metres")
        assertThat(spokenDistance(995.0, res)).isEqualTo("1 kilometre")
        assertThat(spokenDistance(2_250.0, res)).isEqualTo("2.3 kilometres")
        assertThat(shortDistance(300.0, res)).isEqualTo("300 m")
        assertThat(shortDistance(2_000.0, res)).isEqualTo("2 km")
        assertThat(runCatching { spokenDistance(-1.0, res) }.isFailure).isTrue()
        assertThat(runCatching { spokenDistance(Double.NaN, res) }.isFailure).isTrue()
    }

    @Test
    fun compassUsesEightDirections() {
        assertThat(compassDirection(0.0, res)).isEqualTo("north")
        assertThat(compassDirection(22.4, res)).isEqualTo("north")
        assertThat(compassDirection(22.6, res)).isEqualTo("north-east")
        assertThat(compassDirection(180.0, res)).isEqualTo("south")
        assertThat(compassDirection(359.0, res)).isEqualTo("north")
        assertThat(compassDirection(-45.0, res)).isEqualTo("north-west")
        assertThat(distanceAndDirection(9.9, 90.0, res)).isEqualTo("at your location")
    }
}
