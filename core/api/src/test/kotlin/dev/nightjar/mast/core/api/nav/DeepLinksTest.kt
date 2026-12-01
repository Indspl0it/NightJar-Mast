@file:Suppress("DEPRECATION")

package dev.nightjar.mast.core.api.nav

import com.google.common.truth.Truth.assertThat
import dev.nightjar.mast.core.api.read.CheckKind
import org.junit.Test

/** Each deep link maps to its route, and each linked route maps back to its link. */
class DeepLinksTest {

    @Test
    fun incidentLinkOpensTheIncident() {
        assertThat(DeepLinks.parse("nightjar-mast://incident/42")).isEqualTo(Route.Incident(incidentId = 42L))
    }

    @Test
    fun statusLinkOpensStatus() {
        assertThat(DeepLinks.parse("nightjar-mast://status")).isEqualTo(Route.Status)
    }

    @Test
    fun protectLinkOpensProtect() {
        assertThat(DeepLinks.parse("nightjar-mast://protect")).isEqualTo(Route.Protect)
    }

    @Test
    fun monitoringLinkOpensMonitoring() {
        assertThat(DeepLinks.parse("nightjar-mast://monitoring")).isEqualTo(Route.Monitoring)
    }

    @Test
    fun oldHealthLinkStillOpensMonitoring() {
        assertThat(DeepLinks.parse("nightjar-mast://health")).isEqualTo(Route.Monitoring)
        assertThat(DeepLinks.parse(DeepLinks.HEALTH)).isEqualTo(Route.Monitoring)
    }

    @Test
    fun lockdownLinkOpensTheLockdownSheetForAllSims() {
        assertThat(DeepLinks.parse("nightjar-mast://lockdown")).isEqualTo(Route.LockdownSheet(simSlot = null))
    }

    @Test
    fun cellLinkOpensTheCell() {
        assertThat(DeepLinks.parse("nightjar-mast://cell/lte:001-01:1:256")).isEqualTo(Route.Cell(cellKey = "lte:001-01:1:256"))
    }

    @Test
    fun oldTowerLinkStillOpensTheCell() {
        assertThat(DeepLinks.parse("nightjar-mast://tower/lte:001-01:1:256")).isEqualTo(Route.Cell(cellKey = "lte:001-01:1:256"))
    }

    @Test
    fun checkLinkOpensTheCheckFamily() {
        CheckKind.entries.forEach { kind ->
            assertThat(DeepLinks.parse("nightjar-mast://check/${kind.key}")).isEqualTo(Route.Check(kind))
        }
        assertThat(DeepLinks.parse("nightjar-mast://check/unknown")).isNull()
        assertThat(DeepLinks.parse("nightjar-mast://check")).isNull()
    }

    @Test
    fun simLinkOpensTheSim() {
        assertThat(DeepLinks.parse("nightjar-mast://sim/0")).isEqualTo(Route.Sim(simSlot = 0))
        assertThat(DeepLinks.parse("nightjar-mast://sim/1")).isEqualTo(Route.Sim(simSlot = 1))
        listOf("nightjar-mast://sim", "nightjar-mast://sim/-1", "nightjar-mast://sim/x", "nightjar-mast://sim/16")
            .forEach { assertThat(DeepLinks.parse(it)).isNull() }
    }

    @Test
    fun weekLinkOpensTheSevenDayTimeline() {
        assertThat(DeepLinks.parse("nightjar-mast://week")).isEqualTo(Route.Timeline(range = RouteRanges.WEEK))
        assertThat(DeepLinks.parse("nightjar-mast://week/2026-11-22"))
            .isEqualTo(Route.Timeline(day = "2026-11-22", range = RouteRanges.WEEK))
        listOf("nightjar-mast://week/not-a-day", "nightjar-mast://week/2026-13-40", "nightjar-mast://week/2026-11-22/x")
            .forEach { assertThat(DeepLinks.parse(it)).isNull() }
    }

    @Test
    fun oldEvidenceLinkOpensTheIncident() {
        assertThat(DeepLinks.parse("nightjar-mast://evidence/42")).isEqualTo(Route.Incident(incidentId = 42L))
        assertThat(DeepLinks.parse("nightjar-mast://evidence/0")).isNull()
        assertThat(DeepLinks.parse("nightjar-mast://evidence")).isNull()
    }

    @Test
    fun linkedRoutesMapBackToTheirLinks() {
        assertThat(DeepLinks.uriFor(Route.Incident(incidentId = 42L))).isEqualTo("nightjar-mast://incident/42")
        assertThat(DeepLinks.uriFor(Route.Status)).isEqualTo("nightjar-mast://status")
        assertThat(DeepLinks.uriFor(Route.Protect)).isEqualTo("nightjar-mast://protect")
        assertThat(DeepLinks.uriFor(Route.Monitoring)).isEqualTo("nightjar-mast://monitoring")
        assertThat(DeepLinks.uriFor(Route.LockdownSheet())).isEqualTo("nightjar-mast://lockdown")
        assertThat(DeepLinks.uriFor(Route.Cell(cellKey = "lte:001-01:1:256"))).isEqualTo("nightjar-mast://cell/lte:001-01:1:256")
        assertThat(DeepLinks.uriFor(Route.Check(CheckKind.CALL_FORWARDING))).isEqualTo("nightjar-mast://check/call-forwarding")
        assertThat(DeepLinks.uriFor(Route.Sim(simSlot = 1))).isEqualTo("nightjar-mast://sim/1")
    }

    @Test
    fun oldRoutesMapToTheLinkOfTheirCanonicalRoute() {
        assertThat(DeepLinks.uriFor(Route.Health)).isEqualTo("nightjar-mast://monitoring")
        assertThat(DeepLinks.uriFor(Route.Tower(cellKey = "lte:001-01:1:256"))).isEqualTo("nightjar-mast://cell/lte:001-01:1:256")
        assertThat(DeepLinks.uriFor(Route.Evidence(incidentId = 5L))).isEqualTo("nightjar-mast://incident/5")
        assertThat(DeepLinks.uriFor(Route.Radio(simSlot = 0))).isEqualTo("nightjar-mast://sim/0")
    }

    @Test
    fun everyLinkRoundTrips() {
        val routes = listOf(
            Route.Incident(incidentId = 7L),
            Route.Status,
            Route.Protect,
            Route.Monitoring,
            Route.LockdownSheet(),
            Route.Cell(cellKey = "lte:001-01:1:256"),
            Route.Cell(cellKey = "nr:001-001:0:0"),
            Route.Cell(cellKey = "ntn_iot:local:632628:17"),
            Route.Check(CheckKind.ENCRYPTION),
            Route.Check(CheckKind.CALL_FORWARDING),
            Route.Sim(simSlot = 0),
            Route.Sim(simSlot = 1),
        )
        routes.forEach { route ->
            val uri = checkNotNull(DeepLinks.uriFor(route)) { "no link for $route" }
            assertThat(DeepLinks.parse(uri)).isEqualTo(route)
        }
    }

    @Test
    fun patternsListEveryLink() {
        assertThat(DeepLinks.PATTERNS).containsExactly(
            "nightjar-mast://incident/{incidentId}",
            "nightjar-mast://status",
            "nightjar-mast://protect",
            "nightjar-mast://monitoring",
            "nightjar-mast://health",
            "nightjar-mast://lockdown",
            "nightjar-mast://cell/{cellKey}",
            "nightjar-mast://tower/{cellKey}",
            "nightjar-mast://check/{checkId}",
            "nightjar-mast://sim/{simSlot}",
            "nightjar-mast://week/{day}",
        )
    }

    @Test
    fun schemeAndHostAreNotCaseSensitive() {
        assertThat(DeepLinks.parse("NightJar-Mast://Status")).isEqualTo(Route.Status)
    }

    @Test
    fun queryAndTrailingSlashAreIgnored() {
        assertThat(DeepLinks.parse("nightjar-mast://status/")).isEqualTo(Route.Status)
        assertThat(DeepLinks.parse("nightjar-mast://incident/42?from=widget")).isEqualTo(Route.Incident(42L))
    }

    @Test
    fun invalidLinksMapToNull() {
        listOf(
            "",
            "not a uri",
            "https://status",
            "nightjar-mast://unknown",
            "nightjar-mast://incident",
            "nightjar-mast://incident/abc",
            "nightjar-mast://incident/0",
            "nightjar-mast://incident/-3",
            "nightjar-mast://incident/1/2",
            "nightjar-mast://tower",
            "nightjar-mast://tower/a/b",
            "nightjar-mast://cell",
            "nightjar-mast://cell/a/b",
            "nightjar-mast://status/extra",
            "nightjar-mast://monitoring/extra",
            "nightjar-mast:status",
        ).forEach { assertThat(DeepLinks.parse(it)).isNull() }
    }

    @Test
    fun routesWithoutLinksMapToNull() {
        assertThat(DeepLinks.uriFor(Route.Settings)).isNull()
        assertThat(DeepLinks.uriFor(Route.ChangeLog)).isNull()
        assertThat(DeepLinks.uriFor(Route.Timeline())).isNull()
        assertThat(DeepLinks.uriFor(Route.LockdownSheet(simSlot = 1))).isNull()
        assertThat(DeepLinks.uriFor(Route.Incident(incidentId = 0L))).isNull()
        assertThat(DeepLinks.uriFor(Route.Tower(cellKey = ""))).isNull()
        assertThat(DeepLinks.uriFor(Route.Evidence(incidentId = 0L))).isNull()
    }

    @Test
    fun cellLinkAcceptsOnlyValidCellKeys() {
        assertThat(DeepLinks.parse("nightjar-mast://cell/$LONGEST_KEY")).isEqualTo(Route.Cell(cellKey = LONGEST_KEY))
        assertThat(DeepLinks.parse("nightjar-mast://cell/gsm:001-01:0:0")).isEqualTo(Route.Cell(cellKey = "gsm:001-01:0:0"))
        assertThat(DeepLinks.parse("nightjar-mast://tower/nr:local:632628:17"))
            .isEqualTo(Route.Cell(cellKey = "nr:local:632628:17"))

        INVALID_KEYS.forEach {
            assertThat(DeepLinks.parse("nightjar-mast://cell/$it")).isNull()
            assertThat(DeepLinks.parse("nightjar-mast://tower/$it")).isNull()
        }
        listOf(
            "nightjar-mast://cell/lte:001-01:1:2%41",
            "nightjar-mast://cell/lte:001-01:1:2%20",
            "nightjar-mast://cell/%2F",
        ).forEach { assertThat(DeepLinks.parse(it)).isNull() }
    }

    @Test
    fun oldTowerRoutesWithInvalidCellKeysHaveNoLink() {
        (INVALID_KEYS + listOf("lte:001-01:1:2 ", "lte:001-01:1:2#")).forEach {
            assertThat(DeepLinks.uriFor(Route.Tower(cellKey = it))).isNull()
        }
    }

    private companion object {
        // A canonical key with exactly the maximum length: 13 fixed characters and a 51-digit cell ID.
        val LONGEST_KEY: String = "lte:001-01:1:1" + "0".repeat(DeepLinks.MAX_CELL_KEY_LENGTH - 14)

        val INVALID_KEYS: List<String> = listOf(
            LONGEST_KEY + "0",
            "001-01-1-2",
            "LTE:001-01:1:256",
            "lte:001-01:01:256",
            "lte:001-01:1:0256",
            "nr:local:0632628:17",
            "lte:001-1:1:256",
            "lte:0001-01:1:256",
            "wifi:001-01:1:256",
            "lte:001-01:1",
            "lte:001-01:1:-256",
        )
    }
}
