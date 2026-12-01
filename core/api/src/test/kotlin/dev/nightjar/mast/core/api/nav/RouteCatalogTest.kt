@file:Suppress("DEPRECATION")

package dev.nightjar.mast.core.api.nav

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.read.CheckKind
import dev.nightjar.mast.dal.api.plugin.SimSlot
import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.SerialDescriptor
import org.junit.Test
import kotlin.test.assertFailsWith

/** The route list, its parameters, defaults, sheet markers and allowed values match the route model. */
class RouteCatalogTest {

    @Test
    fun routeHoldsExactlyTheExpectedDestinations() {
        assertThat(subclassNames(Route.serializer().descriptor)).containsExactly(
            "Welcome", "DeviceCheck", "ChooseLevel", "Status", "Timeline", "Map", "Protect", "Incident",
            "Evidence", "Tower", "Cell", "Sim", "Check", "ChangeLog", "Guide", "Radio", "Week", "Health",
            "Monitoring", "Settings", "Notifications", "Research", "Rules", "ShieldSheet", "LockdownSheet",
            "ExportSheet", "RestoreSheet", "MuteSheet", "PlaceSheet",
        )
    }

    @Test
    fun researchRouteHoldsExactlyTheExpectedDestinations() {
        assertThat(subclassNames(ResearchRoute.serializer().descriptor)).containsExactly(
            "Home", "LiveLog", "Replay", "TestRule", "ProbeWizard", "LogMasks", "NvExplorer", "QmiConsole",
            "CorpusImport", "Capture", "CellBandLock",
        )
    }

    @Test
    fun routeParametersHaveTheExpectedNamesAndOptionality() {
        assertParameters(
            Route.Timeline.serializer(),
            "day" to true, "range" to true, "filter" to true, "incidentId" to true, "simSlot" to true,
            "cellKey" to true, "checkId" to true,
        )
        assertParameters(
            Route.Map.serializer(),
            "range" to true, "focusCellKey" to true, "focusIncidentId" to true, "simSlot" to true, "checkId" to true, "pickPlace" to true,
        )
        assertParameters(Route.Incident.serializer(), "incidentId" to false)
        assertParameters(Route.Evidence.serializer(), "incidentId" to false)
        assertParameters(Route.Tower.serializer(), "cellKey" to false)
        assertParameters(Route.Cell.serializer(), "cellKey" to false)
        assertParameters(Route.Radio.serializer(), "simSlot" to false)
        assertParameters(Route.Sim.serializer(), "simSlot" to false)
        assertParameters(Route.Check.serializer(), "checkId" to false)
        assertParameters(Route.Guide.serializer(), "page" to true)
        assertParameters(Route.Week.serializer(), "weekStart" to true)
        assertParameters(Route.Rules.serializer(), "section" to false)
        assertParameters(Route.ShieldSheet.serializer(), "featureId" to false, "simSlot" to true)
        assertParameters(Route.LockdownSheet.serializer(), "simSlot" to true)
        assertParameters(Route.ExportSheet.serializer(), "incidentId" to true, "range" to true)
        assertParameters(Route.MuteSheet.serializer(), "checkId" to false)
        assertParameters(Route.PlaceSheet.serializer(), "lat" to false, "lon" to false)
        assertParameters(ResearchRoute.TestRule.serializer(), "analyzerId" to true)
    }

    @Test
    fun objectRoutesHaveNoParameters() {
        listOf(
            Route.Welcome.serializer(), Route.DeviceCheck.serializer(), Route.ChooseLevel.serializer(),
            Route.Status.serializer(), Route.Protect.serializer(), Route.Health.serializer(),
            Route.Monitoring.serializer(), Route.ChangeLog.serializer(), Route.RestoreSheet.serializer(),
            Route.Settings.serializer(), Route.Notifications.serializer(), Route.Research.serializer(),
        ).forEach { assertThat(it.descriptor.elementsCount).isEqualTo(0) }
    }

    @Test
    fun parameterTypesMatchTheRouteModel() {
        // The explicit types fail compilation if a parameter type changes.
        val incidentId: Long = Route.Incident(incidentId = 1L).incidentId
        val evidenceId: Long = Route.Evidence(incidentId = 1L).incidentId
        val simSlot: Int = Route.Radio(simSlot = 1).simSlot
        val newSimSlot: Int = Route.Sim(simSlot = 1).simSlot
        val cellKey: String = Route.Tower(cellKey = "lte:001-01:1:256").cellKey
        val newCellKey: String = Route.Cell(cellKey = "lte:001-01:1:256").cellKey
        val checkId: String = Route.Check(checkId = "encryption").checkId
        val section: String = Route.Rules(section = Route.Rules.SECTION_MODEM).section
        val featureId: String = Route.ShieldSheet(featureId = "block_2g").featureId
        val shieldSimSlot: Int? = Route.ShieldSheet(featureId = "block_2g", simSlot = 1).simSlot
        val lockdownSimSlot: Int? = Route.LockdownSheet(simSlot = 1).simSlot
        val exportId: Long? = Route.ExportSheet(incidentId = 1L).incidentId
        val lat: Double = Route.PlaceSheet(lat = 1.0, lon = 2.0).lat
        assertThat(
            listOf(
                incidentId, evidenceId, simSlot, newSimSlot, cellKey, newCellKey, checkId, section, featureId,
                shieldSimSlot, lockdownSimSlot, exportId, lat,
            ),
        ).doesNotContain(null)
        assertThat(Route.Timeline.serializer().descriptor.getElementDescriptor(0).isNullable).isTrue()
        assertThat(Route.Timeline.serializer().descriptor.getElementDescriptor(1).isNullable).isFalse()
        assertThat(Route.Timeline.serializer().descriptor.getElementDescriptor(2).isNullable).isFalse()
        assertThat(Route.Week.serializer().descriptor.getElementDescriptor(0).isNullable).isTrue()
        assertThat(Route.Map.serializer().descriptor.getElementDescriptor(0).isNullable).isFalse()
        assertThat(Route.Map.serializer().descriptor.getElementDescriptor(1).isNullable).isTrue()
        assertThat(Route.ShieldSheet.serializer().descriptor.getElementDescriptor(1).isNullable).isTrue()
        assertThat(Route.LockdownSheet.serializer().descriptor.getElementDescriptor(0).isNullable).isTrue()
        assertThat(Route.ExportSheet.serializer().descriptor.getElementDescriptor(0).isNullable).isTrue()
        assertThat(ResearchRoute.TestRule.serializer().descriptor.getElementDescriptor(0).isNullable).isTrue()
    }

    @Test
    fun defaultsMatchTheRouteModel() {
        val timeline = Route.Timeline()
        assertThat(timeline.day).isNull()
        assertThat(timeline.range).isEqualTo("7d")
        assertThat(timeline.filter).isEqualTo("all")
        assertThat(timeline.incidentId).isNull()
        assertThat(timeline.sim).isNull()
        assertThat(timeline.cellKey).isNull()
        assertThat(timeline.checkId).isNull()
        val map = Route.Map()
        assertThat(map.range).isEqualTo("7d")
        assertThat(map.focusCellKey).isNull()
        assertThat(map.focusIncidentId).isNull()
        assertThat(map.sim).isNull()
        assertThat(map.checkId).isNull()
        assertThat(map.pickPlace).isFalse()
        assertThat(Route.Map(pickPlace = true).pickPlace).isTrue()
        assertThat(Route.Map(pickPlace = true)).isNotEqualTo(Route.Map())
        assertThat(Route.Guide().page).isEqualTo("home")
        assertThat(Route.Week().weekStart).isNull()
        assertThat(Route.ShieldSheet(featureId = "block_2g").simSlot).isNull()
        assertThat(Route.LockdownSheet().simSlot).isNull()
        assertThat(Route.ExportSheet().incidentId).isNull()
        assertThat(ResearchRoute.TestRule().analyzerId).isNull()
    }

    @Test
    fun onlySheetsImplementTheSheetMarker() {
        val sheets = listOf(
            Route.ShieldSheet(featureId = "block_2g"), Route.LockdownSheet(), Route.ExportSheet(),
            Route.RestoreSheet, Route.MuteSheet(checkId = "modem"), Route.PlaceSheet(lat = 1.0, lon = 2.0),
        )
        val screens = listOf(
            Route.Welcome, Route.DeviceCheck, Route.ChooseLevel, Route.Status, Route.Timeline(), Route.Map(),
            Route.Protect, Route.Incident(1L), Route.Evidence(1L), Route.Tower("lte:001-01:1:256"), Route.Radio(1),
            Route.Week(), Route.Health, Route.Settings, Route.Notifications, Route.Research,
            Route.Rules(Route.Rules.SECTION_PLACES), Route.Cell("lte:001-01:1:256"), Route.Sim(1),
            Route.Check(checkId = "modem"), Route.ChangeLog, Route.Guide(), Route.Monitoring,
        )

        sheets.forEach { assertThat(it).isInstanceOf(SheetRoute::class.java) }
        screens.forEach { assertThat(it is SheetRoute).isFalse() }
        assertThat(sheets.size + screens.size).isEqualTo(Route.serializer().descriptor.getElementDescriptor(1).elementsCount)
    }

    @Test
    fun simRoutesUseTheSimSlot() {
        assertThat(Route.Radio(sim = SimSlot(1))).isEqualTo(Route.Radio(simSlot = 1))
        assertThat(Route.Radio(simSlot = 0).sim).isEqualTo(SimSlot(0))
        assertThat(Route.Sim(sim = SimSlot(1))).isEqualTo(Route.Sim(simSlot = 1))
        assertThat(Route.Sim(simSlot = 0).sim).isEqualTo(SimSlot(0))
        assertThat(Route.Timeline(simSlot = 1).sim).isEqualTo(SimSlot(1))
        assertThat(Route.Map(simSlot = 0).sim).isEqualTo(SimSlot(0))
        assertThat(Route.ShieldSheet(featureId = "block_2g", sim = SimSlot(1)))
            .isEqualTo(Route.ShieldSheet(featureId = "block_2g", simSlot = 1))
        assertThat(Route.ShieldSheet(featureId = "block_2g", simSlot = 1).sim).isEqualTo(SimSlot(1))
        assertThat(Route.ShieldSheet(featureId = "block_2g").sim).isNull()
        assertThat(Route.LockdownSheet(sim = SimSlot(0))).isEqualTo(Route.LockdownSheet(simSlot = 0))
        assertThat(Route.LockdownSheet(simSlot = 0).sim).isEqualTo(SimSlot(0))
        assertThat(Route.LockdownSheet().sim).isNull()
    }

    @Test
    fun simRoutesRefuseTheDeviceAndNegativeSlots() {
        assertFailsWith<IllegalArgumentException> { Route.Radio(simSlot = -1) }
        assertFailsWith<IllegalArgumentException> { Route.Radio(sim = SimSlot.DEVICE) }
        assertFailsWith<IllegalArgumentException> { Route.Sim(simSlot = -1) }
        assertFailsWith<IllegalArgumentException> { Route.Sim(sim = SimSlot.DEVICE) }
        assertFailsWith<IllegalArgumentException> { Route.Timeline(simSlot = -1) }
        assertFailsWith<IllegalArgumentException> { Route.Map(simSlot = -1) }
        assertFailsWith<IllegalArgumentException> { Route.ShieldSheet(featureId = "block_2g", simSlot = -1) }
        assertFailsWith<IllegalArgumentException> { Route.ShieldSheet(featureId = "block_2g", sim = SimSlot.DEVICE) }
        assertFailsWith<IllegalArgumentException> { Route.LockdownSheet(simSlot = -1) }
        assertFailsWith<IllegalArgumentException> { Route.LockdownSheet(sim = SimSlot.DEVICE) }
    }

    @Test
    fun timelineAndMapRefuseBadValues() {
        assertFailsWith<IllegalArgumentException> { Route.Timeline(day = "yesterday") }
        assertFailsWith<IllegalArgumentException> { Route.Timeline(day = "2026-02-30") }
        assertFailsWith<IllegalArgumentException> { Route.Timeline(range = "1y") }
        assertFailsWith<IllegalArgumentException> { Route.Timeline(filter = "everything") }
        assertFailsWith<IllegalArgumentException> { Route.Timeline(incidentId = 0L) }
        assertFailsWith<IllegalArgumentException> { Route.Timeline(cellKey = "not a cell") }
        assertFailsWith<IllegalArgumentException> { Route.Timeline(checkId = "unknown") }
        assertFailsWith<IllegalArgumentException> { Route.Map(range = "all") }
        assertFailsWith<IllegalArgumentException> { Route.Map(focusCellKey = "not a cell") }
        assertFailsWith<IllegalArgumentException> { Route.Map(focusIncidentId = -1L) }
        assertFailsWith<IllegalArgumentException> { Route.Map(checkId = "unknown") }
    }

    @Test
    fun newRoutesRefuseBadValues() {
        assertFailsWith<IllegalArgumentException> { Route.Cell(cellKey = "") }
        assertFailsWith<IllegalArgumentException> { Route.Check(checkId = "Encryption") }
        assertFailsWith<IllegalArgumentException> { Route.MuteSheet(checkId = "") }
        assertFailsWith<IllegalArgumentException> { Route.Guide(page = "") }
        assertFailsWith<IllegalArgumentException> { Route.Guide(page = "Help Page") }
        assertFailsWith<IllegalArgumentException> { Route.Guide(page = "a".repeat(Route.Guide.MAX_PAGE_LENGTH + 1)) }
        assertFailsWith<IllegalArgumentException> { Route.PlaceSheet(lat = 91.0, lon = 0.0) }
        assertFailsWith<IllegalArgumentException> { Route.PlaceSheet(lat = 0.0, lon = -181.0) }
        assertFailsWith<IllegalArgumentException> { Route.PlaceSheet(lat = Double.NaN, lon = 0.0) }
        assertFailsWith<IllegalArgumentException> { Route.PlaceSheet(lat = 0.0, lon = Double.POSITIVE_INFINITY) }
    }

    @Test
    fun checkRoutesUseTheCheckFamilyKeys() {
        CheckKind.entries.forEach { kind ->
            assertThat(Route.Check(kind)).isEqualTo(Route.Check(checkId = kind.key))
            assertThat(Route.Check(kind).kind).isEqualTo(kind)
            assertThat(Route.MuteSheet(kind)).isEqualTo(Route.MuteSheet(checkId = kind.key))
        }
    }

    @Test
    fun theOldMapFilterStaysUntilTheMapIsRebuilt() {
        assertThat(Route.Map().filter).isEqualTo("all")
        assertThat(Route.Map(range = RouteRanges.MONTH).filter).isEqualTo("all")
        assertThat(Route.Map.FILTER_ALL).isEqualTo("all")
        assertThat(Route.Map.FILTER_NEW).isEqualTo("new")
        assertThat(Route.Map.FILTER_ALERTS).isEqualTo("alerts")
        assertThat(Route.Map.FILTERS).containsExactly("all", "new", "alerts")
    }

    @Test
    fun timelineFilterValuesExistAsConstants() {
        assertThat(Route.Timeline.FILTERS)
            .containsExactly("all", "incidents", "network", "cells", "changes", "gaps")
        assertThat(Route.Timeline.FILTER_ALL).isEqualTo("all")
        assertThat(Route.Timeline.FILTER_GAPS).isEqualTo("gaps")
    }

    @Test
    fun rangeValuesExistAsConstants() {
        assertThat(RouteRanges.DAY).isEqualTo("day")
        assertThat(RouteRanges.WEEK).isEqualTo("7d")
        assertThat(RouteRanges.MONTH).isEqualTo("30d")
        assertThat(RouteRanges.ALL).containsExactly("day", "7d", "30d")
    }

    @Test
    fun guidePagesExistAsConstants() {
        assertThat(
            listOf(
                Route.Guide.PAGE_HOME, Route.Guide.PAGE_LEGEND, Route.Guide.PAGE_LIMITS, Route.Guide.PAGE_HOW_IT_WORKS,
            ),
        ).containsExactly("home", "legend", "limits", "how-it-works")
        listOf("home", "legend", "limits", "how-it-works", "help-2g", "a1").forEach { Route.Guide(page = it) }
    }

    @Test
    fun rulesSectionValuesExistAsConstants() {
        assertThat(Route.Rules.SECTION_PLACES).isEqualTo("places")
        assertThat(Route.Rules.SECTION_SCHEDULE).isEqualTo("schedule")
        assertThat(Route.Rules.SECTION_WIFI).isEqualTo("wifi")
        assertThat(Route.Rules.SECTION_ATTACK).isEqualTo("attack")
        assertThat(Route.Rules.SECTION_UNTRUSTED).isEqualTo("untrusted")
        assertThat(Route.Rules.SECTION_MODEM).isEqualTo("modem")
        assertThat(Route.Rules.SECTIONS)
            .containsExactly("places", "schedule", "wifi", "attack", "untrusted", "modem")
    }

    /** The short class names of the subclasses that a sealed serializer knows. */
    private fun subclassNames(sealed: SerialDescriptor): List<String> {
        val subclasses = sealed.getElementDescriptor(1)
        return (0 until subclasses.elementsCount).map { subclasses.getElementName(it).substringAfterLast('.') }
    }

    private fun assertParameters(serializer: KSerializer<*>, vararg expected: Pair<String, Boolean>) {
        val descriptor = serializer.descriptor
        val actual = (0 until descriptor.elementsCount).map {
            descriptor.getElementName(it) to descriptor.isElementOptional(it)
        }
        assertThat(actual).containsExactlyElementsIn(expected.toList()).inOrder()
    }
}
