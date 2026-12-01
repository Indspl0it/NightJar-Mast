@file:Suppress("DEPRECATION")

package dev.nightjar.mast.core.api.nav

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.read.CheckKind
import kotlinx.serialization.json.Json
import kotlinx.serialization.serializer
import org.junit.Test

/** Every route survives a kotlinx.serialization round trip, as its own type and through its sealed parent. */
class RouteSerializationTest {

    private val json = Json

    private inline fun <reified T : Route> assertRoundTrip(route: T) {
        val asOwnType = json.encodeToString(serializer<T>(), route)
        assertThat(json.decodeFromString(serializer<T>(), asOwnType)).isEqualTo(route)

        val asRoute = json.encodeToString(Route.serializer(), route)
        assertThat(json.decodeFromString(Route.serializer(), asRoute)).isEqualTo(route)
    }

    private inline fun <reified T : ResearchRoute> assertResearchRoundTrip(route: T) {
        val asOwnType = json.encodeToString(serializer<T>(), route)
        assertThat(json.decodeFromString(serializer<T>(), asOwnType)).isEqualTo(route)

        val asResearchRoute = json.encodeToString(ResearchRoute.serializer(), route)
        assertThat(json.decodeFromString(ResearchRoute.serializer(), asResearchRoute)).isEqualTo(route)
    }

    @Test
    fun welcomeRoundTrips() = assertRoundTrip(Route.Welcome)

    @Test
    fun deviceCheckRoundTrips() = assertRoundTrip(Route.DeviceCheck)

    @Test
    fun chooseLevelRoundTrips() = assertRoundTrip(Route.ChooseLevel)

    @Test
    fun statusRoundTrips() = assertRoundTrip(Route.Status)

    @Test
    fun timelineRoundTrips() {
        assertRoundTrip(Route.Timeline())
        assertRoundTrip(Route.Timeline(day = "2026-11-22"))
        assertRoundTrip(Route.Timeline(day = "2026-11-22", range = RouteRanges.DAY, filter = Route.Timeline.FILTER_GAPS))
        assertRoundTrip(
            Route.Timeline(
                range = RouteRanges.MONTH,
                filter = Route.Timeline.FILTER_INCIDENTS,
                incidentId = 42L,
                simSlot = 1,
                cellKey = "lte:001-01:1:256",
                checkId = CheckKind.ENCRYPTION.key,
            ),
        )
    }

    @Test
    fun mapRoundTrips() {
        assertRoundTrip(Route.Map())
        assertRoundTrip(Route.Map(range = RouteRanges.MONTH))
        assertRoundTrip(
            Route.Map(
                range = RouteRanges.DAY,
                focusCellKey = "lte:001-01:1:256",
                focusIncidentId = 9L,
                simSlot = 0,
                checkId = CheckKind.CELL_IDENTITY.key,
            ),
        )
    }

    @Test
    fun cellRoundTrips() = assertRoundTrip(Route.Cell(cellKey = "lte:001-01:1:256"))

    @Test
    fun simRoundTrips() = assertRoundTrip(Route.Sim(simSlot = 1))

    @Test
    fun monitoringRoundTrips() = assertRoundTrip(Route.Monitoring)

    @Test
    fun checkRoundTrips() = CheckKind.entries.forEach { assertRoundTrip(Route.Check(it)) }

    @Test
    fun changeLogRoundTrips() = assertRoundTrip(Route.ChangeLog)

    @Test
    fun guideRoundTrips() {
        assertRoundTrip(Route.Guide())
        assertRoundTrip(Route.Guide(page = Route.Guide.PAGE_LEGEND))
    }

    @Test
    fun restoreSheetRoundTrips() = assertRoundTrip(Route.RestoreSheet)

    @Test
    fun muteSheetRoundTrips() = CheckKind.entries.forEach { assertRoundTrip(Route.MuteSheet(it)) }

    @Test
    fun placeSheetRoundTrips() {
        assertRoundTrip(Route.PlaceSheet(lat = 0.004, lon = 0.002))
        assertRoundTrip(Route.PlaceSheet(lat = -90.0, lon = 180.0))
    }

    @Test
    fun decodingABadValueFailsInsteadOfBuildingAnInvalidRoute() {
        val bad = """{"type":"dev.nightjar.mast.core.api.nav.Route.Check","checkId":"nope"}"""
        kotlin.test.assertFailsWith<Exception> { json.decodeFromString(Route.serializer(), bad) }
    }

    @Test
    fun anOldSavedTimelineWithOnlyADayStillDecodes() {
        val old = """{"type":"dev.nightjar.mast.core.api.nav.Route.Timeline","day":"2026-11-22"}"""
        assertThat(json.decodeFromString(Route.serializer(), old)).isEqualTo(Route.Timeline(day = "2026-11-22"))
    }

    @Test
    fun protectRoundTrips() = assertRoundTrip(Route.Protect)

    @Test
    fun incidentRoundTrips() = assertRoundTrip(Route.Incident(incidentId = 42L))

    @Test
    fun evidenceRoundTrips() = assertRoundTrip(Route.Evidence(incidentId = 42L))

    @Test
    fun towerRoundTrips() = assertRoundTrip(Route.Tower(cellKey = "lte:001-01:1:256"))

    @Test
    fun radioRoundTrips() = assertRoundTrip(Route.Radio(simSlot = 1))

    @Test
    fun weekRoundTrips() {
        assertRoundTrip(Route.Week())
        assertRoundTrip(Route.Week(weekStart = "2026-11-16"))
    }

    @Test
    fun healthRoundTrips() = assertRoundTrip(Route.Health)

    @Test
    fun settingsRoundTrips() = assertRoundTrip(Route.Settings)

    @Test
    fun notificationsRoundTrips() = assertRoundTrip(Route.Notifications)

    @Test
    fun researchRoundTrips() = assertRoundTrip(Route.Research)

    @Test
    fun rulesRoundTrips() {
        assertRoundTrip(Route.Rules(section = Route.Rules.SECTION_PLACES))
        assertRoundTrip(Route.Rules(section = Route.Rules.SECTION_MODEM))
        Route.Rules.SECTIONS.forEach { assertRoundTrip(Route.Rules(section = it)) }
    }

    @Test
    fun shieldSheetRoundTrips() {
        assertRoundTrip(Route.ShieldSheet(featureId = "block_2g"))
        assertRoundTrip(Route.ShieldSheet(featureId = "block_2g", simSlot = 2))
    }

    @Test
    fun lockdownSheetRoundTrips() {
        assertRoundTrip(Route.LockdownSheet())
        assertRoundTrip(Route.LockdownSheet(simSlot = 2))
    }

    @Test
    fun exportSheetRoundTrips() {
        assertRoundTrip(Route.ExportSheet())
        assertRoundTrip(Route.ExportSheet(incidentId = 42L))
        assertRoundTrip(Route.ExportSheet(range = Route.ExportRange(fromMs = 1_000L, toMs = 2_000L)))
    }

    @Test
    fun researchHomeRoundTrips() = assertResearchRoundTrip(ResearchRoute.Home)

    @Test
    fun liveLogRoundTrips() = assertResearchRoundTrip(ResearchRoute.LiveLog)

    @Test
    fun replayRoundTrips() = assertResearchRoundTrip(ResearchRoute.Replay)

    @Test
    fun testRuleRoundTrips() {
        assertResearchRoundTrip(ResearchRoute.TestRule())
        assertResearchRoundTrip(ResearchRoute.TestRule(analyzerId = "network_downgrade"))
    }

    @Test
    fun probeWizardRoundTrips() = assertResearchRoundTrip(ResearchRoute.ProbeWizard)

    @Test
    fun logMasksRoundTrips() = assertResearchRoundTrip(ResearchRoute.LogMasks)

    @Test
    fun nvExplorerRoundTrips() = assertResearchRoundTrip(ResearchRoute.NvExplorer)

    @Test
    fun qmiConsoleRoundTrips() = assertResearchRoundTrip(ResearchRoute.QmiConsole)

    @Test
    fun corpusImportRoundTrips() = assertResearchRoundTrip(ResearchRoute.CorpusImport)

    @Test
    fun captureRoundTrips() = assertResearchRoundTrip(ResearchRoute.Capture)

    @Test
    fun cellBandLockRoundTrips() = assertResearchRoundTrip(ResearchRoute.CellBandLock)
}
